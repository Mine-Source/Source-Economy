package com.minesource.economy.core;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import com.minesource.economy.events.EconomicOperationEvent;

/**
 * Persistent idempotency receipts. Call begin and complete in the same Tx as every
 * balance, item, or domain mutation that the operation represents.
 *
 * Receipts are intentionally retained indefinitely: deleting a committed receipt can
 * make a delayed retry execute a second time. Any future archival must preserve a
 * compact tombstone containing operation_id, kind and fingerprint.
 */
public final class OperationStore {
    private OperationStore() {}

    private record Receipt(String kind, String fingerprint, String state) {}

    /**
     * Length-prefixes every field before hashing, avoiding delimiter ambiguities in
     * player names, item payloads, notes, and other caller-controlled values.
     */
    public static String fingerprint(String... fields) {
        if (fields == null) throw new IllegalArgumentException("Operation fingerprint fields are required");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                if (field == null) {
                    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
                } else {
                    byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /**
     * Returns true for a new operation. Returns false for an already committed
     * operation with the exact same kind and fingerprint. Reusing a key for different
     * data is always a hard conflict; callers must never silently treat it as success.
     */
    public static boolean begin(Tx tx, String operationId, String kind, String fingerprint) throws SQLException {
        if (tx == null || operationId == null || operationId.isBlank() || operationId.length() > 128
                || kind == null || !kind.matches("[A-Z0-9_]{1,64}")
                || fingerprint == null || !fingerprint.matches("[0-9a-f]{64}")) {
            throw new EcoException("invalid-amount");
        }

        Receipt prior = Sql.one(tx,
                "SELECT kind,fingerprint,state FROM economic_operations WHERE operation_id=?",
                rs -> new Receipt(rs.getString(1), rs.getString(2), rs.getString(3)), operationId);
        if (prior != null) {
            if (!kind.equals(prior.kind()) || !fingerprint.equals(prior.fingerprint())) {
                throw new EcoException("operation-id-conflict");
            }
            if ("COMMITTED".equals(prior.state())) return false;
            throw new EcoException("operation-incomplete");
        }

        Sql.exec(tx, "INSERT INTO economic_operations(operation_id,kind,fingerprint,state,result,created,completed_at) "
                        + "VALUES(?,?,?,'PENDING','',?,0)",
                operationId, kind, fingerprint, System.currentTimeMillis());
        return true;
    }

    /** Reads a result only after the receipt has committed. */
    public static String result(Tx tx, String operationId) throws SQLException {
        return Sql.one(tx, "SELECT result FROM economic_operations WHERE operation_id=? AND state='COMMITTED'",
                rs -> rs.getString(1), operationId);
    }

    /** Checks a durable receipt without creating a new pending operation. */
    public static boolean committed(Tx tx, String operationId, String kind, String fingerprint) throws SQLException {
        if (tx == null || operationId == null || operationId.isBlank() || operationId.length() > 128
                || kind == null || !kind.matches("[A-Z0-9_]{1,64}")
                || fingerprint == null || !fingerprint.matches("[0-9a-f]{64}")) {
            throw new EcoException("invalid-amount");
        }
        Receipt prior = Sql.one(tx,
                "SELECT kind,fingerprint,state FROM economic_operations WHERE operation_id=?",
                rs -> new Receipt(rs.getString(1), rs.getString(2), rs.getString(3)), operationId);
        if (prior == null) return false;
        if (!kind.equals(prior.kind()) || !fingerprint.equals(prior.fingerprint())) {
            throw new EcoException("operation-id-conflict");
        }
        if (!"COMMITTED".equals(prior.state())) throw new EcoException("operation-incomplete");
        return true;
    }

    /** Must be the final step of the same transaction that began the operation. */
    public static void complete(Tx tx, String operationId, String result) throws SQLException {
        String safeResult = result == null ? "" : result;
        if (safeResult.length() > 4096) throw new EcoException("invalid-amount");
        long completedAt = System.currentTimeMillis();
        int changed = Sql.exec(tx,
                "UPDATE economic_operations SET state='COMMITTED',result=?,completed_at=? "
                        + "WHERE operation_id=? AND state='PENDING'",
                safeResult, completedAt, operationId);
        if (changed != 1) throw new SQLException("Operation receipt could not be completed: " + operationId);
        String kind = Sql.one(tx, "SELECT kind FROM economic_operations WHERE operation_id=?",
                rs -> rs.getString(1), operationId);
        if (kind == null) throw new SQLException("Committed operation kind is missing: " + operationId);
        tx.afterCommit(() -> {
            SourceEconomyPlugin plugin = SourceEconomyPlugin.get();
            if (plugin != null && plugin.isEnabled()) {
                plugin.getServer().getPluginManager().callEvent(
                        new EconomicOperationEvent(operationId, kind, safeResult, completedAt));
            }
        });
    }
}
