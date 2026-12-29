package com.minesource.economy.core;

import java.sql.SQLException;

/**
 * SQL-backed lease locks with monotonically increasing fencing tokens.
 * A lock is advisory: every protected writer must also validate the fencing token
 * before applying a side effect. Never use lock ownership alone as a correctness proof.
 */
public final class DistributedLockStore {
    private DistributedLockStore() {}

    public record Lease(String name, String ownerId, long fencingToken, long expiresAt) {}

    public static Lease acquire(Tx tx, String name, String ownerId, long now, long leaseMillis)
            throws SQLException {
        validate(name, ownerId, now, leaseMillis);
        Lease current = Sql.one(tx,
                "SELECT lock_name,owner_id,fencing_token,expires_at FROM cluster_locks WHERE lock_name=?",
                rs -> new Lease(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)), name);
        if (current != null && current.expiresAt() > now && !current.ownerId().equals(ownerId)) return null;
        long token = current == null ? 1L : Math.addExact(current.fencingToken(), 1L);
        long expires = Math.addExact(now, leaseMillis);
        if (current == null) {
            int inserted = Sql.execIgnore(tx,
                    "INSERT INTO cluster_locks(lock_name,owner_id,fencing_token,expires_at,updated_at) "
                            + "VALUES(?,?,?,?,?)", "lock_name", name, ownerId, token, expires, now);
            if (inserted != 1) return null;
        } else {
            int changed = Sql.exec(tx, "UPDATE cluster_locks SET owner_id=?,fencing_token=?,expires_at=?,updated_at=? "
                            + "WHERE lock_name=? AND fencing_token=?",
                    ownerId, token, expires, now, name, current.fencingToken());
            if (changed != 1) return null;
        }
        return new Lease(name, ownerId, token, expires);
    }

    public static boolean renew(Tx tx, Lease lease, long now, long leaseMillis) throws SQLException {
        if (lease == null || now < 0 || leaseMillis < 1_000L || leaseMillis > 300_000L) {
            throw new IllegalArgumentException("Invalid lock lease");
        }
        return Sql.exec(tx, "UPDATE cluster_locks SET expires_at=?,updated_at=? "
                        + "WHERE lock_name=? AND owner_id=? AND fencing_token=? AND expires_at>=?",
                Math.addExact(now, leaseMillis), now, lease.name(), lease.ownerId(),
                lease.fencingToken(), now) == 1;
    }

    /**
     * Advances the durable fencing watermark for a protected resource.
     * Call this in the SAME Tx as the protected write. A stale lease token cannot
     * overwrite a resource already advanced by a newer lease.
     */
    public static boolean fence(Tx tx, String resourceKey, Lease lease, long now) throws SQLException {
        if (tx == null || resourceKey == null || !resourceKey.matches("[A-Za-z0-9_.:-]{1,160}")
                || lease == null || now < 0) {
            throw new IllegalArgumentException("Invalid fencing request");
        }
        // The Lease is immutable and may have been renewed after it was created.
        // Only the database row is authoritative for current expiry and ownership.
        Long valid = Sql.one(tx,
                "SELECT fencing_token FROM cluster_locks WHERE lock_name=? AND owner_id=? "
                        + "AND fencing_token=? AND expires_at>?",
                rs -> rs.getLong(1), lease.name(), lease.ownerId(), lease.fencingToken(), now);
        if (valid == null) return false;
        int updated = Sql.exec(tx,
                "UPDATE cluster_fences SET last_token=?,owner_id=?,updated_at=? "
                        + "WHERE resource_key=? AND last_token<?",
                lease.fencingToken(), lease.ownerId(), now, resourceKey, lease.fencingToken());
        if (updated == 1) return true;
        Long currentToken = Sql.one(tx,
                "SELECT last_token FROM cluster_fences WHERE resource_key=? AND owner_id=?",
                rs -> rs.getLong(1), resourceKey, lease.ownerId());
        if (currentToken != null) return currentToken == lease.fencingToken();
        int inserted = Sql.execIgnore(tx,
                "INSERT INTO cluster_fences(resource_key,last_token,owner_id,updated_at) VALUES(?,?,?,?)",
                "resource_key", resourceKey, lease.fencingToken(), lease.ownerId(), now);
        if (inserted == 1) return true;
        // A concurrent first insert may have won with an older token after our UPDATE
        // saw no row. Retry the monotonic advance before declaring this lease stale.
        int racedUpdate = Sql.exec(tx,
                "UPDATE cluster_fences SET last_token=?,owner_id=?,updated_at=? "
                        + "WHERE resource_key=? AND last_token<?",
                lease.fencingToken(), lease.ownerId(), now, resourceKey, lease.fencingToken());
        if (racedUpdate == 1) return true;
        Long racedToken = Sql.one(tx,
                "SELECT last_token FROM cluster_fences WHERE resource_key=? AND owner_id=?",
                rs -> rs.getLong(1), resourceKey, lease.ownerId());
        return racedToken != null && racedToken == lease.fencingToken();
    }

    public static boolean release(Tx tx, Lease lease, long now) throws SQLException {
        if (lease == null || now < 0) throw new IllegalArgumentException("Invalid lock lease");
        return Sql.exec(tx, "UPDATE cluster_locks SET expires_at=0,updated_at=? "
                        + "WHERE lock_name=? AND owner_id=? AND fencing_token=?",
                now, lease.name(), lease.ownerId(), lease.fencingToken()) == 1;
    }

    private static void validate(String name, String ownerId, long now, long leaseMillis) {
        if (name == null || !name.matches("[A-Za-z0-9_.:-]{1,128}")
                || ownerId == null || ownerId.isBlank() || ownerId.length() > 128
                || now < 0 || leaseMillis < 1_000L || leaseMillis > 300_000L) {
            throw new IllegalArgumentException("Invalid distributed lock request");
        }
    }
}
