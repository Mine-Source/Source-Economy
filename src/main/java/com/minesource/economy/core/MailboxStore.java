package com.minesource.economy.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/** Transactional persistence primitives for idempotent mailbox operations and recoverable delivery claims. */
final class MailboxStore {
    private MailboxStore() {}

    record Claim(long id, String token, int claimAmount, int baseline, int amount, String source) {
        Claim(long id, String token, int claimAmount, int baseline, int amount) {
            this(id, token, claimAmount, baseline, amount, "");
        }
    }
    private record Receipt(String owner, String payloadHash, int amount, String source) {}
    record ItemState(String owner, String payloadHash, int amount, int baseline, String source, String state) {}
    record QuarantineRecord(long id, long pendingItemId, String owner, int amount, String source,
                            String reason, long detectedAt, String status, String payloadHash, String itemData) {}

    static void add(Tx tx, UUID owner, String itemData, int amount, String source, String operationId) throws SQLException {
        if (amount <= 0) return;
        if (owner == null || itemData == null || itemData.isBlank()
                || itemData.length() > 8_388_608
                || source == null || source.length() > 128
                || operationId == null || operationId.isBlank() || operationId.length() > 128) {
            throw new EcoException("invalid-amount");
        }

        String hash = sha256(itemData);
        Receipt prior = Sql.one(tx,
                "SELECT owner,payload_hash,amount,source FROM mailbox_receipts WHERE operation_id=?",
                rs -> new Receipt(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4)), operationId);
        if (prior != null) {
            if (!prior.owner().equals(owner.toString()) || !prior.payloadHash().equals(hash)
                    || prior.amount() != amount || !prior.source().equals(source)) {
                throw new EcoException("mailbox-operation-conflict");
            }
            return;
        }

        Sql.exec(tx, "INSERT INTO mailbox_receipts(operation_id,owner,payload_hash,amount,source,created) VALUES(?,?,?,?,?,?)",
                operationId, owner, hash, amount, source, Sql.now(tx));
        Sql.exec(tx, "INSERT INTO pending_items(owner,item_data,amount,source,ts,delivery_key,claim_token,claim_amount,claimed_at) "
                        + "VALUES(?,?,?,?,?,?,NULL,0,0)",
                owner, itemData, amount, source, Sql.now(tx), operationId);
    }

    static boolean matches(ItemState state, ItemOperation operation) {
        if (state == null || operation == null || !state.owner().equals(operation.owner().toString())
                || !state.payloadHash().equals(sha256(operation.itemData())) || !state.source().equals(operation.source())) return false;
        if ("COMMITTED".equals(state.state())) {
            return state.amount() == operation.amount() && state.baseline() == operation.baseline();
        }
        return "REFUNDED".equals(state.state()) && state.amount() > 0 && state.amount() <= operation.amount();
    }

    static ItemState itemOperation(Tx tx, String operationId) throws SQLException {
        return Sql.one(tx, "SELECT owner,payload_hash,amount,baseline,source,state FROM item_operations WHERE operation_id=?",
                rs -> new ItemState(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getString(5), rs.getString(6)),
                operationId);
    }

    static void commitItemOperation(Tx tx, ItemOperation operation) throws SQLException {
        String hash = sha256(operation.itemData());
        ItemState prior = itemOperation(tx, operation.operationId());
        if (prior != null) {
            verifyItemState(prior, operation.owner(), hash, operation.amount(), operation.baseline(), operation.source());
            if ("COMMITTED".equals(prior.state())) return;
            if ("REFUNDED".equals(prior.state())) throw new EcoException("mailbox-operation-conflict");
        }
        Sql.execUpsert(tx, "INSERT INTO item_operations(operation_id,owner,payload_hash,amount,baseline,source,state,created) "
                        + "VALUES(?,?,?,?,?,?,'COMMITTED',?)", "operation_id", new String[]{"state"},
                operation.operationId(), operation.owner(), hash, operation.amount(), operation.baseline(),
                operation.source(), Sql.now(tx));
    }

    /** Returns false when the matching item operation already committed, so no refund is due. */
    static boolean addRefund(Tx tx, UUID owner, String itemData, int amount, String source, String operationId) throws SQLException {
        String hash = sha256(itemData);
        ItemState prior = itemOperation(tx, operationId);
        if (prior != null) {
            verifyItemState(prior, owner, hash, amount, prior.baseline(), source);
            if ("COMMITTED".equals(prior.state())) return false;
            if ("REFUNDED".equals(prior.state())) {
                add(tx, owner, itemData, amount, source, operationId);
                return true;
            }
        }

        add(tx, owner, itemData, amount, source, operationId);
        if (prior == null) {
            // A terminal refund receipt still carries a valid non-zero baseline.
            // The database invariant requires baseline >= amount for every durable item operation.
            Sql.exec(tx, "INSERT INTO item_operations(operation_id,owner,payload_hash,amount,baseline,source,state,created) "
                            + "VALUES(?,?,?,?,?,?,'REFUNDED',?)",
                    operationId, owner, hash, amount, amount, source, Sql.now(tx));
        } else {
            Sql.exec(tx, "UPDATE item_operations SET amount=?,payload_hash=?,state='REFUNDED' WHERE operation_id=?",
                    amount, hash, operationId);
        }
        return true;
    }

    private static void verifyItemState(ItemState state, UUID owner, String hash, int amount, int baseline, String source) {
        if (!state.owner().equals(owner.toString()) || !state.payloadHash().equals(hash)
                || state.amount() != amount || state.baseline() != baseline || !state.source().equals(source)) {
            throw new EcoException("mailbox-operation-conflict");
        }
    }

    static List<Claim> claims(Tx tx, UUID owner) throws SQLException {
        return Sql.list(tx, "SELECT id,claim_token,claim_amount,claim_baseline,amount,source FROM pending_items "
                        + "WHERE owner=? AND claim_token IS NOT NULL ORDER BY id",
                rs -> new Claim(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5), rs.getString(6)), owner);
    }

    static Claim claim(Tx tx, long rowId, UUID owner) throws SQLException {
        return Sql.one(tx, "SELECT id,claim_token,claim_amount,claim_baseline,amount,source FROM pending_items "
                        + "WHERE id=? AND owner=? AND claim_token IS NOT NULL",
                rs -> new Claim(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5), rs.getString(6)), rowId, owner);
    }

    static List<Mailbox.Row> claimable(Tx tx, UUID owner, int limit) throws SQLException {
        return Sql.list(tx, "SELECT id,item_data,amount,source,ts FROM pending_items "
                        + "WHERE owner=? AND claim_token IS NULL AND amount>0 AND quarantined=0 ORDER BY id LIMIT ?",
                rs -> new Mailbox.Row(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getLong(5)), owner, limit);
    }

    /**
     * Permanently removes an undecodable payload from automatic delivery without
     * deleting or replacing the original row. The quarantine record references the
     * retained pending item, so a manual repair can preserve the original evidence.
     */
    static boolean quarantine(Tx tx, Mailbox.Row row, UUID owner, String reason) throws SQLException {
        if (tx == null || row == null || owner == null || row.id() <= 0 || row.itemData() == null
                || reason == null || reason.isBlank() || reason.length() > 256) return false;

        int changed = Sql.exec(tx,
                "UPDATE pending_items SET quarantined=1,quarantine_reason=? "
                        + "WHERE id=? AND owner=? AND item_data=? AND amount=? AND claim_token IS NULL AND quarantined=0",
                reason, row.id(), owner, row.itemData(), row.amount());
        if (changed == 0) {
            Integer prior = Sql.one(tx, "SELECT quarantined FROM pending_items WHERE id=? AND owner=?",
                    rs -> rs.getInt(1), row.id(), owner);
            return prior != null && prior == 1;
        }

        Sql.execIgnore(tx, "INSERT INTO mailbox_quarantine(pending_item_id,owner,payload_hash,source,reason,detected_at,status) "
                        + "VALUES(?,?,?,?,?,?,'OPEN')", "pending_item_id",
                row.id(), owner, sha256(row.itemData()), row.source() == null ? "" : row.source(),
                reason, Sql.now(tx));
        return true;
    }

    static List<QuarantineRecord> openQuarantines(Tx tx, int limit, int offset) throws SQLException {
        return Sql.list(tx, "SELECT q.id,q.pending_item_id,q.owner,COALESCE(p.amount,0),q.source,q.reason,"
                        + "q.detected_at,q.status,q.payload_hash,p.item_data FROM mailbox_quarantine q "
                        + "LEFT JOIN pending_items p ON p.id=q.pending_item_id WHERE q.status='OPEN' "
                        + "ORDER BY q.detected_at,q.id LIMIT ? OFFSET ?",
                MailboxStore::mapQuarantine, limit, offset);
    }

    static QuarantineRecord quarantine(Tx tx, long id) throws SQLException {
        return Sql.one(tx, "SELECT q.id,q.pending_item_id,q.owner,COALESCE(p.amount,0),q.source,q.reason,"
                        + "q.detected_at,q.status,q.payload_hash,p.item_data FROM mailbox_quarantine q "
                        + "LEFT JOIN pending_items p ON p.id=q.pending_item_id WHERE q.id=?",
                MailboxStore::mapQuarantine, id);
    }

    private static QuarantineRecord mapQuarantine(java.sql.ResultSet rs) throws SQLException {
        return new QuarantineRecord(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getInt(4),
                rs.getString(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9), rs.getString(10));
    }

    /** Releases a retained row only when its exact bytes and quarantine receipt still match. */
    static boolean releaseQuarantine(Tx tx, QuarantineRecord expected) throws SQLException {
        if (tx == null || expected == null || !"OPEN".equals(expected.status())
                || expected.itemData() == null || expected.amount() <= 0) return false;
        if (!expected.payloadHash().equals(sha256(expected.itemData()))) return false;
        int released = Sql.exec(tx,
                "UPDATE pending_items SET quarantined=0,quarantine_reason='' WHERE id=? AND owner=? "
                        + "AND item_data=? AND amount=? AND quarantined=1",
                expected.pendingItemId(), expected.owner(), expected.itemData(), expected.amount());
        if (released != 1) return false;
        int closed = Sql.exec(tx,
                "UPDATE mailbox_quarantine SET status='RELEASED',resolved_at=? "
                        + "WHERE id=? AND pending_item_id=? AND payload_hash=? AND status='OPEN'",
                Sql.now(tx), expected.id(), expected.pendingItemId(), expected.payloadHash());
        if (closed != 1) throw new SQLException("Mailbox quarantine receipt changed while releasing row " + expected.id());
        return true;
    }

    /**
     * Issues an explicitly approved replacement while retaining the original quarantined row
     * and its payload hash as evidence. The deterministic receipt prevents duplicate grants.
     */
    static boolean replaceQuarantine(Tx tx, QuarantineRecord expected, String replacementData,
                                     int replacementAmount) throws SQLException {
        if (tx == null || expected == null || !"OPEN".equals(expected.status())
                || expected.itemData() == null || expected.amount() <= 0
                || replacementData == null || replacementData.isBlank()
                || replacementAmount <= 0 || replacementAmount > 1_000_000) return false;
        if (!expected.payloadHash().equals(sha256(expected.itemData()))) return false;
        UUID owner;
        try { owner = UUID.fromString(expected.owner()); }
        catch (IllegalArgumentException invalidOwner) { return false; }
        long matches = Sql.count(tx,
                "SELECT COUNT(*) FROM pending_items WHERE id=? AND owner=? AND item_data=? AND amount=? AND quarantined=1",
                expected.pendingItemId(), expected.owner(), expected.itemData(), expected.amount());
        if (matches != 1) return false;
        String operationId = "quarantine-replacement:" + expected.id();
        String source = operationId;
        add(tx, owner, replacementData, replacementAmount, source, operationId);
        int closed = Sql.exec(tx,
                "UPDATE mailbox_quarantine SET status='REPLACED',resolved_at=? "
                        + "WHERE id=? AND pending_item_id=? AND payload_hash=? AND status='OPEN'",
                Sql.now(tx), expected.id(), expected.pendingItemId(), expected.payloadHash());
        if (closed != 1) throw new SQLException("Mailbox quarantine receipt changed while replacing row " + expected.id());
        return true;
    }

    /** Returns -1 when the persisted marker cannot be reconciled safely. */
    static int recoveredDelivery(Claim claim, int markerAmount) {
        int delivered = markerAmount - claim.baseline();
        if (delivered < 0 || delivered > Math.min(claim.claimAmount(), claim.amount())) return -1;
        return delivered;
    }

    /** Returns -1 for an impossible marker count; otherwise the exact amount removed before a crash. */
    static int recoveredItemRemoval(ItemOperation operation, int markerAmount) {
        if (operation == null || markerAmount < 0) return -1;
        int removed = operation.baseline() - markerAmount;
        return removed < 0 || removed > operation.amount() ? -1 : removed;
    }

    static boolean claim(Tx tx, long rowId, UUID owner, String token, int amount, int baseline) throws SQLException {
        if (amount <= 0 || baseline < 0 || token == null || token.isBlank()) return false;
        return Sql.exec(tx, "UPDATE pending_items SET claim_token=?,claim_amount=?,claim_baseline=?,claimed_at=? "
                        + "WHERE id=? AND owner=? AND claim_token IS NULL AND amount>=?",
                token, amount, baseline, Sql.now(tx), rowId, owner, amount) == 1;
    }

    /** Acknowledge only the amount actually persisted in the player's playerdata file. */
    static boolean acknowledge(Tx tx, long rowId, UUID owner, String token, int delivered) throws SQLException {
        if (delivered <= 0) return release(tx, rowId, owner, token);
        int n = Sql.exec(tx, "UPDATE pending_items SET amount=amount-?,claim_token=NULL,claim_amount=0,claim_baseline=0,claimed_at=0 "
                        + "WHERE id=? AND owner=? AND claim_token=? AND claim_amount>=? AND amount>=?",
                delivered, rowId, owner, token, delivered, delivered);
        if (n == 0) return false;
        Sql.exec(tx, "DELETE FROM pending_items WHERE id=? AND amount<=0", rowId);
        return true;
    }

    static boolean release(Tx tx, long rowId, UUID owner, String token) throws SQLException {
        return Sql.exec(tx, "UPDATE pending_items SET claim_token=NULL,claim_amount=0,claim_baseline=0,claimed_at=0 "
                        + "WHERE id=? AND owner=? AND claim_token=?",
                rowId, owner, token) == 1;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) out.append(String.format("%02x", b));
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
