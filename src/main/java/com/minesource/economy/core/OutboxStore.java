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
            verifySameEvent(prior, eventType, payload, eventId);
            return false;
        }
        int inserted = Sql.execIgnore(tx,
                "INSERT INTO cluster_outbox(event_id,event_type,payload,state,created_at,available_at) "
                        + "VALUES(?,?,?,'PENDING',?,?)", "event_id",
                eventId, eventType, payload, createdAt, availableAt);
        if (inserted == 1) return true;
        // Another process may have committed this stable event id after our first read.
        Event concurrent = Sql.one(tx,
                "SELECT event_id,event_type,payload,created_at,attempts,lease_owner,lease_until "
                        + "FROM cluster_outbox WHERE event_id=?",
                rs -> new Event(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getLong(4), rs.getInt(5), rs.getString(6), rs.getLong(7)), eventId);
        if (concurrent == null) throw new SQLException("Outbox insert conflicted without a matching event: " + eventId);
        verifySameEvent(concurrent, eventType, payload, eventId);
        return false;
    }

    private static void verifySameEvent(Event prior, String eventType, String payload,
                                         String eventId) throws SQLException {
        if (!prior.eventType().equals(eventType) || !prior.payload().equals(payload)) {
            throw new SQLException("Outbox event id reused with a different payload: " + eventId);
        }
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
    /**
     * Records a consumer receipt in the caller's transaction. Call this in the SAME
     * Tx as the consumer's SQL side effect; a duplicate event returns false.
     * This provides exactly-once application for effects committed in that database
     * transaction, not for arbitrary Bukkit events or external network calls.
     */
    public static boolean recordConsumerReceipt(Tx tx, String eventId, String consumerId,
                                                long processedAt) throws SQLException {
        if (tx == null || eventId == null || eventId.isBlank() || eventId.length() > 128
                || consumerId == null || consumerId.isBlank() || consumerId.length() > 128
                || processedAt < 0) {
            throw new IllegalArgumentException("Invalid consumer receipt");
        }
        return Sql.execIgnore(tx,
                "INSERT INTO cluster_consumer_receipts(event_id,consumer_id,processed_at) VALUES(?,?,?)",
                "event_id,consumer_id", eventId, consumerId, processedAt) == 1;
    }

    /** Requeues a dead per-node delivery after an operator has reconciled its side effects. */
    public static boolean requeueDeadDelivery(Tx tx, String eventId, String consumerId,
                                              long availableAt) throws SQLException {
        if (eventId == null || eventId.isBlank() || consumerId == null || consumerId.isBlank()
                || availableAt < 0) throw new IllegalArgumentException("Invalid dead-letter requeue");
        int changed = Sql.exec(tx,
                "UPDATE cluster_outbox_deliveries SET state='PENDING',attempts=0,available_at=?,"
                        + "lease_owner='',lease_until=0,delivered_at=0,last_error='' "
                        + "WHERE event_id=? AND consumer_id=? AND state='DEAD'",
                availableAt, eventId, consumerId);
        if (changed == 1) {
            Sql.exec(tx, "UPDATE cluster_outbox SET state='PENDING',delivered_at=0 "
                            + "WHERE event_id=? AND state='DEAD'", eventId);
        }
        return changed == 1;
    }

    public record Delivery(Event event, String consumerId) {}

    /**
     * Creates one durable delivery per recently-online server. A server that was
     * offline during fan-out must perform a full state refresh when it rejoins.
     */
    public static int fanOutToOnlineNodes(Tx tx, String eventId, long now,
                                          long heartbeatWindowMillis) throws SQLException {
        if (eventId == null || eventId.isBlank() || now < 0
                || heartbeatWindowMillis < 1_000L || heartbeatWindowMillis > 300_000L) {
            throw new IllegalArgumentException("Invalid outbox fan-out request");
        }
        long cutoff = Math.max(0L, now - heartbeatWindowMillis);
        java.util.List<String> consumers = Sql.list(tx,
                "SELECT server_id FROM cluster_nodes WHERE state='ONLINE' AND instance_id<>'' "
                        + "AND heartbeat_at>=? ORDER BY server_id",
                rs -> rs.getString(1), cutoff);
        int created = 0;
        for (String consumer : consumers) {
            created += Sql.execIgnore(tx,
                    "INSERT INTO cluster_outbox_deliveries(event_id,consumer_id,state,available_at) "
                            + "VALUES(?,?,'PENDING',?)", "event_id,consumer_id",
                    eventId, consumer, now);
        }
        return created;
    }

    /** Locks the node identity row so a restarted process cannot race a stale worker's lease operation. */
    private static boolean ownsConsumerIdentity(Tx tx, String consumerId, String workerId) throws SQLException {
        String current = Sql.one(tx, tx.dialect().selectForUpdate(
                        "SELECT instance_id FROM cluster_nodes WHERE server_id=? AND state='ONLINE'"),
                rs -> rs.getString(1), consumerId);
        return workerId.equals(current);
    }

    /** Claims an event addressed to this server; each server has an independent delivery lease. */
    public static Delivery claimForConsumer(Tx tx, String consumerId, String workerId,
                                            long now, long leaseMillis, int maxAttempts) throws SQLException {
        if (tx == null || consumerId == null || consumerId.isBlank() || consumerId.length() > 128
                || workerId == null || workerId.isBlank() || workerId.length() > 128
                || now < 0 || leaseMillis < 1_000L || leaseMillis > 300_000L
                || maxAttempts < 1 || maxAttempts > 100) {
            throw new IllegalArgumentException("Invalid per-server outbox lease");
        }
        if (!ownsConsumerIdentity(tx, consumerId, workerId)) return null;
        long effectiveNow = Sql.now(tx);
        Sql.exec(tx, "UPDATE cluster_outbox_deliveries SET state='DEAD',lease_owner='',lease_until=0,"
                        + "last_error='Lease expired after maximum attempts' "
                        + "WHERE consumer_id=? AND state='LEASED' AND lease_until<=? AND attempts>=?",
                consumerId, effectiveNow, maxAttempts);
        Sql.exec(tx, "UPDATE cluster_outbox SET state='DEAD' WHERE state<>'DELIVERED' "
                        + "AND EXISTS(SELECT 1 FROM cluster_outbox_deliveries d "
                        + "WHERE d.event_id=cluster_outbox.event_id AND d.state='DEAD')");
        Event event = Sql.one(tx,
                "SELECT o.event_id,o.event_type,o.payload,o.created_at,d.attempts,d.lease_owner,d.lease_until "
                        + "FROM cluster_outbox_deliveries d JOIN cluster_outbox o ON o.event_id=d.event_id "
                        + "WHERE d.consumer_id=? AND d.attempts<? AND "
                        + "((d.state='PENDING' AND d.available_at<=?) OR (d.state='LEASED' AND d.lease_until<=?)) "
                        + "ORDER BY o.created_at,o.event_id LIMIT 1",
                rs -> new Event(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getLong(4), rs.getInt(5), rs.getString(6), rs.getLong(7)),
                consumerId, maxAttempts, effectiveNow, effectiveNow);
        if (event == null) return null;
        long until = Math.addExact(effectiveNow, leaseMillis);
        int changed = Sql.exec(tx,
                "UPDATE cluster_outbox_deliveries SET state='LEASED',lease_owner=?,lease_until=?,attempts=attempts+1 "
                        + "WHERE event_id=? AND consumer_id=? AND attempts<? AND "
                        + "((state='PENDING' AND available_at<=?) OR (state='LEASED' AND lease_until<=?)) "
                        + "AND EXISTS(SELECT 1 FROM cluster_nodes n WHERE n.server_id=? "
                        + "AND n.instance_id=? AND n.state='ONLINE')",
                workerId, until, event.eventId(), consumerId, maxAttempts, effectiveNow, effectiveNow, consumerId, workerId);
        if (changed != 1) return null;
        Event leased = new Event(event.eventId(), event.eventType(), event.payload(),
                event.createdAt(), event.attempts() + 1, workerId, until);
        return new Delivery(leased, consumerId);
    }

    /** Extends a delivery only while this exact process still owns an unexpired lease. */
    public static boolean renewForConsumer(Tx tx, String eventId, String consumerId, String workerId,
                                           long now, long leaseMillis) throws SQLException {
        if (tx == null || eventId == null || eventId.isBlank() || consumerId == null || consumerId.isBlank()
                || workerId == null || workerId.isBlank() || now < 0
                || leaseMillis < 1_000L || leaseMillis > 300_000L) {
            throw new IllegalArgumentException("Invalid per-consumer outbox lease renewal");
        }
        if (!ownsConsumerIdentity(tx, consumerId, workerId)) return false;
        long effectiveNow = Sql.now(tx);
        return Sql.exec(tx, "UPDATE cluster_outbox_deliveries SET lease_until=? "
                        + "WHERE event_id=? AND consumer_id=? AND state='LEASED' "
                        + "AND lease_owner=? AND lease_until>=? "
                        + "AND EXISTS(SELECT 1 FROM cluster_nodes n WHERE n.server_id=? "
                        + "AND n.instance_id=? AND n.state='ONLINE')",
                Math.addExact(effectiveNow, leaseMillis), eventId, consumerId, workerId,
                effectiveNow, consumerId, workerId) == 1;
    }

    public static boolean acknowledgeForConsumer(Tx tx, String eventId, String consumerId,
                                                 String workerId, long now) throws SQLException {
        if (tx == null || eventId == null || eventId.isBlank() || consumerId == null || consumerId.isBlank()
                || workerId == null || workerId.isBlank() || now < 0
                || !ownsConsumerIdentity(tx, consumerId, workerId)) return false;
        long effectiveNow = Sql.now(tx);
        int changed = Sql.exec(tx,
                "UPDATE cluster_outbox_deliveries SET state='DELIVERED',delivered_at=?,lease_owner='',"
                        + "lease_until=0,last_error='' WHERE event_id=? AND consumer_id=? "
                        + "AND state='LEASED' AND lease_owner=? AND lease_until>=? "
                        + "AND EXISTS(SELECT 1 FROM cluster_nodes n WHERE n.server_id=? "
                        + "AND n.instance_id=? AND n.state='ONLINE')",
                effectiveNow, eventId, consumerId, workerId, effectiveNow, consumerId, workerId);
        if (changed == 1) {
            Sql.exec(tx, "UPDATE cluster_outbox SET state='DELIVERED',delivered_at=? "
                            + "WHERE event_id=? AND NOT EXISTS(SELECT 1 FROM cluster_outbox_deliveries "
                            + "WHERE event_id=? AND state<>'DELIVERED')",
                    effectiveNow, eventId, eventId);
        }
        return changed == 1;
    }

    public static boolean retryForConsumer(Tx tx, String eventId, String consumerId, String workerId,
                                           long now, long nextAttempt, String error, int maxAttempts) throws SQLException {
        if (tx == null || eventId == null || eventId.isBlank() || consumerId == null || consumerId.isBlank()
                || workerId == null || workerId.isBlank() || now < 0 || nextAttempt < now
                || maxAttempts < 1 || maxAttempts > 100) {
            throw new IllegalArgumentException("Invalid per-consumer outbox retry");
        }
        if (!ownsConsumerIdentity(tx, consumerId, workerId)) return false;
        long effectiveNow = Sql.now(tx);
        String safeError = error == null ? "" : error.substring(0, Math.min(1000, error.length()));
        int changed = Sql.exec(tx,
                "UPDATE cluster_outbox_deliveries SET state=CASE WHEN attempts>=? THEN 'DEAD' ELSE 'PENDING' END,"
                        + "available_at=?,lease_owner='',lease_until=0,last_error=? "
                        + "WHERE event_id=? AND consumer_id=? AND state='LEASED' AND lease_owner=? AND lease_until>=? "
                        + "AND EXISTS(SELECT 1 FROM cluster_nodes n WHERE n.server_id=? "
                        + "AND n.instance_id=? AND n.state='ONLINE')",
                maxAttempts, Math.max(effectiveNow, nextAttempt), safeError, eventId, consumerId, workerId,
                effectiveNow, consumerId, workerId);
        if (changed == 1) {
            Sql.exec(tx, "UPDATE cluster_outbox SET state='DEAD' "
                            + "WHERE event_id=? AND EXISTS(SELECT 1 FROM cluster_outbox_deliveries "
                            + "WHERE event_id=? AND state='DEAD')",
                    eventId, eventId);
        }
        return changed == 1;
    }

    /**
     * Removes only fully delivered notifications after the retention window.
     * Dead-lettered and pending deliveries are never purged. Child rows are
     * deleted first to preserve the declared foreign keys on every SQL engine.
     */
    public static int purgeDelivered(Tx tx, long now, long retentionMillis, int limit) throws SQLException {
        if (tx == null || now < 0 || retentionMillis < 86_400_000L
                || retentionMillis > 7_776_000_000L || limit < 1 || limit > 500) {
            throw new IllegalArgumentException("Invalid outbox retention request");
        }
        long cutoff = Math.max(0L, now - retentionMillis);
        java.util.List<String> expired = Sql.list(tx,
                "SELECT o.event_id FROM cluster_outbox o WHERE o.state='DELIVERED' "
                        + "AND o.delivered_at>0 AND o.delivered_at<? "
                        + "AND NOT EXISTS(SELECT 1 FROM cluster_outbox_deliveries d "
                        + "WHERE d.event_id=o.event_id AND d.state<>'DELIVERED') "
                        + "ORDER BY o.delivered_at,o.event_id LIMIT ?",
                rs -> rs.getString(1), cutoff, limit);
        int removed = 0;
        for (String eventId : expired) {
            Sql.exec(tx, "DELETE FROM cluster_consumer_receipts WHERE event_id=?", eventId);
            Sql.exec(tx, "DELETE FROM cluster_outbox_deliveries WHERE event_id=? AND state='DELIVERED'", eventId);
            removed += Sql.exec(tx,
                    "DELETE FROM cluster_outbox WHERE event_id=? AND state='DELIVERED' AND delivered_at<? "
                            + "AND NOT EXISTS(SELECT 1 FROM cluster_outbox_deliveries d "
                            + "WHERE d.event_id=cluster_outbox.event_id AND d.state<>'DELIVERED')",
                    eventId, cutoff);
        }
        return removed;
    }

    public record DeadDelivery(String eventId, String eventType, String consumerId,
                               int attempts, String lastError, long createdAt) {}

    /** Bounded dead-letter inspection for administrative recovery tooling. */
    public static java.util.List<DeadDelivery> listDeadDeliveries(Tx tx, int limit) throws SQLException {
        if (limit < 1 || limit > 500) throw new IllegalArgumentException("Invalid dead-letter limit");
        return Sql.list(tx,
                "SELECT o.event_id,o.event_type,d.consumer_id,d.attempts,d.last_error,o.created_at "
                        + "FROM cluster_outbox_deliveries d JOIN cluster_outbox o ON o.event_id=d.event_id "
                        + "WHERE d.state='DEAD' ORDER BY o.created_at,o.event_id,d.consumer_id LIMIT ?",
                rs -> new DeadDelivery(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getLong(6)), limit);
    }

}
