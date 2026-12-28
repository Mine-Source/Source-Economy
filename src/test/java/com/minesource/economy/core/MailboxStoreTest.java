package com.minesource.economy.core;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class MailboxStoreTest {
    private Connection database() throws Exception {
        Class.forName("org.sqlite.JDBC");
        Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE pending_items(id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, item_data TEXT, amount INTEGER, source TEXT, ts INTEGER, delivery_key TEXT, claim_token TEXT, claim_amount INTEGER NOT NULL DEFAULT 0, claim_baseline INTEGER NOT NULL DEFAULT 0, claimed_at INTEGER NOT NULL DEFAULT 0)");
            statement.execute("CREATE UNIQUE INDEX idx_pending_delivery_key ON pending_items(delivery_key) WHERE delivery_key IS NOT NULL");
            statement.execute("CREATE UNIQUE INDEX idx_pending_claim_token ON pending_items(claim_token) WHERE claim_token IS NOT NULL");
            statement.execute("CREATE TABLE mailbox_receipts(operation_id TEXT PRIMARY KEY, owner TEXT NOT NULL, payload_hash TEXT NOT NULL, amount INTEGER NOT NULL, source TEXT NOT NULL, created INTEGER NOT NULL)");
            statement.execute("CREATE TABLE item_operations(operation_id TEXT PRIMARY KEY, owner TEXT NOT NULL, payload_hash TEXT NOT NULL, amount INTEGER NOT NULL, baseline INTEGER NOT NULL, source TEXT NOT NULL, state TEXT NOT NULL, created INTEGER NOT NULL)");
            statement.execute("CREATE TRIGGER trg_item_operations_valid_insert BEFORE INSERT ON item_operations "
                    + "WHEN NEW.amount<=0 OR NEW.baseline<NEW.amount OR NEW.state NOT IN ('COMMITTED','REFUNDED') "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_item_operation'); END");
            statement.execute("CREATE TRIGGER trg_item_operations_valid_update BEFORE UPDATE OF amount,baseline,state ON item_operations "
                    + "WHEN NEW.amount<=0 OR NEW.baseline<NEW.amount OR NEW.state NOT IN ('COMMITTED','REFUNDED') "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_item_operation'); END");
        }
        return connection;
    }

    @Test
    void operationReceiptPreventsDuplicateRefundEvenAfterDelivery() throws Exception {
        UUID owner = UUID.randomUUID();
        try (Connection connection = database()) {
            connection.setAutoCommit(false);
            Tx tx = new Tx(connection);
            MailboxStore.add(tx, owner, "item-payload", 10, "test-refund", "operation-1");
            long id = Sql.one(tx, "SELECT id FROM pending_items WHERE delivery_key=?", rs -> rs.getLong(1), "operation-1");
            assertEquals(1, Sql.count(tx, "SELECT COUNT(*) FROM mailbox_receipts"));
            MailboxStore.add(tx, owner, "item-payload", 10, "test-refund", "operation-1");
            assertEquals(1, Sql.count(tx, "SELECT COUNT(*) FROM pending_items"));
            assertTrue(MailboxStore.claim(tx, id, owner, "claim-1", 10, 0));
            assertTrue(MailboxStore.acknowledge(tx, id, owner, "claim-1", 10));
            assertEquals(0, Sql.count(tx, "SELECT COUNT(*) FROM pending_items"));

            // A replay after the pending row was fully consumed must not recreate it.
            MailboxStore.add(tx, owner, "item-payload", 10, "test-refund", "operation-1");
            assertEquals(0, Sql.count(tx, "SELECT COUNT(*) FROM pending_items"));
            assertEquals(1, Sql.count(tx, "SELECT COUNT(*) FROM mailbox_receipts"));
            assertThrows(EcoException.class,
                    () -> MailboxStore.add(tx, owner, "different-payload", 10, "test-refund", "operation-1"));
            connection.commit();
        }
    }

    @Test
    void partialDeliveryDebitsOnlyThePersistedAmountAndKeepsTheRemainder() throws Exception {
        UUID owner = UUID.randomUUID();
        try (Connection connection = database()) {
            connection.setAutoCommit(false);
            Tx tx = new Tx(connection);
            MailboxStore.add(tx, owner, "item-payload", 10, "test", "operation-2");
            long id = Sql.one(tx, "SELECT id FROM pending_items WHERE delivery_key=?", rs -> rs.getLong(1), "operation-2");

            assertTrue(MailboxStore.claim(tx, id, owner, "claim-2", 7, 4));
            assertEquals(10, Sql.<Integer>one(tx, "SELECT amount FROM pending_items WHERE id=?", rs -> rs.getInt(1), id).intValue());
            assertTrue(MailboxStore.acknowledge(tx, id, owner, "claim-2", 4));
            assertEquals(6, Sql.<Integer>one(tx, "SELECT amount FROM pending_items WHERE id=?", rs -> rs.getInt(1), id).intValue());
            assertNull(Sql.one(tx, "SELECT claim_token FROM pending_items WHERE id=?", rs -> rs.getString(1), id));
            connection.commit();
        }
    }

    @Test
    void missingInventoryMarkerReleasesClaimWithoutDebitingItems() throws Exception {
        UUID owner = UUID.randomUUID();
        try (Connection connection = database()) {
            connection.setAutoCommit(false);
            Tx tx = new Tx(connection);
            MailboxStore.add(tx, owner, "item-payload", 8, "test", "operation-3");
            long id = Sql.one(tx, "SELECT id FROM pending_items WHERE delivery_key=?", rs -> rs.getLong(1), "operation-3");
            assertTrue(MailboxStore.claim(tx, id, owner, "claim-3", 5, 2));

            assertTrue(MailboxStore.release(tx, id, owner, "claim-3"));
            assertEquals(8, Sql.<Integer>one(tx, "SELECT amount FROM pending_items WHERE id=?", rs -> rs.getInt(1), id).intValue());
            assertNull(Sql.one(tx, "SELECT claim_token FROM pending_items WHERE id=?", rs -> rs.getString(1), id));
            connection.commit();
        }
    }

    @Test
    void claimCannotBeAcknowledgedForMoreThanItsClaimedAmount() throws Exception {
        UUID owner = UUID.randomUUID();
        try (Connection connection = database()) {
            connection.setAutoCommit(false);
            Tx tx = new Tx(connection);
            MailboxStore.add(tx, owner, "item-payload", 8, "test", "operation-4");
            long id = Sql.one(tx, "SELECT id FROM pending_items WHERE delivery_key=?", rs -> rs.getLong(1), "operation-4");
            assertTrue(MailboxStore.claim(tx, id, owner, "claim-4", 3, 0));
            assertFalse(MailboxStore.acknowledge(tx, id, owner, "claim-4", 4));
            assertEquals(8, Sql.<Integer>one(tx, "SELECT amount FROM pending_items WHERE id=?", rs -> rs.getInt(1), id).intValue());
            assertEquals("claim-4", Sql.one(tx, "SELECT claim_token FROM pending_items WHERE id=?", rs -> rs.getString(1), id));
            connection.commit();
        }
    }

    @Test
    void committedItemOperationCannotBeRefunded() throws Exception {
        UUID owner = UUID.randomUUID();
        try (Connection connection = database()) {
            connection.setAutoCommit(false);
            Tx tx = new Tx(connection);
            ItemOperation operation = new ItemOperation("item-op-1", owner, "item-payload", 3, 7, "trade");
            MailboxStore.commitItemOperation(tx, operation);
            MailboxStore.ItemState state = MailboxStore.itemOperation(tx, "item-op-1");
            assertTrue(MailboxStore.matches(state, operation));
            assertFalse(MailboxStore.addRefund(tx, owner, "item-payload", 3, "trade", "item-op-1"));
            assertEquals(0, Sql.count(tx, "SELECT COUNT(*) FROM pending_items"));
            connection.commit();
        }
    }

    @Test
    void refundReceiptIsIdempotentAndMarksItemOperationRefunded() throws Exception {
        UUID owner = UUID.randomUUID();
        try (Connection connection = database()) {
            connection.setAutoCommit(false);
            Tx tx = new Tx(connection);
            assertTrue(MailboxStore.addRefund(tx, owner, "item-payload", 2, "trade", "item-op-2"));
            assertTrue(MailboxStore.addRefund(tx, owner, "item-payload", 2, "trade", "item-op-2"));
            assertEquals(1, Sql.count(tx, "SELECT COUNT(*) FROM pending_items"));
            assertEquals("REFUNDED", Sql.one(tx, "SELECT state FROM item_operations WHERE operation_id=?",
                    rs -> rs.getString(1), "item-op-2"));
            connection.commit();
        }
    }

    @Test
    void recoveryArithmeticSubtractsExistingStackBaselineAndRejectsAmbiguousMarkers() {
        MailboxStore.Claim claim = new MailboxStore.Claim(1L, "claim", 7, 4, 10);
        assertEquals(3, MailboxStore.recoveredDelivery(claim, 7));
        assertEquals(0, MailboxStore.recoveredDelivery(claim, 4));
        assertEquals(-1, MailboxStore.recoveredDelivery(claim, 3));
        assertEquals(-1, MailboxStore.recoveredDelivery(claim, 12));
    }

    @Test
    void itemOperationRecoveryRefundsOnlyTheUnrestoredRemoval() {
        UUID owner = UUID.randomUUID();
        ItemOperation operation = new ItemOperation("recover-1", owner, "item-payload", 5, 12, "trade");
        assertEquals(0, MailboxStore.recoveredItemRemoval(operation, 12));
        assertEquals(2, MailboxStore.recoveredItemRemoval(operation, 10));
        assertEquals(5, MailboxStore.recoveredItemRemoval(operation, 7));
        assertEquals(-1, MailboxStore.recoveredItemRemoval(operation, 6));
        assertEquals(-1, MailboxStore.recoveredItemRemoval(operation, 13));
    }

    @Test
    void rolledBackOperationLeavesNeitherReceiptNorPendingItems() throws Exception {
        UUID owner = UUID.randomUUID();
        try (Connection connection = database()) {
            connection.setAutoCommit(false);
            Tx tx = new Tx(connection);
            MailboxStore.add(tx, owner, "item-payload", 2, "test", "operation-5");
            connection.rollback();
            assertEquals(0, Sql.count(tx, "SELECT COUNT(*) FROM pending_items"));
            assertEquals(0, Sql.count(tx, "SELECT COUNT(*) FROM mailbox_receipts"));
        }
    }
}
