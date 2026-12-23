package com.minesource.economy.core;

import java.sql.SQLException;

/**
 * Durable transactional outbox. Producers enqueue in the same Tx as their domain
 * mutation. Delivery is at-least-once: consumers must deduplicate by eventId.
 */
public final class OutboxStore {
    private OutboxStore() {}

    public record Event(String eventId, String eventType, String payload, long createdAt,
                        int attempts, String leaseOwner, long leaseUntil) {}

    public static boolean enqueue(Tx tx, String eventId, String eventType, String payload,
                                  long createdAt, long availableAt) throws SQLException {
        if (tx == null || eventId == null || eventId.isBlank() || eventId.length() > 128
                || eventType == null || !eventType.matches("[A-Z0-9_.-]{1,96}")
                || payload == null || payload.length() > 1_000_000
                || createdAt < 0 || availableAt < 0) {
            throw new IllegalArgumentException("Invalid outbox event");
        }
        Event prior = Sql.one(tx,
                "SELECT event_id,event_type,payload,created_at,attempts,lease_owner,lease_until "
                        + "FROM cluster_outbox WHERE event_id=?",
                rs -> new Event(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getLong(4), rs.getInt(5), rs.getString(6), rs.getLong(7)), eventId);
        if (prior != null) {
            if (!prior.eventType().equals(eventType) || !prior.payload().equals(payload)) {
                throw new SQLException("Outbox event id reused with a different payload: " + eventId);
            }
            return false;
        }
        Sql.exec(tx, "INSERT INTO cluster_outbox(event_id,event_type,payload,state,created_at,available_at) "
                        + "VALUES(?,?,?,'PENDING',?,?)",
                eventId, eventType, payload, createdAt, availableAt);
        return true;
    }

    /** Claims one due event with a bounded lease; expired leases are eligible for redelivery. */
    public static Event claimNext(Tx tx, String workerId, long now, long leaseMillis) throws SQLException {
        return claimNext(tx, workerId, now, leaseMillis, 8);
    }

    public static Event claimNext(Tx tx, String workerId, long now, long leaseMillis,
                                  int maxAttempts) throws SQLException {
        if (workerId == null || workerId.isBlank() || workerId.length() > 128
                || now < 0 || leaseMillis < 1_000L || leaseMillis > 300_000L
                || maxAttempts < 1 || maxAttempts > 100) {
            throw new IllegalArgumentException("Invalid outbox lease");
        }
        // A worker that repeatedly crashes must not leave an expired event leased forever.
        Sql.exec(tx, "UPDATE cluster_outbox SET state='DEAD',lease_owner='',lease_until=0,"
                        + "last_error='Lease expired after maximum attempts' "
                        + "WHERE state='LEASED' AND lease_until<=? AND attempts>=?",
                now, maxAttempts);
        Event candidate = Sql.one(tx,
                "SELECT event_id,event_type,payload,created_at,attempts,lease_owner,lease_until "
                        + "FROM cluster_outbox WHERE attempts<? AND ((state='PENDING' AND available_at<=?) "
                        + "OR (state='LEASED' AND lease_until<=?)) ORDER BY created_at,event_id LIMIT 1",
                rs -> new Event(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getLong(4), rs.getInt(5), rs.getString(6), rs.getLong(7)),
                maxAttempts, now, now);
        if (candidate == null) return null;
        long leaseUntil = Math.addExact(now, leaseMillis);
        int changed = Sql.exec(tx,
                "UPDATE cluster_outbox SET state='LEASED',lease_owner=?,lease_until=?,attempts=attempts+1 "
                        + "WHERE event_id=? AND ((state='PENDING' AND available_at<=?) "
                        + "OR (state='LEASED' AND lease_until<=?))",
                workerId, leaseUntil, candidate.eventId(), now, now);
        if (changed != 1) return null;
        return new Event(candidate.eventId(), candidate.eventType(), candidate.payload(),
                candidate.createdAt(), candidate.attempts() + 1, workerId, leaseUntil);
    }

    public static boolean acknowledge(Tx tx, String eventId, String workerId, long now) throws SQLException {
        return Sql.exec(tx,
                "UPDATE cluster_outbox SET state='DELIVERED',delivered_at=?,lease_owner='',lease_until=0,last_error='' "
                        + "WHERE event_id=? AND state='LEASED' AND lease_owner=? AND lease_until>=?",
                now, eventId, workerId, now) == 1;
    }

    /** Returns to PENDING or permanently DEAD after maxAttempts; error text is bounded. */
    public static boolean retry(Tx tx, String eventId, String workerId, long nextAttempt,
                                String error, int maxAttempts) throws SQLException {
        if (maxAttempts < 1 || maxAttempts > 100) throw new IllegalArgumentException("Invalid maxAttempts");
        String safeError = error == null ? "" : error.substring(0, Math.min(1000, error.length()));
        return Sql.exec(tx,
                "UPDATE cluster_outbox SET state=CASE WHEN attempts>=? THEN 'DEAD' ELSE 'PENDING' END,"
                        + "available_at=?,lease_owner='',lease_until=0,last_error=? "
                        + "WHERE event_id=? AND state='LEASED' AND lease_owner=?",
                maxAttempts, Math.max(0L, nextAttempt), safeError, eventId, workerId) == 1;
    }
}
