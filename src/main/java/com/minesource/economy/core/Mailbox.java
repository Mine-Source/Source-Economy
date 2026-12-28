package com.minesource.economy.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

/**
 * Durable pending-item ledger. A delivery is claimed without debiting the row, tagged in the player's
 * inventory, synchronously saved to playerdata, and only then acknowledged in SQLite. Recovery reconciles
 * the tag against the durable claim before any pending item can be delivered again.
 */
public final class Mailbox implements Listener {
    private static final Set<UUID> BUSY = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> LOCKED = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> QUARANTINED = ConcurrentHashMap.newKeySet();
    private static final Set<String> QUARANTINED_ITEM_OPERATIONS = ConcurrentHashMap.newKeySet();
    private static final Map<String, UUID> ACTIVE_ITEM_OPERATIONS = new ConcurrentHashMap<>();
    private static final int MAX_ROWS_PER_PASS = 200;
    private static final int MAX_JOURNAL_BYTES = 8 * 1024 * 1024;

    public Mailbox() {}

    public record Row(long id, String itemData, int amount, String source, long ts) {}
    private record Journal(String operationId, UUID owner, String itemData, int amount, String source) {}
    private record ItemJournal(ItemOperation operation, boolean baselineSaved) {}
    private record ItemJournalHeader(String operationId, UUID owner, String source, int amount,
                                     int baseline, boolean baselineSaved) {}

    private static NamespacedKey deliveryKey() {
        return new NamespacedKey(SourceEconomyPlugin.get(), "mailbox-delivery");
    }

    private static boolean hasActiveItemOperations(UUID owner) {
        return ACTIVE_ITEM_OPERATIONS.containsValue(owner);
    }

    private static void unlockIfNoActiveOperations(UUID owner) {
        if (!hasActiveItemOperations(owner)) LOCKED.remove(owner);
    }

    public static void resetActiveOperations() {
        ACTIVE_ITEM_OPERATIONS.clear();
        QUARANTINED_ITEM_OPERATIONS.clear();
        QUARANTINED.clear();
        LOCKED.clear();
        BUSY.clear();
    }

    private static NamespacedKey itemOperationKey() {
        return new NamespacedKey(SourceEconomyPlugin.get(), "item-operation");
    }

    public static void add(Tx tx, UUID owner, String itemData, int amount, String source) throws SQLException {
        add(tx, owner, itemData, amount, source, UUID.randomUUID().toString());
    }

    /** operationId must remain stable when the same refund/journal is retried. */
    public static void add(Tx tx, UUID owner, String itemData, int amount, String source, String operationId) throws SQLException {
        if (amount <= 0) return;
        MailboxStore.add(tx, owner, itemData, amount, source, operationId);
        tx.afterCommit(() -> {
            Player p = Bukkit.getPlayer(owner);
            if (p != null) deliver(p);
        });
    }

    public static void add(Tx tx, UUID owner, ItemStack tmpl, int amount, String source) throws SQLException {
        add(tx, owner, Inv.encode(tmpl), amount, source);
    }

    /** Stores an item template with a stable operation receipt for retry-safe delivery. */
    public static void add(Tx tx, UUID owner, ItemStack tmpl, int amount, String source, String operationId) throws SQLException {
        add(tx, owner, Inv.encode(tmpl), amount, source, operationId);
    }

    /**
     * Persists the refund in a sidecar journal before attempting SQLite. There is deliberately no
     * direct-inventory fallback: an in-memory fallback can be duplicated or lost across a crash.
     */
    public static void refund(UUID owner, ItemStack tmpl, int amount, String source) {
        if (amount <= 0) return;
        SourceEconomyPlugin pl = SourceEconomyPlugin.get();
        if (owner == null || tmpl == null) {
            pl.getLogger().severe("Mailbox refund rejected: missing owner or item. amount=" + amount + " source=" + source);
            return;
        }

        final String data;
        try {
            data = Inv.encode(tmpl.clone());
        } catch (Exception | LinkageError error) {
            pl.getLogger().log(java.util.logging.Level.SEVERE,
                    "Mailbox refund serialization failed; item requires manual recovery. owner=" + owner + " amount=" + amount + " source=" + source, error);
            return;
        }
        if (data == null || data.isBlank()) {
            pl.getLogger().severe("Mailbox refund serialization returned empty data. Manual recovery required. owner="
                    + owner + " amount=" + amount + " source=" + source);
            return;
        }

        refundEncoded(owner, data, amount, source == null ? "refund" : source, UUID.randomUUID().toString());
    }

    private static void refundEncoded(UUID owner, String data, int amount, String source, String operationId) {
        SourceEconomyPlugin pl = SourceEconomyPlugin.get();
        File journal = null;
        try {
            journal = writeJournal(pl, new Journal(operationId, owner, data, amount, source));
        } catch (Exception error) {
            pl.getLogger().log(java.util.logging.Level.SEVERE,
                    "Could not write durable mailbox refund journal; SQLite persistence will still be attempted. owner="
                            + owner + " amount=" + amount + " source=" + source, error);
        }
        if (journal == null) {
            File itemJournal = itemOperationFile(pl, operationId);
            if (itemJournal.isFile()) journal = itemJournal;
        }
        persistRefund(pl, owner, data, amount, source, operationId, journal, 0, null);
    }

    /**
     * Tags and durably removes an exact amount from a player's inventory before an economic transaction.
     * The item-operation journal lets recovery distinguish an untouched stack from a removal interrupted
     * between inventory save and database commit.
     */
    public static ItemOperation prepareRemoval(Player p, ItemStack template, int amount, String source) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Item reservations must run on the server thread");
        if (p == null || !p.isOnline() || template == null || template.getType().isAir()
                || amount <= 0 || source == null || source.isBlank() || source.length() > 128) {
            throw new EcoException("invalid-amount");
        }

        ItemStack one = template.clone();
        one.setAmount(1);
        if (Inv.count(p, one) < amount) throw new EcoException("invalid-amount");
        final String data;
        try {
            data = Inv.encode(one);
        } catch (RuntimeException | LinkageError error) {
            throw new EcoException("invalid-amount");
        }

        UUID owner = p.getUniqueId();
        if (BUSY.contains(owner)) throw new EcoException("mailbox-busy");
        String operationId = UUID.randomUUID().toString();
        ACTIVE_ITEM_OPERATIONS.put(operationId, owner);
        LOCKED.add(owner);
        final int baseline;
        try {
            baseline = tagExistingOperation(p, one, operationId);
            if (baseline < amount) throw new IllegalStateException("Inventory baseline changed during item reservation");
        } catch (RuntimeException | LinkageError error) {
            stripItemOperationToken(p, operationId);
            ACTIVE_ITEM_OPERATIONS.remove(operationId);
            unlockIfNoActiveOperations(owner);
            throw new EcoException("invalid-amount");
        }

        ItemOperation operation = new ItemOperation(operationId, owner, data, amount, baseline, source);
        File journal;
        try {
            // Journal follows the in-memory tag but precedes the first durable save/removal.
            journal = writeItemOperationJournal(SourceEconomyPlugin.get(), operation, false);
        } catch (Exception error) {
            stripItemOperationToken(p, operationId);
            savePlayerData(p, "item operation journal rollback");
            ACTIVE_ITEM_OPERATIONS.remove(operationId);
            unlockIfNoActiveOperations(owner);
            SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                    "Could not write item-operation journal; inventory was not debited. owner=" + owner, error);
            throw new EcoException("database-error");
        }
        if (!savePlayerData(p, "item operation baseline")) {
            stripItemOperationToken(p, operationId);
            if (savePlayerData(p, "item operation baseline rollback")) {
                deleteJournal(SourceEconomyPlugin.get(), journal);
                ACTIVE_ITEM_OPERATIONS.remove(operationId);
                unlockIfNoActiveOperations(owner);
            } else {
                ACTIVE_ITEM_OPERATIONS.remove(operationId);
                Tasks.later(20L, () -> recoverItemOperations(p, () -> {}, 0));
            }
            throw new EcoException("database-error");
        }
        try {
            journal = writeItemOperationJournal(SourceEconomyPlugin.get(), operation, true);
        } catch (Exception error) {
            stripItemOperationToken(p, operationId);
            if (savePlayerData(p, "item operation journal stage rollback")) {
                deleteJournal(SourceEconomyPlugin.get(), journal);
                ACTIVE_ITEM_OPERATIONS.remove(operationId);
                unlockIfNoActiveOperations(owner);
            } else {
                ACTIVE_ITEM_OPERATIONS.remove(operationId);
                Tasks.later(20L, () -> recoverItemOperations(p, () -> {}, 0));
            }
            SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                    "Could not persist item-operation baseline stage; inventory was not debited. owner=" + owner, error);
            throw new EcoException("database-error");
        }

        final int removed;
        final boolean removalSaved;
        try {
            removed = removeItemOperationAmount(p, operationId, amount);
            removalSaved = removed == amount && savePlayerData(p, "item operation removal");
        } catch (RuntimeException | LinkageError error) {
            SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                    "Item removal interrupted; durable journal retained for recovery. owner=" + owner
                            + " operation=" + operationId, error);
            try {
                int removedNow = baseline - countItemOperationToken(p, operationId);
                int restoreLeft = 0;
                if (removedNow >= 0 && removedNow <= amount && removedNow > 0) {
                    restoreLeft = Inv.give(p, withItemOperationToken(Inv.decode(data), operationId), removedNow);
                }
                if (removedNow >= 0 && removedNow <= amount && restoreLeft == 0) {
                    stripItemOperationToken(p, operationId);
                    if (savePlayerData(p, "item operation exception rollback")) {
                        deleteJournal(SourceEconomyPlugin.get(), journal);
                        ACTIVE_ITEM_OPERATIONS.remove(operationId);
                        unlockIfNoActiveOperations(owner);
                    } else {
                        ACTIVE_ITEM_OPERATIONS.remove(operationId);
                        Tasks.later(20L, () -> recoverItemOperations(p, () -> {}, 0));
                    }
                } else {
                    // Keep every surviving token intact so recovery can refund only the amount
                    // that could not be restored to the inventory.
                    ACTIVE_ITEM_OPERATIONS.remove(operationId);
                    Tasks.later(20L, () -> recoverItemOperations(p, () -> {}, 0));
                }
            } catch (RuntimeException | LinkageError restoreError) {
                ACTIVE_ITEM_OPERATIONS.remove(operationId);
                SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                        "Could not restore interrupted item removal; recovery journal retained. owner=" + owner
                                + " operation=" + operationId, restoreError);
                Tasks.later(20L, () -> recoverItemOperations(p, () -> {}, 0));
            }
            throw new EcoException("database-error");
        }
        if (removalSaved) return operation;

        boolean restored = true;
        if (removed > 0) {
            try {
                ItemStack restore = withItemOperationToken(Inv.decode(data), operationId);
                int restoreLeft = Inv.give(p, restore, removed);
                if (restoreLeft > 0) restored = false;
            } catch (RuntimeException | LinkageError restoreError) {
                restored = false;
                SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                        "Could not restore an interrupted item reservation; durable journal retained. owner=" + owner
                                + " operation=" + operationId, restoreError);
            }
        }
        if (restored) stripItemOperationToken(p, operationId);
        if (restored && savePlayerData(p, "item operation rollback")) {
            deleteJournal(SourceEconomyPlugin.get(), journal);
            ACTIVE_ITEM_OPERATIONS.remove(operationId);
            unlockIfNoActiveOperations(owner);
        } else {
            ACTIVE_ITEM_OPERATIONS.remove(operationId);
            Tasks.later(20L, () -> recoverItemOperations(p, () -> {}, 0));
        }
        throw new EcoException("database-error");
    }

    /** Must be called inside the same Tx that creates the listing/trade/order consuming the items. */
    public static void commitItemOperation(Tx tx, ItemOperation operation) throws SQLException {
        MailboxStore.commitItemOperation(tx, operation);
        tx.afterCommit(() -> Tasks.sync(() -> cleanupItemOperation(SourceEconomyPlugin.get(), operation.owner(),
                operation.operationId(), null)));
    }

    /** Refunds a prepared removal with the same operation id, so a retry cannot duplicate it. */
    public static void refundItemOperation(ItemOperation operation) {
        if (operation == null) return;
        refundEncoded(operation.owner(), operation.itemData(), operation.amount(), operation.source(), operation.operationId());
    }

    private static int tagExistingOperation(Player p, ItemStack template, String operationId) {
        NamespacedKey key = itemOperationKey();
        ItemStack[] contents = p.getInventory().getStorageContents();
        int baseline = 0;
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (Inv.isEmpty(item) || !item.isSimilar(template)) continue;
            ItemMeta meta = item.getItemMeta();
            if (meta == null) throw new IllegalStateException("Item operation stack has no metadata");
            meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, operationId);
            if (!item.setItemMeta(meta)) throw new IllegalStateException("Could not tag item operation stack");
            baseline = Math.addExact(baseline, item.getAmount());
            contents[i] = item;
        }
        p.getInventory().setStorageContents(contents);
        return baseline;
    }

    private static int removeItemOperationAmount(Player p, String operationId, int amount) {
        NamespacedKey key = itemOperationKey();
        ItemStack[] contents = p.getInventory().getStorageContents();
        int remaining = amount;
        for (int i = 0; i < contents.length && remaining > 0; i++) {
            ItemStack item = contents[i];
            if (!operationId.equals(itemOperationToken(item, key))) continue;
            int take = Math.min(remaining, item.getAmount());
            if (take >= item.getAmount()) contents[i] = null;
            else item.setAmount(item.getAmount() - take);
            remaining -= take;
        }
        p.getInventory().setStorageContents(contents);
        return amount - remaining;
    }

    private static int countItemOperationToken(Player p, String operationId) {
        int count = 0;
        NamespacedKey key = itemOperationKey();
        for (ItemStack item : p.getInventory().getStorageContents()) {
            if (operationId.equals(itemOperationToken(item, key))) count += item.getAmount();
        }
        return count;
    }

    private static String itemOperationToken(ItemStack item, NamespacedKey key) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    private static ItemStack withItemOperationToken(ItemStack template, String operationId) {
        if (template == null) throw new IllegalStateException("Item operation template is missing");
        ItemStack tagged = template.clone();
        ItemMeta meta = tagged.getItemMeta();
        if (meta == null) throw new IllegalStateException("Item operation item has no metadata");
        meta.getPersistentDataContainer().set(itemOperationKey(), PersistentDataType.STRING, operationId);
        if (!tagged.setItemMeta(meta)) throw new IllegalStateException("Could not tag item operation refund");
        return tagged;
    }

    private static void stripItemOperationToken(Player p, String operationId) {
        NamespacedKey key = itemOperationKey();
        ItemStack[] contents = p.getInventory().getStorageContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (!operationId.equals(itemOperationToken(item, key))) continue;
            ItemMeta meta = item.getItemMeta();
            meta.getPersistentDataContainer().remove(key);
            item.setItemMeta(meta);
            contents[i] = item;
        }
        p.getInventory().setStorageContents(contents);
    }

    private static File itemOperationFile(SourceEconomyPlugin pl, String operationId) {
        return new File(journalDirectory(pl), operationId + ".itemop");
    }

    private static File writeItemOperationJournal(SourceEconomyPlugin pl, ItemOperation operation, boolean baselineSaved) throws IOException {
        File dir = journalDirectory(pl);
        Files.createDirectories(dir.toPath());
        File target = itemOperationFile(pl, operation.operationId());
        File temp = new File(dir, operation.operationId() + ".itemop.tmp");
        byte[] bytes = operation.itemData().getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 0 || bytes.length > MAX_JOURNAL_BYTES) throw new IOException("Item operation payload size is invalid");
        try (FileOutputStream file = new FileOutputStream(temp);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(file))) {
            out.writeInt(1);
            out.writeUTF(operation.operationId());
            out.writeUTF(operation.owner().toString());
            out.writeUTF(operation.source());
            out.writeInt(operation.amount());
            out.writeInt(operation.baseline());
            out.writeBoolean(baselineSaved);
            out.writeInt(bytes.length);
            out.write(bytes);
            out.flush();
            file.getFD().sync();
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    private static ItemJournalHeader readItemOperationHeader(File file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            int version = in.readInt();
            if (version != 1) throw new IOException("Unsupported item operation journal version " + version);
            String operationId = in.readUTF();
            UUID owner = UUID.fromString(in.readUTF());
            String source = in.readUTF();
            int amount = in.readInt();
            int baseline = in.readInt();
            boolean baselineSaved = in.readBoolean();
            if (operationId.isBlank() || source.isBlank() || amount <= 0 || baseline < amount) {
                throw new IOException("Invalid item operation journal header");
            }
            return new ItemJournalHeader(operationId, owner, source, amount, baseline, baselineSaved);
        }
    }

    private static ItemJournal readItemOperationJournal(File file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            int version = in.readInt();
            if (version != 1) throw new IOException("Unsupported item operation journal version " + version);
            String operationId = in.readUTF();
            UUID owner = UUID.fromString(in.readUTF());
            String source = in.readUTF();
            int amount = in.readInt();
            int baseline = in.readInt();
            boolean baselineSaved = in.readBoolean();
            int size = in.readInt();
            if (amount <= 0 || baseline < amount || size <= 0 || size > MAX_JOURNAL_BYTES) {
                throw new IOException("Invalid item operation journal values");
            }
            byte[] bytes = new byte[size];
            in.readFully(bytes);
            if (in.read() != -1) throw new IOException("Trailing bytes in item operation journal");
            return new ItemJournal(new ItemOperation(operationId, owner, new String(bytes, StandardCharsets.UTF_8), amount, baseline, source), baselineSaved);
        }
    }

    private static void cleanupItemOperation(SourceEconomyPlugin pl, UUID owner, String operationId, Runnable completion) {
        File journal = itemOperationFile(pl, operationId);
        Player p = Bukkit.getPlayer(owner);
        if (p == null) {
            ACTIVE_ITEM_OPERATIONS.remove(operationId);
            if (completion != null) completion.run();
            return;
        }
        boolean hasMarker = countItemOperationToken(p, operationId) > 0;
        if (hasMarker) {
            stripItemOperationToken(p, operationId);
            if (!savePlayerData(p, "item operation receipt cleanup")) {
                Tasks.later(20L, () -> cleanupItemOperation(pl, owner, operationId, completion));
                return;
            }
        }
        deleteJournal(pl, journal);
        ACTIVE_ITEM_OPERATIONS.remove(operationId);
        QUARANTINED_ITEM_OPERATIONS.remove(operationId);
        unlockIfNoActiveOperations(owner);
        if (completion != null) completion.run();
        else deliver(p);
    }

    /** Replays durable refund files after the database has completed its migrations. */
    public static void recoverJournal(SourceEconomyPlugin pl) {
        File dir = journalDirectory(pl);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".refund"));
        if (files == null || files.length == 0) return;
        for (File file : files) {
            try {
                Journal journal = readJournal(file);
                persistRefund(pl, journal.owner(), journal.itemData(), journal.amount(), journal.source(),
                        journal.operationId(), file, 0, null);
            } catch (Exception error) {
                pl.getLogger().log(java.util.logging.Level.SEVERE,
                        "Mailbox refund journal is corrupt and was retained for manual recovery: " + file.getName(), error);
            }
        }
    }

    private static void persistRefund(SourceEconomyPlugin pl, UUID owner, String data, int amount, String source,
                                      String operationId, File journal, int attempt, Runnable completion) {
        if (!pl.isEnabled()) {
            pl.getLogger().severe("Mailbox refund remains in durable recovery storage because the plugin is stopping. owner="
                    + owner + " amount=" + amount + " source=" + source + " operation=" + operationId);
            return;
        }
        pl.db().tx(tx -> MailboxStore.addRefund(tx, owner, data, amount, source, operationId))
                .whenComplete((refunded, error) -> {
                    if (error == null) {
                        if (journal != null && journal.getName().endsWith(".refund")) deleteJournal(pl, journal);
                        Tasks.sync(() -> cleanupItemOperation(pl, owner, operationId, completion));
                        return;
                    }
                    if (attempt >= 8) {
                        pl.getLogger().log(java.util.logging.Level.SEVERE,
                                "Mailbox refund remains in durable recovery storage after database retries. owner=" + owner
                                        + " amount=" + amount + " source=" + source + " operation=" + operationId
                                        + " journal=" + (journal == null ? "UNAVAILABLE" : journal.getAbsolutePath()), error);
                        if (journal != null && pl.isEnabled()) {
                            Tasks.later(1_200L, () -> persistRefund(pl, owner, data, amount, source, operationId, journal, 0, completion));
                        }
                        return;
                    }
                    long delay = Math.min(5_000L, 250L << attempt);
                    CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS)
                            .execute(() -> persistRefund(pl, owner, data, amount, source, operationId, journal, attempt + 1, completion));
                });
    }

    private static File journalDirectory(SourceEconomyPlugin pl) {
        return new File(pl.getDataFolder(), "data/mailbox-recovery");
    }

    private static File writeJournal(SourceEconomyPlugin pl, Journal journal) throws IOException {
        File dir = journalDirectory(pl);
        Files.createDirectories(dir.toPath());
        File target = new File(dir, journal.operationId() + ".refund");
        File temp = new File(dir, journal.operationId() + ".tmp");
        byte[] bytes = journal.itemData().getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 0 || bytes.length > MAX_JOURNAL_BYTES) throw new IOException("Mailbox journal payload size is invalid");
        try (FileOutputStream file = new FileOutputStream(temp);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(file))) {
            out.writeInt(1);
            out.writeUTF(journal.operationId());
            out.writeUTF(journal.owner().toString());
            out.writeUTF(journal.source());
            out.writeInt(journal.amount());
            out.writeInt(bytes.length);
            out.write(bytes);
            out.flush();
            file.getFD().sync();
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    private static Journal readJournal(File file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            int version = in.readInt();
            if (version != 1) throw new IOException("Unsupported mailbox journal version " + version);
            String operationId = in.readUTF();
            UUID owner = UUID.fromString(in.readUTF());
            String source = in.readUTF();
            int amount = in.readInt();
            int size = in.readInt();
            if (amount <= 0 || size <= 0 || size > MAX_JOURNAL_BYTES) throw new IOException("Invalid mailbox journal values");
            byte[] bytes = new byte[size];
            in.readFully(bytes);
            if (in.read() != -1) throw new IOException("Trailing bytes in mailbox journal");
            return new Journal(operationId, owner, new String(bytes, StandardCharsets.UTF_8), amount, source);
        }
    }

    private static void deleteJournal(SourceEconomyPlugin pl, File journal) {
        if (journal == null || !journal.exists()) return;
        try {
            Files.deleteIfExists(journal.toPath());
        } catch (IOException error) {
            pl.getLogger().log(java.util.logging.Level.WARNING,
                    "Mailbox receipt committed but its journal file could not be deleted; replay is idempotent: " + journal, error);
        }
    }

    public static List<Row> list(Tx tx, UUID owner, int limit) throws SQLException {
        return Sql.list(tx, "SELECT id,item_data,amount,source,ts FROM pending_items WHERE owner=? ORDER BY id LIMIT ?",
                rs -> new Row(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getLong(5)), owner, limit);
    }

    public static void deliver(Player p) {
        if (p == null || !p.isOnline()) return;
        UUID id = p.getUniqueId();
        if (!BUSY.add(id)) return;
        LOCKED.add(id);
        recoverItemOperations(p, () -> {
            if (!p.isOnline()) {
                BUSY.remove(id);
                LOCKED.remove(id);
                return;
            }
            if (QUARANTINED.contains(id)) {
                loadPending(p, 0, 0);
                return;
            }
            reconcile(p, countTokens(p), 0);
        }, 0);
    }

    private static void recoverItemOperations(Player p, Runnable completion, int attempt) {
        File[] files = journalDirectory(SourceEconomyPlugin.get()).listFiles((dir, name) -> name.endsWith(".itemop"));
        if (files == null || files.length == 0) {
            completion.run();
            return;
        }
        List<ItemJournal> operations = new ArrayList<>();
        for (File file : files) {
            try {
                ItemJournal journal = readItemOperationJournal(file);
                if (journal.operation().owner().equals(p.getUniqueId())
                        && !ACTIVE_ITEM_OPERATIONS.containsKey(journal.operation().operationId())) operations.add(journal);
            } catch (Exception error) {
                UUID owner = p.getUniqueId();
                String operationId = file.getName().endsWith(".itemop")
                        ? file.getName().substring(0, file.getName().length() - ".itemop".length()) : "";
                try {
                    ItemJournalHeader header = readItemOperationHeader(file);
                    if (!header.owner().equals(owner)) continue;
                    operationId = header.operationId();
                    if (!header.baselineSaved()) {
                        // The durable baseline was written, but the removal stage never began.
                        stripItemOperationToken(p, operationId);
                        if (savePlayerData(p, "corrupt pre-removal item journal cleanup")) {
                            deleteJournal(SourceEconomyPlugin.get(), file);
                            continue;
                        }
                    }
                    ACTIVE_ITEM_OPERATIONS.put(operationId, owner);
                    QUARANTINED_ITEM_OPERATIONS.add(operationId);
                    LOCKED.add(owner);
                    QUARANTINED.add(owner);
                    SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                            "Corrupt item-operation journal is ambiguous; player inventory remains locked for manual recovery. owner="
                                    + owner + " operation=" + operationId, error);
                } catch (Exception headerError) {
                    if (!operationId.isBlank() && countItemOperationToken(p, operationId) > 0) {
                        ACTIVE_ITEM_OPERATIONS.put(operationId, owner);
                        QUARANTINED_ITEM_OPERATIONS.add(operationId);
                        LOCKED.add(owner);
                        QUARANTINED.add(owner);
                    }
                    SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                            "Item operation journal is corrupt and requires manual review: " + file.getName(), headerError);
                }
            }
        }
        processItemOperationJournals(p, operations, 0, completion, attempt);
    }

    private static void processItemOperationJournals(Player p, List<ItemJournal> operations, int index,
                                                     Runnable completion, int attempt) {
        if (!p.isOnline()) {
            BUSY.remove(p.getUniqueId());
            LOCKED.remove(p.getUniqueId());
            return;
        }
        if (index >= operations.size()) {
            completion.run();
            return;
        }
        ItemJournal journal = operations.get(index);
        ItemOperation operation = journal.operation();
        File file = itemOperationFile(SourceEconomyPlugin.get(), operation.operationId());
        SourceEconomyPlugin.get().db().tx(tx -> MailboxStore.itemOperation(tx, operation.operationId()))
                .whenComplete((state, error) -> Tasks.sync(() -> {
                    if (!p.isOnline()) {
                        BUSY.remove(p.getUniqueId());
                        LOCKED.remove(p.getUniqueId());
                        return;
                    }
                    if (error != null) {
                        if (attempt % 30 == 0) SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                                "Item operation recovery is waiting for SQLite. owner=" + p.getUniqueId()
                                        + " operation=" + operation.operationId(), error);
                        Tasks.later(20L, () -> processItemOperationJournals(p, operations, index, completion, attempt + 1));
                        return;
                    }

                    if (state != null) {
                        if (!MailboxStore.matches(state, operation)) {
                            ACTIVE_ITEM_OPERATIONS.put(operation.operationId(), operation.owner());
                            QUARANTINED_ITEM_OPERATIONS.add(operation.operationId());
                            LOCKED.add(operation.owner());
                            QUARANTINED.add(operation.owner());
                            SourceEconomyPlugin.get().getLogger().severe("Item operation receipt conflicts with its durable journal; no refund was issued and the player's inventory remains locked for manual recovery. owner="
                                    + operation.owner() + " operation=" + operation.operationId() + " state=" + state.state());
                            processItemOperationJournals(p, operations, index + 1, completion, 0);
                            return;
                        }
                        cleanupItemOperation(SourceEconomyPlugin.get(), operation.owner(), operation.operationId(),
                                () -> processItemOperationJournals(p, operations, index + 1, completion, 0));
                        return;
                    }

                    if (!journal.baselineSaved()) {
                        cleanupItemOperation(SourceEconomyPlugin.get(), operation.owner(), operation.operationId(),
                                () -> processItemOperationJournals(p, operations, index + 1, completion, 0));
                        return;
                    }
                    int present = countItemOperationToken(p, operation.operationId());
                    int removed = MailboxStore.recoveredItemRemoval(operation, present);
                    if (removed < 0) {
                        ACTIVE_ITEM_OPERATIONS.put(operation.operationId(), operation.owner());
                        QUARANTINED_ITEM_OPERATIONS.add(operation.operationId());
                        LOCKED.add(operation.owner());
                        QUARANTINED.add(operation.owner());
                        SourceEconomyPlugin.get().getLogger().severe("Item operation removal is ambiguous; journal quarantined without reissuing items and the player's inventory remains locked for manual recovery. owner="
                                + operation.owner() + " operation=" + operation.operationId() + " baseline="
                                + operation.baseline() + " present=" + present + " requested=" + operation.amount());
                        processItemOperationJournals(p, operations, index + 1, completion, 0);
                        return;
                    }
                    if (removed == 0) {
                        cleanupItemOperation(SourceEconomyPlugin.get(), operation.owner(), operation.operationId(),
                                () -> processItemOperationJournals(p, operations, index + 1, completion, 0));
                        return;
                    }
                    persistRefund(SourceEconomyPlugin.get(), operation.owner(), operation.itemData(), removed, operation.source(),
                            operation.operationId(), file, 0,
                            () -> processItemOperationJournals(p, operations, index + 1, completion, 0));
                }));
    }

    private static void reconcile(Player p, Map<String, Integer> tokens, int attempt) {
        UUID owner = p.getUniqueId();
        SourceEconomyPlugin pl = SourceEconomyPlugin.get();
        pl.db().tx(tx -> {
            Set<String> unresolved = new HashSet<>();
            for (MailboxStore.Claim claim : MailboxStore.claims(tx, owner)) {
                int present = tokens.getOrDefault(claim.token(), 0);
                boolean ok;
                int delivered = MailboxStore.recoveredDelivery(claim, present);
                if (delivered < 0) {
                    unresolved.add(claim.token());
                    pl.getLogger().severe("Mailbox claim marker cannot be reconciled safely; refusing to release or duplicate items. owner="
                            + owner + " row=" + claim.id() + " token=" + claim.token() + " markerAmount=" + present
                            + " baseline=" + claim.baseline() + " claimAmount=" + claim.claimAmount());
                    continue;
                }
                ok = delivered > 0
                        ? MailboxStore.acknowledge(tx, claim.id(), owner, claim.token(), delivered)
                        : MailboxStore.release(tx, claim.id(), owner, claim.token());
                if (!ok) unresolved.add(claim.token());
            }
            return unresolved;
        }).whenComplete((unresolved, error) -> Tasks.sync(() -> {
            if (!p.isOnline()) {
                BUSY.remove(owner);
                LOCKED.remove(owner);
                return;
            }
            if (error != null || unresolved == null) {
                if (!tokens.isEmpty()) LOCKED.add(owner);
                retryReconcile(p, attempt + 1, error);
                return;
            }

            Set<String> safeToStrip = new HashSet<>(tokens.keySet());
            safeToStrip.removeAll(unresolved);
            if (!safeToStrip.isEmpty()) {
                // SQLite has already reconciled these markers. If the playerdata file still contains one
                // after a crash, the next join will strip it again without reissuing the item.
                stripTokens(p, safeToStrip);
            }
            if (!unresolved.isEmpty()) {
                QUARANTINED.add(owner);
                unlockIfNoActiveOperations(owner);
                pl.getLogger().severe("Mailbox claim quarantined for manual reconciliation; no items were reissued and the player's inventory remains locked until an administrator retries recovery. owner="
                        + owner + " unresolvedClaims=" + unresolved);
                loadPending(p, 0, 0);
                return;
            }
            QUARANTINED.remove(owner);
            unlockIfNoActiveOperations(owner);
            loadPending(p, 0, 0);
        }));
    }

    private static void retryReconcile(Player p, int attempt, Throwable error) {
        if (error != null && attempt % 30 == 1) {
            SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                    "Mailbox recovery is waiting for SQLite; inventory remains protected. owner=" + p.getUniqueId(), error);
        }
        if (!p.isOnline()) {
            BUSY.remove(p.getUniqueId());
            LOCKED.remove(p.getUniqueId());
            return;
        }
        Tasks.later(20L, () -> reconcile(p, countTokens(p), attempt));
    }

    private static void loadPending(Player p, int given, int attempt) {
        UUID owner = p.getUniqueId();
        SourceEconomyPlugin.get().db().tx(tx -> MailboxStore.claimable(tx, owner, MAX_ROWS_PER_PASS))
                .whenComplete((rows, error) -> Tasks.sync(() -> {
                    if (!p.isOnline()) {
                        BUSY.remove(owner);
                        LOCKED.remove(owner);
                        return;
                    }
                    if (error != null || rows == null) {
                        if (attempt % 30 == 0) SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                                "Mailbox query failed; pending items remain untouched. owner=" + owner, error);
                        Tasks.later(20L, () -> loadPending(p, given, attempt + 1));
                        return;
                    }
                    if (rows.isEmpty()) {
                        finish(p, given, false);
                        return;
                    }
                    step(p, rows, 0, given);
                }));
    }

    private static void step(Player p, List<Row> rows, int index, int given) {
        UUID owner = p.getUniqueId();
        if (!p.isOnline()) {
            BUSY.remove(owner);
            LOCKED.remove(owner);
            return;
        }
        if (index >= rows.size()) {
            finish(p, given, rows.size() >= MAX_ROWS_PER_PASS);
            return;
        }

        Row row = rows.get(index);
        ItemStack template = Inv.decode(row.itemData());
        if (template == null) {
            SourceEconomyPlugin pl = SourceEconomyPlugin.get();
            pl.db().tx(tx -> MailboxStore.quarantine(tx, row, owner, "item-payload-invalid-or-unsupported"))
                    .whenComplete((quarantined, error) -> Tasks.sync(() -> {
                        if (!p.isOnline()) {
                            BUSY.remove(owner);
                            LOCKED.remove(owner);
                            return;
                        }
                        if (error != null) {
                            pl.getLogger().log(java.util.logging.Level.SEVERE,
                                    "Mailbox item is undecodable and could not be quarantined; original row remains untouched. owner="
                                            + owner + " row=" + row.id(), error);
                        } else if (!Boolean.TRUE.equals(quarantined)) {
                            pl.getLogger().severe("Mailbox item quarantine could not be confirmed; original row remains untouched. owner="
                                    + owner + " row=" + row.id());
                        } else {
                            pl.getLogger().severe("Mailbox item payload quarantined and excluded from delivery. owner="
                                    + owner + " row=" + row.id() + " source=" + row.source());
                        }
                        step(p, rows, index + 1, given);
                    }));
            return;
        }

        int fit = Inv.space(p, template);
        if (fit <= 0) {
            finish(p, given, false);
            Msg.send(p, "mailbox-full");
            return;
        }
        int take = Math.min(fit, row.amount());
        String token = UUID.randomUUID().toString();
        LOCKED.add(owner);
        final int baseline;
        try {
            baseline = tagExisting(p, template, token);
        } catch (RuntimeException | LinkageError tagError) {
            stripTokens(p, Set.of(token));
            savePlayerData(p, "mailbox tag preparation rollback");
            unlockIfNoActiveOperations(owner);
            SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                    "Could not prepare mailbox inventory receipt; pending row retained. owner=" + owner + " row=" + row.id(), tagError);
            finish(p, given, false);
            return;
        }
        if (baseline > 0 && !savePlayerData(p, "mailbox claim baseline")) {
            stripTokens(p, Set.of(token));
            unlockIfNoActiveOperations(owner);
            finish(p, given, false);
            return;
        }

        SourceEconomyPlugin.get().db().tx(tx -> MailboxStore.claim(tx, row.id(), owner, token, take, baseline))
                .whenComplete((claimed, error) -> Tasks.sync(() -> {
                    if (!p.isOnline()) {
                        BUSY.remove(owner);
                        LOCKED.remove(owner);
                        return;
                    }
                    if (error != null || !Boolean.TRUE.equals(claimed)) {
                        stripTokens(p, Set.of(token));
                        savePlayerData(p, "mailbox unclaimed baseline cleanup");
                        if (error != null) {
                            retryReconcile(p, 1, error);
                        } else {
                            reconcile(p, countTokens(p), 0);
                        }
                        return;
                    }

                    int delivered = 0;
                    try {
                        ItemStack tagged = withToken(template, token);
                        Inv.give(p, tagged, take);
                        delivered = countToken(p, token) - baseline;
                    } catch (RuntimeException | LinkageError deliveryError) {
                        delivered = Math.max(0, countToken(p, token) - baseline);
                        SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                                "Mailbox inventory insertion failed; reconciling the exact tagged amount. owner="
                                        + owner + " row=" + row.id() + " delivered=" + delivered, deliveryError);
                    }

                    if (delivered <= 0) {
                        releaseClaim(p, row, token, given);
                        return;
                    }
                    if (delivered > take) {
                        SourceEconomyPlugin.get().getLogger().severe("Mailbox inserted more tagged items than the claim; refusing acknowledgement. owner="
                                + owner + " row=" + row.id() + " inserted=" + delivered + " claim=" + take);
                        retryReconcile(p, 1, null);
                        return;
                    }
                    acknowledgeDelivery(p, row, token, delivered, rows, index, given, 0);
                }));
    }

    private static void releaseClaim(Player p, Row row, String token, int given) {
        UUID owner = p.getUniqueId();
        SourceEconomyPlugin.get().db().tx(tx -> MailboxStore.release(tx, row.id(), owner, token))
                .whenComplete((released, error) -> Tasks.sync(() -> {
                    if (!p.isOnline()) {
                        BUSY.remove(owner);
                        LOCKED.remove(owner);
                        return;
                    }
                    if (error != null || !Boolean.TRUE.equals(released)) {
                        retryReconcile(p, 1, error);
                        return;
                    }
                    stripTokens(p, Set.of(token));
                    unlockIfNoActiveOperations(owner);
                    finish(p, given, false);
                    Msg.send(p, "mailbox-full");
                }));
    }

    private static void acknowledgeDelivery(Player p, Row row, String token, int delivered,
                                             List<Row> rows, int index, int given, int attempt) {
        UUID owner = p.getUniqueId();
        if (!p.isOnline()) {
            BUSY.remove(owner);
            LOCKED.remove(owner);
            return;
        }
        if (!savePlayerData(p, "mailbox delivery claim")) {
            Tasks.later(20L, () -> acknowledgeDelivery(p, row, token, delivered, rows, index, given, attempt + 1));
            return;
        }

        SourceEconomyPlugin.get().db().tx(tx -> MailboxStore.acknowledge(tx, row.id(), owner, token, delivered))
                .whenComplete((acknowledged, error) -> Tasks.sync(() -> {
                    if (!p.isOnline()) {
                        BUSY.remove(owner);
                        LOCKED.remove(owner);
                        return;
                    }
                    if (error != null) {
                        if (attempt % 30 == 0) SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                                "Mailbox acknowledgement is retrying; tagged inventory remains locked. owner="
                                        + owner + " row=" + row.id() + " token=" + token, error);
                        Tasks.later(20L, () -> acknowledgeDelivery(p, row, token, delivered, rows, index, given, attempt + 1));
                        return;
                    }
                    if (!Boolean.TRUE.equals(acknowledged)) {
                        reconcile(p, countTokens(p), 0);
                        return;
                    }

                    stripTokens(p, Set.of(token));
                    unlockIfNoActiveOperations(owner);
                    int total = given + delivered;
                    if (delivered < row.amount()) {
                        finish(p, total, false);
                        Msg.send(p, "mailbox-full");
                    } else {
                        Tasks.later(1L, () -> step(p, rows, index + 1, total));
                    }
                }));
    }

    private static int tagExisting(Player p, ItemStack template, String token) {
        NamespacedKey key = deliveryKey();
        ItemStack[] contents = p.getInventory().getStorageContents();
        int baseline = 0;
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (Inv.isEmpty(item) || !item.isSimilar(template)) continue;
            ItemMeta meta = item.getItemMeta();
            if (meta == null) throw new IllegalStateException("Mailbox stack has no metadata container");
            meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, token);
            if (!item.setItemMeta(meta)) throw new IllegalStateException("Could not tag an existing mailbox stack");
            baseline = Math.addExact(baseline, item.getAmount());
            contents[i] = item;
        }
        p.getInventory().setStorageContents(contents);
        return baseline;
    }

    private static ItemStack withToken(ItemStack template, String token) {
        ItemStack tagged = template.clone();
        ItemMeta meta = tagged.getItemMeta();
        if (meta == null) throw new IllegalStateException("Mailbox item has no metadata container");
        meta.getPersistentDataContainer().set(deliveryKey(), PersistentDataType.STRING, token);
        if (!tagged.setItemMeta(meta)) throw new IllegalStateException("Could not tag mailbox delivery item");
        return tagged;
    }

    private static Map<String, Integer> countTokens(Player p) {
        Map<String, Integer> counts = new HashMap<>();
        NamespacedKey key = deliveryKey();
        for (ItemStack item : p.getInventory().getStorageContents()) {
            String token = token(item, key);
            if (token != null) counts.merge(token, item.getAmount(), Integer::sum);
        }
        return counts;
    }

    private static int countToken(Player p, String token) {
        int count = 0;
        NamespacedKey key = deliveryKey();
        for (ItemStack item : p.getInventory().getStorageContents()) {
            if (token.equals(token(item, key))) count += item.getAmount();
        }
        return count;
    }

    private static String token(ItemStack item, NamespacedKey key) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    private static void stripTokens(Player p, Set<String> tokens) {
        if (tokens.isEmpty()) return;
        NamespacedKey key = deliveryKey();
        ItemStack[] contents = p.getInventory().getStorageContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (item == null || item.getType().isAir() || !item.hasItemMeta()) continue;
            String token = token(item, key);
            if (!tokens.contains(token)) continue;
            ItemMeta meta = item.getItemMeta();
            meta.getPersistentDataContainer().remove(key);
            item.setItemMeta(meta);
            contents[i] = item;
        }
        p.getInventory().setStorageContents(contents);
    }

    private static boolean savePlayerData(Player p, String context) {
        try {
            p.saveData();
            return true;
        } catch (RuntimeException | LinkageError error) {
            SourceEconomyPlugin.get().getLogger().log(java.util.logging.Level.SEVERE,
                    "Could not durably save playerdata during " + context + "; mailbox claim remains protected. owner="
                            + p.getUniqueId(), error);
            return false;
        }
    }

    private static void finish(Player p, int given, boolean more) {
        UUID owner = p.getUniqueId();
        BUSY.remove(owner);
        unlockIfNoActiveOperations(owner);
        if (given > 0 && p.isOnline()) Msg.send(p, "mailbox-delivered", given);
        if (more && p.isOnline()) Tasks.later(1L, () -> deliver(p));
    }

    public record QuarantineInfo(long id, long pendingItemId, String owner, int amount, String source,
                                 String reason, long detectedAt, String status, String payloadHash) {}
    public record RecoveryClaimInfo(long rowId, String token, String source, int pendingAmount,
                                    int claimAmount, int baseline, int present) {}

    private static QuarantineInfo quarantineInfo(MailboxStore.QuarantineRecord row) {
        if (row == null) return null;
        return new QuarantineInfo(row.id(), row.pendingItemId(), row.owner(), row.amount(), row.source(),
                row.reason(), row.detectedAt(), row.status(), row.payloadHash());
    }

    public static List<String> quarantinedItemOperations(UUID owner) {
        if (owner == null) return List.of();
        return QUARANTINED_ITEM_OPERATIONS.stream()
                .filter(operationId -> owner.equals(ACTIVE_ITEM_OPERATIONS.get(operationId)))
                .sorted().toList();
    }

    /** Lists unresolved delivery claims and the tagged item count currently in the online player's inventory. */
    public static CompletableFuture<List<RecoveryClaimInfo>> recoveryClaims(Player player) {
        if (player == null || !player.isOnline()) {
            return CompletableFuture.failedFuture(new EcoException("player-not-found"));
        }
        UUID owner = player.getUniqueId();
        if (!QUARANTINED.contains(owner) || BUSY.contains(owner)) {
            return CompletableFuture.failedFuture(new EcoException("mailbox-not-quarantined"));
        }
        CompletableFuture<List<RecoveryClaimInfo>> result = new CompletableFuture<>();
        SourceEconomyPlugin.get().db().tx(tx -> MailboxStore.claims(tx, owner))
                .whenComplete((claims, error) -> Tasks.sync(() -> {
                    if (error != null) {
                        result.completeExceptionally(Db.unwrap(error));
                        return;
                    }
                    if (!player.isOnline()) {
                        result.completeExceptionally(new EcoException("player-not-found"));
                        return;
                    }
                    List<RecoveryClaimInfo> info = claims.stream().map(claim ->
                            new RecoveryClaimInfo(claim.id(), claim.token(), claim.source(), claim.amount(),
                                    claim.claimAmount(), claim.baseline(), countToken(player, claim.token()))).toList();
                    result.complete(info);
                }));
        return result;
    }

    /**
     * Administrator reconciliation after manually inspecting the player's tagged inventory.
     * delivered is the exact number of items from this claim that are present and retained.
     */
    public static CompletableFuture<Boolean> reconcileClaim(Player player, long rowId, int delivered, String actor) {
        if (player == null || !player.isOnline() || rowId <= 0 || delivered < 0
                || actor == null || actor.isBlank()) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        UUID owner = player.getUniqueId();
        if (!QUARANTINED.contains(owner) || BUSY.contains(owner)) {
            return CompletableFuture.failedFuture(new EcoException("mailbox-not-quarantined"));
        }
        LOCKED.add(owner);
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        SourceEconomyPlugin.get().db().tx(tx -> {
            MailboxStore.Claim claim = MailboxStore.claim(tx, rowId, owner);
            if (claim == null || delivered > claim.claimAmount() || delivered > claim.amount()) return false;
            boolean resolved = delivered > 0
                    ? MailboxStore.acknowledge(tx, rowId, owner, claim.token(), delivered)
                    : MailboxStore.release(tx, rowId, owner, claim.token());
            if (resolved) Audit.log(tx, actor, "mailbox.claim.reconcile", Long.toString(rowId),
                    "delivered=" + delivered + ";source=" + claim.source());
            return resolved;
        }).whenComplete((resolved, error) -> Tasks.sync(() -> {
            if (error != null) {
                result.completeExceptionally(Db.unwrap(error));
                return;
            }
            if (Boolean.TRUE.equals(resolved)) {
                QUARANTINED.remove(owner);
                deliver(player);
            }
            result.complete(Boolean.TRUE.equals(resolved));
        }));
        return result;
    }

    public static CompletableFuture<List<QuarantineInfo>> quarantineList(int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        int safeOffset = Math.max(0, Math.min(1_000_000, offset));
        return SourceEconomyPlugin.get().db().tx(tx -> MailboxStore.openQuarantines(tx, safeLimit, safeOffset).stream()
                .map(Mailbox::quarantineInfo).toList());
    }

    public static CompletableFuture<QuarantineInfo> quarantineInfo(long id) {
        if (id <= 0) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        return SourceEconomyPlugin.get().db().tx(tx -> quarantineInfo(MailboxStore.quarantine(tx, id)));
    }

    /**
     * Revalidates the exact retained payload with the running server's item codec, then
     * releases it atomically. Unsupported or corrupt data remains quarantined and untouched.
     */
    public static CompletableFuture<Boolean> releaseQuarantine(long id, String actor) {
        if (id <= 0 || actor == null || actor.isBlank()) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        SourceEconomyPlugin plugin = SourceEconomyPlugin.get();
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        plugin.db().tx(tx -> MailboxStore.quarantine(tx, id)).whenComplete((entry, readError) -> {
            if (readError != null) {
                result.completeExceptionally(Db.unwrap(readError));
                return;
            }
            if (entry == null || !"OPEN".equals(entry.status()) || entry.itemData() == null) {
                result.complete(false);
                return;
            }
            Tasks.sync(() -> {
                if (Inv.decode(entry.itemData()) == null) {
                    result.completeExceptionally(new EcoException("mailbox-quarantine-unreadable"));
                    return;
                }
                plugin.db().tx(tx -> {
                    boolean released = MailboxStore.releaseQuarantine(tx, entry);
                    if (released) {
                        Audit.log(tx, actor, "mailbox.quarantine.release", Long.toString(id), entry.source());
                        tx.afterCommit(() -> {
                            try {
                                Player owner = Bukkit.getPlayer(UUID.fromString(entry.owner()));
                                if (owner != null) deliver(owner);
                            } catch (IllegalArgumentException invalidOwner) {
                                plugin.getLogger().warning("Released mailbox quarantine has an invalid owner UUID: " + entry.owner());
                            }
                        });
                    }
                    return released;
                }).whenComplete((released, writeError) -> {
                    if (writeError != null) result.completeExceptionally(Db.unwrap(writeError));
                    else result.complete(Boolean.TRUE.equals(released));
                });
            });
        });
        return result;
    }

    /**
     * Replaces a corrupt item with an exact inventory reservation supplied by an administrator.
     * The consumed template units and the replacement mailbox receipt commit atomically; the
     * original quarantined row remains stored as evidence.
     */
    public static CompletableFuture<Boolean> replaceQuarantine(long id, ItemOperation replacement,
                                                                 UUID administrator, String actor, String replacementType) {
        if (!Bukkit.isPrimaryThread()) {
            if (replacement != null) refundItemOperation(replacement);
            return CompletableFuture.failedFuture(new IllegalStateException("Mailbox replacement must be initiated on the server thread"));
        }
        if (id <= 0 || replacement == null || administrator == null || !administrator.equals(replacement.owner())
                || actor == null || actor.isBlank() || replacementType == null || replacementType.isBlank()) {
            if (replacement != null) refundItemOperation(replacement);
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        SourceEconomyPlugin plugin = SourceEconomyPlugin.get();
        CompletableFuture<Boolean> operation = plugin.db().tx(tx -> MailboxStore.quarantine(tx, id)).thenCompose(entry -> {
            if (entry == null || !"OPEN".equals(entry.status()) || entry.amount() <= 0) {
                return CompletableFuture.completedFuture(false);
            }
            return plugin.db().tx(tx -> {
                boolean replaced = MailboxStore.replaceQuarantine(tx, entry, replacement.itemData(), replacement.amount());
                if (replaced) {
                    commitItemOperation(tx, replacement);
                    Audit.log(tx, actor, "mailbox.quarantine.replace", Long.toString(id),
                            replacementType + " x" + replacement.amount());
                    tx.afterCommit(() -> {
                        Player owner = Bukkit.getPlayer(UUID.fromString(entry.owner()));
                        if (owner != null) deliver(owner);
                    });
                }
                return replaced;
            });
        });
        return operation.whenComplete((replaced, error) -> {
            if (error != null || !Boolean.TRUE.equals(replaced)) refundItemOperation(replacement);
        });
    }

    /** Clears a quarantined recovery state after an administrator has reconciled the claim. */
    public static void retryRecovery(UUID owner) {
        if (owner == null) return;
        Player player = Bukkit.getPlayer(owner);
        if (player == null) return;
        QUARANTINED.remove(owner);
        for (String operationId : new HashSet<>(QUARANTINED_ITEM_OPERATIONS)) {
            if (owner.equals(ACTIVE_ITEM_OPERATIONS.get(operationId))) {
                ACTIVE_ITEM_OPERATIONS.remove(operationId, owner);
                QUARANTINED_ITEM_OPERATIONS.remove(operationId);
            }
        }
        unlockIfNoActiveOperations(owner);
        deliver(player);
    }

    public static CompletableFuture<Boolean> retryRecovery(UUID owner, String actor) {
        if (owner == null || actor == null || actor.isBlank()) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        SourceEconomyPlugin plugin = SourceEconomyPlugin.get();
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        plugin.db().tx(tx -> {
            Audit.log(tx, actor, "mailbox.recovery.retry", owner.toString(), "administrator requested recovery retry");
            return null;
        }).whenComplete((ignored, error) -> Tasks.sync(() -> {
            if (error != null) {
                result.completeExceptionally(Db.unwrap(error));
                return;
            }
            Player player = Bukkit.getPlayer(owner);
            if (player == null) {
                result.complete(false);
                return;
            }
            QUARANTINED.remove(owner);
            for (String operationId : new HashSet<>(QUARANTINED_ITEM_OPERATIONS)) {
                if (owner.equals(ACTIVE_ITEM_OPERATIONS.get(operationId))) {
                    ACTIVE_ITEM_OPERATIONS.remove(operationId, owner);
                    QUARANTINED_ITEM_OPERATIONS.remove(operationId);
                }
            }
            unlockIfNoActiveOperations(owner);
            deliver(player);
            result.complete(true);
        }));
        return result;
    }

    private static boolean locked(Player p) {
        UUID owner = p.getUniqueId();
        return LOCKED.contains(owner) || QUARANTINED.contains(owner);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player p && locked(p)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player p && locked(p)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemDamage(PlayerItemDamageEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof Player p && locked(p)) event.setCancelled(true);
    }

    /** Preserve inventory custody if a player dies while a durable item operation is unresolved. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        if (!locked(event.getEntity())) return;
        event.setKeepInventory(true);
        event.getDrops().clear();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID owner = event.getPlayer().getUniqueId();
        BUSY.remove(owner);
        LOCKED.remove(owner);
    }
}
