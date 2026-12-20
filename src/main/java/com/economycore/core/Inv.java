package com.economycore.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

/**
 * Inventory helpers and application-owned, versioned item serialization.
 * New payloads use Paper's data-version-aware NBT codec when it exists. Spigot
 * installations without that API use the legacy Bukkit object stream inside the
 * same checksummed envelope. Unprefixed payloads remain readable for old databases.
 */
public final class Inv {
    private static final int MAX_ITEM_BYTES = 1_048_576;
    private static final String CODEC_PREFIX = "SEI:";
    private Inv() {}

    private record Encoded(String backend, byte[] bytes) {}

    /** Serialises a template (amount normalised to 1). */
    public static String encode(ItemStack it) {
        if (it == null || it.getType().isAir()) throw new IllegalArgumentException("Cannot serialise an empty item");
        ItemStack copy = it.clone();
        copy.setAmount(1);
        return encodePayload(copy);
    }

    /** Serialises an item keeping its amount (vault pages). */
    public static String encodeFull(ItemStack it) {
        if (it == null || it.getType().isAir()) throw new IllegalArgumentException("Cannot serialise an empty item");
        return encodePayload(it.clone());
    }

    private static String encodePayload(ItemStack item) {
        try {
            Encoded encoded = encodeBytes(item);
            byte[] bytes = encoded.bytes();
            if (bytes.length <= 0 || bytes.length > MAX_ITEM_BYTES) {
                throw new IllegalArgumentException("Serialized item exceeds 1 MiB");
            }
            String checksum = sha256(bytes);
            return CODEC_PREFIX + "1:" + encoded.backend() + ":" + checksum + ":"
                    + Base64.getEncoder().encodeToString(bytes);
        } catch (Exception | LinkageError error) {
            if (error instanceof IllegalArgumentException invalid) throw invalid;
            throw new IllegalStateException("Cannot serialise item", error);
        }
    }

    private static Encoded encodeBytes(ItemStack item) throws Exception {
        try {
            Method serialize = ItemStack.class.getMethod("serializeAsBytes");
            Object result = serialize.invoke(item);
            if (!(result instanceof byte[] bytes)) throw new IllegalStateException("ItemStack byte serializer returned an invalid value");
            return new Encoded("P", bytes);
        } catch (NoSuchMethodException unavailableOnSpigot) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (BukkitObjectOutputStream out = new BukkitObjectOutputStream(bos)) {
                out.writeObject(item);
            }
            return new Encoded("B", bos.toByteArray());
        }
    }

    public static ItemStack decode(String data) {
        if (data == null || data.isEmpty()) return null;
        if (data.length() > (MAX_ITEM_BYTES * 4L / 3L) + 128L) return null;
        try {
            if (data.startsWith(CODEC_PREFIX)) return decodeEnvelope(data);
            // Legacy unversioned BukkitObjectOutputStream payload.
            byte[] legacy = Base64.getDecoder().decode(data);
            if (legacy.length <= 0 || legacy.length > MAX_ITEM_BYTES) return null;
            return decodeLegacy(legacy);
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static ItemStack decodeEnvelope(String data) throws Exception {
        String[] parts = data.split(":", 5);
        if (parts.length != 5 || !"SEI".equals(parts[0]) || !"1".equals(parts[1])) return null;
        String backend = parts[2];
        String expected = parts[3];
        if (!expected.matches("[0-9a-f]{64}")) return null;
        byte[] bytes = Base64.getDecoder().decode(parts[4]);
        if (bytes.length <= 0 || bytes.length > MAX_ITEM_BYTES || !expected.equals(sha256(bytes))) return null;

        if ("B".equals(backend)) return decodeLegacy(bytes);
        if (!"P".equals(backend)) return null;
        try {
            Method deserialize = ItemStack.class.getMethod("deserializeBytes", byte[].class);
            Object decoded = deserialize.invoke(null, (Object) bytes);
            return decoded instanceof ItemStack item && !item.getType().isAir() ? item : null;
        } catch (NoSuchMethodException unavailableOnSpigot) {
            // A Paper NBT payload cannot be decoded safely on an API without the
            // corresponding data converter. Keep it quarantinable instead of guessing.
            return null;
        }
    }

    private static ItemStack decodeLegacy(byte[] bytes) {
        try (BukkitObjectInputStream in = new BukkitObjectInputStream(new ByteArrayInputStream(bytes))) {
            Object decoded = in.readObject();
            return decoded instanceof ItemStack item && !item.getType().isAir() ? item : null;
        } catch (Exception error) {
            return null;
        }
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /**
     * Old rows that stored only a material remain supported. A non-empty but invalid
     * payload is not replaced with a Barrier item: it is a data-integrity error.
     */
    public static ItemStack decodeOr(String data, String material) {
        if (data != null && !data.isBlank()) {
            ItemStack item = decode(data);
            if (item == null) throw new EcoException("item-data-corrupt");
            return item;
        }
        Material type = material == null ? null : Material.matchMaterial(material);
        if (type == null || !type.isItem()) throw new EcoException("item-data-corrupt");
        return new ItemStack(type);
    }

    public static String pretty(Material m) {
        String[] parts = m.name().toLowerCase(Locale.ROOT).split("_");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
        }
        return sb.toString();
    }

    public static String name(ItemStack it) {
        if (it == null) return "-";
        ItemMeta m = it.getItemMeta();
        if (m != null && m.hasDisplayName()) return Msg.strip(m.getDisplayName());
        return pretty(it.getType());
    }

    public static boolean isEmpty(ItemStack it) { return it == null || it.getType().isAir() || it.getAmount() <= 0; }

    public static int count(Player p, ItemStack tmpl) {
        int n = 0;
        for (ItemStack s : p.getInventory().getStorageContents()) if (!isEmpty(s) && s.isSimilar(tmpl)) n += s.getAmount();
        return n;
    }

    /** Removes exactly amount similar items; false (and nothing removed) when not enough. */
    public static boolean take(Player p, ItemStack tmpl, int amount) {
        if (amount <= 0) return true;
        if (count(p, tmpl) < amount) return false;
        ItemStack[] c = p.getInventory().getStorageContents();
        int left = amount;
        for (int i = 0; i < c.length && left > 0; i++) {
            ItemStack s = c[i];
            if (isEmpty(s) || !s.isSimilar(tmpl)) continue;
            int t = Math.min(left, s.getAmount());
            left -= t;
            if (t == s.getAmount()) c[i] = null; else s.setAmount(s.getAmount() - t);
        }
        p.getInventory().setStorageContents(c);
        return true;
    }

    /** How many more items of this kind fit in the player's storage. */
    public static int space(Player p, ItemStack tmpl) {
        int max = tmpl.getMaxStackSize();
        int n = 0;
        for (ItemStack s : p.getInventory().getStorageContents()) {
            if (isEmpty(s)) n += max;
            else if (s.isSimilar(tmpl)) n += Math.max(0, max - s.getAmount());
        }
        return n;
    }

    /** Adds items; whatever does not fit is returned (count). */
    public static int give(Player p, ItemStack tmpl, int amount) {
        if (p == null || isEmpty(tmpl) || amount <= 0) return Math.max(0, amount);
        int left = amount;
        int max = Math.max(1, tmpl.getMaxStackSize());
        while (left > 0) {
            int requested = Math.min(max, left);
            ItemStack stack = tmpl.clone();
            stack.setAmount(requested);
            java.util.Map<Integer, ItemStack> rest = p.getInventory().addItem(stack);
            int remaining = 0;
            for (ItemStack leftover : rest.values()) remaining += leftover.getAmount();
            remaining = Math.min(requested, remaining);
            left -= requested - remaining;
            if (remaining > 0) return left;
        }
        return 0;
    }

    public static ItemStack hand(Player p) {
        ItemStack it = p.getInventory().getItemInMainHand();
        return isEmpty(it) ? null : it;
    }
}
