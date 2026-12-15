package com.economycore.api;

import com.economycore.core.Acct;
import com.economycore.core.Db;
import com.economycore.core.EconomyCore;
import com.economycore.core.Ledger;
import com.economycore.core.Money;
import com.economycore.core.Players;
import com.economycore.core.Sql;
import com.economycore.core.Tasks;
import java.util.concurrent.TimeUnit;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.ServicePriority;

/**
 * Optional Vault bridge. Vault is NOT a compile dependency: the Economy interface is implemented at runtime
 * with a dynamic proxy, so other plugins that use Vault see Source-Economy's default currency.
 * Reads use the committed-balance cache (falling back to a bounded DB read); deposits and withdrawals report success
 * only after the transaction has actually committed.
 */
public final class VaultBridge implements InvocationHandler {
    private final EconomyCore pl;
    private Class<?> respClass;
    private Class<?> typeClass;
    private Class<Object> svc;
    private Object proxy;
    private final Map<String, String> banks = new ConcurrentHashMap<>();   // lower(name) -> id
    private final java.util.Set<String> warnedProviders = ConcurrentHashMap.newKeySet();

    private VaultBridge(EconomyCore pl) { this.pl = pl; }

    /** Registers the Vault Economy service if Vault is present. Never throws. */
    public static void tryRegister(EconomyCore pl) {
        if (!pl.getConfig().getBoolean("vault.enabled", true)) return;
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) return;
        try {
            Class<?> eco = Class.forName("net.milkbowl.vault.economy.Economy");
            VaultBridge b = new VaultBridge(pl);
            b.respClass = Class.forName("net.milkbowl.vault.economy.EconomyResponse", true, eco.getClassLoader());
            b.typeClass = Class.forName("net.milkbowl.vault.economy.EconomyResponse$ResponseType", true, eco.getClassLoader());
            b.proxy = Proxy.newProxyInstance(eco.getClassLoader(), new Class<?>[]{eco}, b);
            @SuppressWarnings({"unchecked", "rawtypes"})
            Class<Object> svc = (Class) eco;
            b.svc = svc;
            boolean force = pl.getConfig().getBoolean("vault.force-priority", false);
            // Coexistence by default: Normal priority. Highest only when the admin explicitly opts into force-priority.
            Bukkit.getServicesManager().register(svc, b.proxy, pl, force ? ServicePriority.Highest : ServicePriority.Normal);
            if (!force) {
                Bukkit.getPluginManager().registerEvents(new org.bukkit.event.Listener() {
                    @org.bukkit.event.EventHandler
                    public void onEnable(org.bukkit.event.server.PluginEnableEvent event) {
                        if (event.getPlugin() != pl) Tasks.later(1L, b::warnOtherProviders);
                    }
                }, pl);
                b.warnOtherProviders();
            }
            if (force) {
                Bukkit.getPluginManager().registerEvents(new org.bukkit.event.Listener() {
                    @org.bukkit.event.EventHandler
                    public void onLoad(org.bukkit.event.server.ServerLoadEvent e) { b.enforce(); }
                    @org.bukkit.event.EventHandler
                    public void onEnable(org.bukkit.event.server.PluginEnableEvent e) {
                        if (e.getPlugin() != pl) com.economycore.core.Tasks.later(1L, b::enforce);
                    }
                }, pl);
                b.enforce();
            }
            b.refreshBanks();
            pl.track(Tasks.timer(1200L, 1200L, b::refreshBanks));
            pl.getLogger().info("Vault detectado: Source-Economy registrado como proveedor de economía (prioridad " + (force ? "máxima, force-priority=true" : "normal") + ").");
        } catch (Throwable t) {
            pl.getLogger().log(Level.WARNING, "No se pudo registrar el puente de Vault", t);
        }
    }

    private void warnOtherProviders() {
        for (var registration : Bukkit.getServicesManager().getRegistrations(svc)) {
            if (registration.getPlugin() == pl) continue;
            String identity = registration.getPlugin().getName() + ":" + registration.getPriority();
            if (warnedProviders.add(identity)) {
                pl.getLogger().warning("Another Vault economy provider is registered: " + registration.getPlugin().getName()
                        + " (" + registration.getPriority() + "). Source-Economy uses NORMAL priority; set vault.force-priority=true only if it should replace it.");
            }
        }
    }

    /** Removes any other Vault economy provider so Source-Economy is always the one in use. */
    private void enforce() {
        try {
            for (var reg : new java.util.ArrayList<>(Bukkit.getServicesManager().getRegistrations(svc))) {
                if (reg.getPlugin() == pl) continue;
                Bukkit.getServicesManager().unregister(svc, reg.getProvider());
                pl.getLogger().info("Proveedor de economía de " + reg.getPlugin().getName() + " desactivado en Vault (vault.force-priority).");
            }
            if (!Bukkit.getServicesManager().isProvidedFor(svc)
                    || Bukkit.getServicesManager().getRegistrations(svc).stream().noneMatch(r -> r.getPlugin() == pl)) {
                Bukkit.getServicesManager().register(svc, proxy, pl, ServicePriority.Highest);
            }
        } catch (Throwable t) {
            pl.getLogger().log(Level.WARNING, "No se pudo forzar la prioridad en Vault", t);
        }
    }

    private String cur() {
        String c = pl.getConfig().getString("vault.currency", "");
        return c != null && pl.currencies().exists(c) ? c.toLowerCase() : pl.currencies().defId();
    }

    /**
     * Resolves names without triggering a Mojang lookup on the server thread.
     * Known offline players are resolved from Source-Economy's own UUID directory.
     */
    @SuppressWarnings("deprecation")
    private OfflinePlayer player(Object o) {
        if (o instanceof OfflinePlayer op) return op;
        if (!(o instanceof String name) || name.isBlank()) return null;
        OfflinePlayer online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        // Paper exposes a non-blocking cache lookup; use it reflectively so the same source
        // compiles against Spigot, where this convenience method is absent.
        try {
            java.lang.reflect.Method cachedLookup = Bukkit.class.getMethod("getOfflinePlayerIfCached", String.class);
            OfflinePlayer cached = (OfflinePlayer) cachedLookup.invoke(null, name);
            if (cached != null) return cached;
        } catch (ReflectiveOperationException ignored) {}
        try {
            UUID uuid;
            try {
                uuid = UUID.fromString(name);
            } catch (IllegalArgumentException notUuid) {
                Players.Ref ref = pl.db().tx(tx -> Players.find(tx, name)).get(main() ? 750 : 5000, TimeUnit.MILLISECONDS);
                if (ref == null) return null;
                uuid = ref.uuid();
            }
            return Bukkit.getOfflinePlayer(uuid);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception unavailable) {
            pl.getLogger().fine("Vault player lookup is unavailable for '" + name + "': " + Db.unwrap(unavailable));
            return null;
        }
    }

    private static double amountOf(Object[] a) {
        if (a == null) return 0;
        for (int i = a.length - 1; i >= 0; i--) if (a[i] instanceof Double d) return d;
        return 0;
    }

    private Object resp(double amount, double balance, String type, String err) {
        try {
            Object t = null;
            for (Object k : typeClass.getEnumConstants()) if (((Enum<?>) k).name().equals(type)) t = k;
            Constructor<?> c = respClass.getConstructor(double.class, double.class, typeClass, String.class);
            return c.newInstance(amount, balance, t, err);
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    private record Out<T>(T val, String err) {
        boolean ok() { return err == null; }
    }

    private static final String PENDING_MSG = "Datos pendientes de cargar, inténtalo de nuevo";

    private static boolean main() { return Bukkit.isPrimaryThread(); }

    private Out<?> failure(Throwable t) {
        Throwable u = com.economycore.core.Db.unwrap(t);
        if (u instanceof InterruptedException) Thread.currentThread().interrupt();
        if (u instanceof com.economycore.core.EcoException e) {
            return new Out<>(null, switch (e.key()) {
                case "insufficient-funds" -> "Fondos insuficientes";
                case "invalid-amount" -> "Cantidad inválida";
                case "vault-timeout" -> "Base de datos ocupada, inténtalo de nuevo";
                default -> e.key();
            });
        }
        pl.getLogger().log(Level.WARNING, "Vault: error de base de datos", u);
        return new Out<>(null, "Error de base de datos");
    }

    /**
     * Returns only a committed result. A queued operation is cancelled on timeout; once the
     * SQLite writer has started, wait for its actual commit/rollback so Vault never receives
     * FAILURE for a transaction that may later debit or credit the account.
     */
    @SuppressWarnings("unchecked")
    private <T> Out<T> confirmed(com.economycore.core.SqlFn<T> fn) {
        java.util.concurrent.atomic.AtomicInteger state = new java.util.concurrent.atomic.AtomicInteger(0); // 0 queued, 1 running, 2 abandoned
        java.util.concurrent.CompletableFuture<T> future = pl.db().tx(tx -> {
            if (!state.compareAndSet(0, 1)) throw new com.economycore.core.EcoException("vault-timeout");
            return fn.apply(tx);
        });
        try {
            return new Out<>(future.get(main() ? 1500 : 5000, TimeUnit.MILLISECONDS), null);
        } catch (java.util.concurrent.TimeoutException timeout) {
            if (state.compareAndSet(0, 2)) return new Out<>(null, "Base de datos ocupada, operación cancelada");
            return awaitOutcome(future);
        } catch (InterruptedException interrupted) {
            if (state.compareAndSet(0, 2)) {
                Thread.currentThread().interrupt();
                return new Out<>(null, "Operación interrumpida antes de comenzar");
            }
            return awaitOutcome(future);
        } catch (Throwable error) {
            return (Out<T>) failure(error);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> Out<T> awaitOutcome(java.util.concurrent.CompletableFuture<T> future) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return new Out<>(future.get(), null);
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (Throwable error) {
                    return (Out<T>) failure(error);
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Committed balance, or null while it cannot be read (never a made-up zero). */
    private BigDecimal balance(UUID u) {
        String c = cur();
        BigDecimal cached = Ledger.CACHE.get(Acct.player(u).key(c));
        if (cached != null) return cached;
        try {
            return pl.db().tx(tx -> Ledger.bal(tx, Acct.player(u), c)).get(main() ? 750 : 5000, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            if (com.economycore.core.Db.unwrap(t) instanceof InterruptedException) Thread.currentThread().interrupt();
            pl.getLogger().warning("Vault: saldo de " + u + " aún no disponible (" + com.economycore.core.Db.unwrap(t).getClass().getSimpleName() + ")");
            return null;
        }
    }

    /** Vault account existence is persisted per exposed currency, not inferred from player resolution. */
    private boolean hasAccount(OfflinePlayer p) {
        if (p == null) return false;
        String c = cur();
        try {
            return pl.db().tx(tx -> Sql.count(tx,
                    "SELECT COUNT(*) FROM balances WHERE owner_type='PLAYER' AND owner_id=? AND currency=?",
                    p.getUniqueId().toString(), c) > 0).get(main() ? 750 : 5000, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            if (com.economycore.core.Db.unwrap(t) instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Creates the exposed account once, applying the configured starting balance exactly once. */
    private boolean createPlayerAccount(OfflinePlayer p) {
        if (p == null) return false;
        String c = cur();
        UUID u = p.getUniqueId();
        Out<Boolean> o = confirmed(tx -> {
            long exists = Sql.count(tx,
                    "SELECT COUNT(*) FROM balances WHERE owner_type='PLAYER' AND owner_id=? AND currency=?",
                    u.toString(), c);
            if (exists == 0) {
                BigDecimal start = pl.currencies().getOrDefault(c).startBalance();
                if (start.signum() > 0) {
                    Ledger.transfer(tx, Acct.SYSTEM, Acct.player(u), c, start, "START", "Vault account creation");
                } else {
                    Ledger.set(tx, Acct.player(u), c, BigDecimal.ZERO);
                }
            }
            return true;
        });
        return o.ok() && Boolean.TRUE.equals(o.val());
    }

    private BigDecimal amt(double d) { return Money.scale(cur(), BigDecimal.valueOf(d)); }

    private static boolean badAmount(double d) { return d < 0 || Double.isNaN(d) || Double.isInfinite(d); }

    private Object withdraw(OfflinePlayer p, double d) {
        if (p == null) return resp(0, 0, "FAILURE", "Jugador no encontrado");
        if (badAmount(d)) return resp(0, 0, "FAILURE", "Cantidad inválida");
        UUID u = p.getUniqueId();
        BigDecimal a = amt(d);
        if (a.signum() == 0) {
            BigDecimal b = balance(u);
            return b == null ? resp(0, 0, "FAILURE", PENDING_MSG) : resp(d, b.doubleValue(), "SUCCESS", null);
        }
        String c = cur();
        Out<BigDecimal> o = confirmed(tx -> {
            Ledger.transfer(tx, Acct.player(u), Acct.SYSTEM, c, a, "VAULT_WITHDRAW", "vault");
            return Ledger.bal(tx, Acct.player(u), c);
        });
        return o.ok() ? resp(d, o.val().doubleValue(), "SUCCESS", null) : resp(0, 0, "FAILURE", o.err());
    }

    private Object deposit(OfflinePlayer p, double d) {
        if (p == null) return resp(0, 0, "FAILURE", "Jugador no encontrado");
        if (badAmount(d)) return resp(0, 0, "FAILURE", "Cantidad inválida");
        UUID u = p.getUniqueId();
        BigDecimal a = amt(d);
        if (a.signum() == 0) {
            BigDecimal b = balance(u);
            return b == null ? resp(0, 0, "FAILURE", PENDING_MSG) : resp(d, b.doubleValue(), "SUCCESS", null);
        }
        String c = cur();
        Out<BigDecimal> o = confirmed(tx -> {
            Ledger.transfer(tx, Acct.SYSTEM, Acct.player(u), c, a, "VAULT_DEPOSIT", "vault");
            return Ledger.bal(tx, Acct.player(u), c);
        });
        return o.ok() ? resp(d, o.val().doubleValue(), "SUCCESS", null) : resp(0, 0, "FAILURE", o.err());
    }


    // ---------------------------------------------------------------- banks

    private void refreshBanks() {
        pl.db().tx(tx -> {
            Map<String, String> n = new java.util.HashMap<>();
            for (String[] r : Sql.list(tx, "SELECT id,name FROM bank_accounts", rs -> new String[]{rs.getString(1), rs.getString(2)})) {
                n.put(r[1].toLowerCase(), r[0]);
            }
            banks.keySet().retainAll(n.keySet()); banks.putAll(n);
            return null;
        });
    }

    private <T> T block(java.util.concurrent.CompletableFuture<T> f) {
        try { return f.get(main() ? 1500 : 5000, TimeUnit.MILLISECONDS); } catch (Throwable t) { return null; }
    }

    private record BankBalance(String currency, BigDecimal amount) {}

    /** Reads the live account row as well as its balance; a stale cache must never resurrect a deleted bank. */
    private java.util.Optional<BankBalance> bankSnapshot(String name) {
        return block(pl.db().tx(tx -> {
            String[] row = Sql.one(tx, "SELECT id,currency FROM bank_accounts WHERE LOWER(name)=LOWER(?)",
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, name);
            if (row == null) return java.util.Optional.empty();
            return java.util.Optional.of(new BankBalance(row[1], Ledger.bal(tx, Acct.bank(row[0]), row[1])));
        }));
    }

    private Object createBank(String name, OfflinePlayer owner) {
        if (owner == null) return resp(0, 0, "FAILURE", "Jugador no encontrado");
        if (name == null || name.isBlank() || name.length() > 32) return resp(0, 0, "FAILURE", "Nombre inválido");
        String c = cur();
        String ownerName = owner.getName() == null ? owner.getUniqueId().toString() : owner.getName();
        UUID ownerId = owner.getUniqueId();
        Out<String> o = confirmed(tx -> {
            if (Sql.count(tx, "SELECT COUNT(*) FROM bank_accounts WHERE LOWER(name)=LOWER(?)", name) > 0) throw new com.economycore.core.EcoException("bank-exists");
            Long mx = Sql.one(tx, "SELECT MAX(CAST(SUBSTR(id,2) AS INTEGER)) FROM bank_accounts", rs -> rs.getLong(1));
            String nid = "B" + ((mx == null || mx < 1000 ? 1000 : mx) + 1);
            Sql.exec(tx, "INSERT INTO bank_accounts(id,name,type,owner,currency,created) VALUES(?,?,'SHARED',?,?,?)", nid, name, ownerId.toString(), c, System.currentTimeMillis());
            Sql.exec(tx, "INSERT INTO bank_members(account,uuid,name,role) VALUES(?,?,?,'OWNER')", nid, ownerId.toString(), ownerName);
            Ledger.set(tx, Acct.bank(nid), c, BigDecimal.ZERO);
            return nid;
        });
        if (!o.ok()) return resp(0, 0, "FAILURE", "bank-exists".equals(o.err()) ? "Ya existe un banco con ese nombre" : o.err());
        banks.put(name.toLowerCase(), o.val());
        return resp(0, 0, "SUCCESS", null);
    }

    private Object deleteBank(String name) {
        if (name == null || name.isBlank()) return resp(0, 0, "FAILURE", "Banco no encontrado");
        Out<Boolean> o = confirmed(tx -> {
            String[] row = Sql.one(tx, "SELECT id,currency FROM bank_accounts WHERE LOWER(name)=LOWER(?)",
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, name);
            if (row == null) throw new com.economycore.core.EcoException("bank-not-found", name);
            String id = row[0], currency = row[1];
            BigDecimal balance = Ledger.bal(tx, Acct.bank(id), currency);
            if (balance.signum() > 0) Ledger.transfer(tx, Acct.bank(id), Acct.SYSTEM, currency, balance, "VAULT_BANK_CLOSE", id);
            Sql.exec(tx, "DELETE FROM bank_members WHERE account=?", id);
            Sql.exec(tx, "DELETE FROM bank_accounts WHERE id=?", id);
            return true;
        });
        if (!o.ok()) return resp(0, 0, "FAILURE", o.err());
        banks.remove(name.toLowerCase());
        return resp(0, 0, "SUCCESS", null);
    }

    private Object bankBalance(String name) {
        if (name == null || name.isBlank()) return resp(0, 0, "FAILURE", "Banco no encontrado");
        java.util.Optional<BankBalance> snapshot = bankSnapshot(name);
        if (snapshot == null) return resp(0, 0, "FAILURE", PENDING_MSG);
        return snapshot.isEmpty() ? resp(0, 0, "FAILURE", "Banco no encontrado")
                : resp(0, snapshot.get().amount().doubleValue(), "SUCCESS", null);
    }

    private Object bankHas(String name, double d) {
        if (name == null || name.isBlank()) return resp(0, 0, "FAILURE", "Banco no encontrado");
        if (badAmount(d)) return resp(0, 0, "FAILURE", "Cantidad inválida");
        java.util.Optional<BankBalance> result = bankSnapshot(name);
        if (result == null) return resp(0, 0, "FAILURE", PENDING_MSG);
        if (result.isEmpty()) return resp(0, 0, "FAILURE", "Banco no encontrado");
        BankBalance snapshot = result.get();
        BigDecimal need = Money.scale(snapshot.currency(), BigDecimal.valueOf(d));
        return snapshot.amount().compareTo(need) >= 0 ? resp(d, snapshot.amount().doubleValue(), "SUCCESS", null)
                : resp(0, snapshot.amount().doubleValue(), "FAILURE", "Fondos insuficientes");
    }

    private Object bankMove(String name, double d, boolean withdraw) {
        if (name == null || name.isBlank()) return resp(0, 0, "FAILURE", "Banco no encontrado");
        if (badAmount(d)) return resp(0, 0, "FAILURE", "Cantidad inválida");
        Out<BigDecimal> o = confirmed(tx -> {
            String[] row = Sql.one(tx, "SELECT id,currency FROM bank_accounts WHERE LOWER(name)=LOWER(?)",
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, name);
            if (row == null) throw new com.economycore.core.EcoException("bank-not-found", name);
            String id = row[0], currency = row[1];
            BigDecimal amount = Money.scale(currency, BigDecimal.valueOf(d));
            if (amount.signum() > 0) {
                if (withdraw) Ledger.transfer(tx, Acct.bank(id), Acct.SYSTEM, currency, amount, "VAULT_BANK_WITHDRAW", id);
                else Ledger.transfer(tx, Acct.SYSTEM, Acct.bank(id), currency, amount, "VAULT_BANK_DEPOSIT", id);
            }
            return Ledger.bal(tx, Acct.bank(id), currency);
        });
        return o.ok() ? resp(d, o.val().doubleValue(), "SUCCESS", null) : resp(0, 0, "FAILURE", o.err());
    }

    private Object bankRole(String name, OfflinePlayer p, boolean ownerOnly) {
        if (name == null || name.isBlank() || p == null) return resp(0, 0, "FAILURE", "Banco o jugador no encontrado");
        Long n = block(pl.db().tx(tx -> {
            String id = Sql.one(tx, "SELECT id FROM bank_accounts WHERE LOWER(name)=LOWER(?)", rs -> rs.getString(1), name);
            if (id == null) return 0L;
            return Sql.count(tx, ownerOnly
                    ? "SELECT COUNT(*) FROM bank_members WHERE account=? AND uuid=? AND role='OWNER'"
                    : "SELECT COUNT(*) FROM bank_members WHERE account=? AND uuid=?", id, p.getUniqueId().toString());
        }));
        return resp(0, 0, n != null && n > 0 ? "SUCCESS" : "FAILURE", null);
    }

    @Override
    public Object invoke(Object proxy, Method m, Object[] a) {
        String n = m.getName();
        switch (n) {
            case "toString": return "Source-Economy-Vault";
            case "hashCode": return System.identityHashCode(proxy);
            case "equals": return a != null && a.length == 1 && proxy == a[0];
            case "isEnabled": return pl.isEnabled();
            case "getName": return "Source-Economy";
            case "hasBankSupport": return true;
            case "fractionalDigits": return pl.currencies().getOrDefault(cur()).decimals();
            case "format": return Money.plain(cur(), amt((Double) a[0]));
            case "currencyNamePlural":
            case "currencyNameSingular": return pl.currencies().getOrDefault(cur()).name();
            case "hasAccount": return hasAccount(player(a[0]));
            case "createPlayerAccount": return createPlayerAccount(player(a[0]));
            case "getBalance": {
                OfflinePlayer p = player(a[0]);
                if (p == null) return 0.0;
                BigDecimal b = balance(p.getUniqueId());
                return b == null ? 0.0 : b.doubleValue(); // Vault's API has no "unknown": has()/withdraw/deposit never act on this value
            }
            case "has": {
                OfflinePlayer p = player(a[0]);
                if (p == null) return false;
                double want = amountOf(a);
                if (badAmount(want)) return false;
                BigDecimal b = balance(p.getUniqueId());
                return b != null && b.compareTo(amt(want)) >= 0;
            }
            case "withdrawPlayer": return withdraw(player(a[0]), amountOf(a));
            case "depositPlayer": return deposit(player(a[0]), amountOf(a));
            case "getBanks": return new java.util.ArrayList<>(banks.keySet());
            case "createBank": return createBank((String) a[0], player(a[1]));
            case "deleteBank": return deleteBank((String) a[0]);
            case "bankBalance": return bankBalance((String) a[0]);
            case "bankHas": return bankHas((String) a[0], (Double) a[1]);
            case "bankWithdraw": return bankMove((String) a[0], (Double) a[1], true);
            case "bankDeposit": return bankMove((String) a[0], (Double) a[1], false);
            case "isBankOwner": return bankRole((String) a[0], player(a[1]), true);
            case "isBankMember": return bankRole((String) a[0], player(a[1]), false);
            default:
                if (n.startsWith("bank") || n.endsWith("Bank") || n.startsWith("isBank")) {
                    if (m.getReturnType() == boolean.class) return false;
                    return resp(0, 0, "NOT_IMPLEMENTED", "Source-Economy no soporta bancos de Vault");
                }
                if (m.getReturnType() == boolean.class) return false;
                if (m.getReturnType() == double.class) return 0.0;
                return null;
        }
    }
}
