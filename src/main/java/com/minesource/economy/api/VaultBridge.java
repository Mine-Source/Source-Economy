package com.minesource.economy.api;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.Db;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Players;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Tasks;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final SourceEconomyPlugin pl;
    private Class<?> respClass;
    private Class<?> typeClass;
    private Class<Object> svc;
    private Object proxy;
    private final Map<String, String> banks = new ConcurrentHashMap<>();   // lower(name) -> id
    private final Map<String, BankBalance> bankBalances = new ConcurrentHashMap<>();
    private final Map<String, String> bankOwners = new ConcurrentHashMap<>();
    private final Map<String, java.util.Set<String>> bankMembers = new ConcurrentHashMap<>();
    private final AtomicBoolean bankRefreshPending = new AtomicBoolean();
    private final java.util.Set<String> warnedProviders = ConcurrentHashMap.newKeySet();

    private VaultBridge(SourceEconomyPlugin pl) { this.pl = pl; }

    /** Registers the Vault Economy service if Vault is present. Never throws. */
    public static void tryRegister(SourceEconomyPlugin pl) {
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
                        if (e.getPlugin() != pl) com.minesource.economy.core.Tasks.later(1L, b::enforce);
                    }
                }, pl);
                b.enforce();
            }
            b.refreshBanks();
            pl.track(Tasks.timer(100L, 100L, b::refreshBanks));
            pl.getLogger().info("Vault detectado: Source Economy registrado como proveedor de economía (prioridad " + (force ? "máxima, force-priority=true" : "normal") + ").");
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
                        + " (" + registration.getPriority() + "). Source Economy uses NORMAL priority; set vault.force-priority=true only if it should replace it.");
            }
        }
    }

    /** Removes any other Vault economy provider so Source Economy is always the one in use. */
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
     * Known offline players are resolved from Source Economy's own UUID directory.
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
                if (main()) return null;
                Players.Ref ref = pl.db().tx(tx -> Players.find(tx, name)).get(5000, TimeUnit.MILLISECONDS);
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
    private static final long COMMIT_SETTLE_BUDGET_MS = 750L;

    private static boolean main() { return Bukkit.isPrimaryThread(); }

    private Out<?> failure(Throwable t) {
        Throwable u = com.minesource.economy.core.Db.unwrap(t);
        if (u instanceof InterruptedException) Thread.currentThread().interrupt();
        if (u instanceof com.minesource.economy.core.EcoException e) {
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
     * Returns only a committed result. If a synchronous Vault caller times out before
     * commit begins, the queued/running transaction is cancelled and rolled back.
     * Once commit starts, its actual result is awaited for a bounded settle window.
     */
    @SuppressWarnings("unchecked")
    private <T> Out<T> confirmed(com.minesource.economy.core.SqlFn<T> fn) {
        Db.CancellableTransaction<T> operation = pl.db().txCancellable(fn);
        long budget = main() ? 100L : 5000L;
        try {
            return new Out<>(operation.future().get(budget, TimeUnit.MILLISECONDS), null);
        } catch (java.util.concurrent.TimeoutException timeout) {
            if (operation.cancelBeforeCommit()) {
                return new Out<>(null, "Base de datos ocupada; operación cancelada antes del commit");
            }
            try {
                return new Out<>(operation.future().get(COMMIT_SETTLE_BUDGET_MS, TimeUnit.MILLISECONDS), null);
            } catch (java.util.concurrent.TimeoutException unresolved) {
                pl.getLogger().severe("Vault transaction crossed its commit boundary but did not resolve within the bounded settle window. "
                        + "The caller received FAILURE; inspect SQLite/storage health immediately.");
                return new Out<>(null, "Resultado incierto; no repitas la operación. Consulta el saldo antes de reintentar.");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                pl.getLogger().severe("Vault caller was interrupted after commit began; operation outcome is uncertain. Do not retry until balance is checked.");
                return new Out<>(null, "Resultado incierto; no repitas la operación. Consulta el saldo antes de reintentar.");
            } catch (Throwable error) {
                return (Out<T>) failure(error);
            }
        } catch (InterruptedException interrupted) {
            if (operation.cancelBeforeCommit()) {
                Thread.currentThread().interrupt();
                return new Out<>(null, "Operación interrumpida antes de comenzar");
            }
            try {
                return new Out<>(operation.future().get(COMMIT_SETTLE_BUDGET_MS, TimeUnit.MILLISECONDS), null);
            } catch (java.util.concurrent.TimeoutException unresolved) {
                pl.getLogger().severe("Interrupted Vault caller left a transaction past its commit boundary unresolved. Do not retry until balance is checked.");
                Thread.currentThread().interrupt();
                return new Out<>(null, "Resultado incierto; no repitas la operación. Consulta el saldo antes de reintentar.");
            } catch (InterruptedException unresolved) {
                pl.getLogger().severe("Vault caller was interrupted again while commit outcome remained unresolved. Do not retry until balance is checked.");
                Thread.currentThread().interrupt();
                return new Out<>(null, "Resultado incierto; no repitas la operación. Consulta el saldo antes de reintentar.");
            } catch (Throwable error) {
                Thread.currentThread().interrupt();
                return (Out<T>) failure(error);
            }
        } catch (Throwable error) {
            return (Out<T>) failure(error);
        }
    }

    /** Committed balance, or null while it cannot be read (never a made-up zero). */
    private BigDecimal balance(UUID u) {
        String c = cur();
        BigDecimal cached = Ledger.CACHE.get(Acct.player(u).key(c));
        if (cached != null) return cached;
        if (main()) return null;
        try {
            return pl.db().tx(tx -> Ledger.bal(tx, Acct.player(u), c)).get(5000, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            if (com.minesource.economy.core.Db.unwrap(t) instanceof InterruptedException) Thread.currentThread().interrupt();
            pl.getLogger().warning("Vault: saldo de " + u + " aún no disponible (" + com.minesource.economy.core.Db.unwrap(t).getClass().getSimpleName() + ")");
            return null;
        }
    }

    /** Vault account existence is persisted per exposed currency, not inferred from player resolution. */
    private boolean hasAccount(OfflinePlayer p) {
        if (p == null) return false;
        String c = cur();
        if (main()) return Ledger.CACHE.containsKey(Acct.player(p.getUniqueId()).key(c));
        try {
            return pl.db().tx(tx -> Sql.count(tx,
                    "SELECT COUNT(*) FROM balances WHERE owner_type='PLAYER' AND owner_id=? AND currency=?",
                    p.getUniqueId().toString(), c) > 0).get(5000, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            if (com.minesource.economy.core.Db.unwrap(t) instanceof InterruptedException) Thread.currentThread().interrupt();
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
        if (!bankRefreshPending.compareAndSet(false, true)) return;
        pl.db().tx(tx -> {
            Map<String, String> nextBanks = new java.util.HashMap<>();
            Map<String, BankBalance> nextBalances = new java.util.HashMap<>();
            Map<String, String> nextOwners = new java.util.HashMap<>();
            Map<String, java.util.Set<String>> nextMembers = new java.util.HashMap<>();
            for (String[] row : Sql.list(tx,
                    "SELECT id,name,currency,owner FROM bank_accounts",
                    rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)})) {
                String key = row[1].toLowerCase(java.util.Locale.ROOT);
                nextBanks.put(key, row[0]);
                nextOwners.put(key, row[3]);
                nextBalances.put(key, new BankBalance(row[2], Ledger.bal(tx, Acct.bank(row[0]), row[2])));
                nextMembers.put(key, new java.util.HashSet<>());
            }
            for (String[] row : Sql.list(tx,
                    "SELECT a.name,m.uuid FROM bank_members m JOIN bank_accounts a ON a.id=m.account",
                    rs -> new String[]{rs.getString(1), rs.getString(2)})) {
                String key = row[0].toLowerCase(java.util.Locale.ROOT);
                nextMembers.computeIfAbsent(key, ignored -> new java.util.HashSet<>()).add(row[1]);
            }
            banks.clear();
            banks.putAll(nextBanks);
            bankBalances.clear();
            bankBalances.putAll(nextBalances);
            bankOwners.clear();
            bankOwners.putAll(nextOwners);
            bankMembers.clear();
            bankMembers.putAll(nextMembers);
            return null;
        }).whenComplete((ignored, error) -> {
            bankRefreshPending.set(false);
            if (error != null) {
                pl.getLogger().fine("Vault bank cache refresh failed: " + Db.unwrap(error).getClass().getSimpleName());
            }
        });
    }

    private <T> T block(java.util.concurrent.CompletableFuture<T> f) {
        if (main()) return null;
        try { return f.get(5000, TimeUnit.MILLISECONDS); } catch (Throwable t) { return null; }
    }

    private record BankBalance(String currency, BigDecimal amount) {}

    /** Reads the live account row as well as its balance; a stale cache must never resurrect a deleted bank. */
    private java.util.Optional<BankBalance> bankSnapshot(String name) {
        if (name == null || name.isBlank()) return java.util.Optional.empty();
        String key = name.toLowerCase(java.util.Locale.ROOT);
        if (main()) {
            if (!banks.containsKey(key)) return java.util.Optional.empty();
            BankBalance cached = bankBalances.get(key);
            return cached == null ? null : java.util.Optional.of(cached);
        }
        return block(pl.db().tx(tx -> {
            String[] row = Sql.one(tx, "SELECT id,currency FROM bank_accounts WHERE " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"),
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
            if (Sql.count(tx, "SELECT COUNT(*) FROM bank_accounts WHERE " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"), name) > 0) throw new com.minesource.economy.core.EcoException("bank-exists");
            Long mx = Sql.one(tx, "SELECT MAX(" + tx.dialect().castInteger("SUBSTR(id,2)") + ") FROM bank_accounts", rs -> rs.getLong(1));
            String nid = "B" + ((mx == null || mx < 1000 ? 1000 : mx) + 1);
            Sql.exec(tx, "INSERT INTO bank_accounts(id,name,type,owner,currency,created) VALUES(?,?,'SHARED',?,?,?)", nid, name, ownerId.toString(), c, System.currentTimeMillis());
            Sql.exec(tx, "INSERT INTO bank_members(account,uuid,name,role) VALUES(?,?,?,'OWNER')", nid, ownerId.toString(), ownerName);
            Ledger.set(tx, Acct.bank(nid), c, BigDecimal.ZERO);
            return nid;
        });
        if (!o.ok()) return resp(0, 0, "FAILURE", "bank-exists".equals(o.err()) ? "Ya existe un banco con ese nombre" : o.err());
        String key = name.toLowerCase(java.util.Locale.ROOT);
        banks.put(key, o.val());
        bankBalances.put(key, new BankBalance(c, BigDecimal.ZERO));
        bankOwners.put(key, ownerId.toString());
        bankMembers.put(key, new java.util.HashSet<>(java.util.Set.of(ownerId.toString())));
        return resp(0, 0, "SUCCESS", null);
    }

    private Object deleteBank(String name) {
        if (name == null || name.isBlank()) return resp(0, 0, "FAILURE", "Banco no encontrado");
        Out<Boolean> o = confirmed(tx -> {
            String[] row = Sql.one(tx, "SELECT id,currency FROM bank_accounts WHERE " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"),
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, name);
            if (row == null) throw new com.minesource.economy.core.EcoException("bank-not-found", name);
            String id = row[0], currency = row[1];
            BigDecimal balance = Ledger.bal(tx, Acct.bank(id), currency);
            if (balance.signum() > 0) Ledger.transfer(tx, Acct.bank(id), Acct.SYSTEM, currency, balance, "VAULT_BANK_CLOSE", id);
            Sql.exec(tx, "DELETE FROM bank_members WHERE account=?", id);
            Sql.exec(tx, "DELETE FROM bank_accounts WHERE id=?", id);
            return true;
        });
        if (!o.ok()) return resp(0, 0, "FAILURE", o.err());
        String key = name.toLowerCase(java.util.Locale.ROOT);
        banks.remove(key);
        bankBalances.remove(key);
        bankOwners.remove(key);
        bankMembers.remove(key);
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
            String[] row = Sql.one(tx, "SELECT id,currency FROM bank_accounts WHERE " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"),
                    rs -> new String[]{rs.getString(1), rs.getString(2)}, name);
            if (row == null) throw new com.minesource.economy.core.EcoException("bank-not-found", name);
            String id = row[0], currency = row[1];
            BigDecimal amount = Money.scale(currency, BigDecimal.valueOf(d));
            if (amount.signum() > 0) {
                if (withdraw) Ledger.transfer(tx, Acct.bank(id), Acct.SYSTEM, currency, amount, "VAULT_BANK_WITHDRAW", id);
                else Ledger.transfer(tx, Acct.SYSTEM, Acct.bank(id), currency, amount, "VAULT_BANK_DEPOSIT", id);
            }
            return Ledger.bal(tx, Acct.bank(id), currency);
        });
        if (!o.ok()) return resp(0, 0, "FAILURE", o.err());
        String key = name.toLowerCase(java.util.Locale.ROOT);
        BankBalance previous = bankBalances.get(key);
        if (previous != null) bankBalances.put(key, new BankBalance(previous.currency(), o.val()));
        return resp(d, o.val().doubleValue(), "SUCCESS", null);
    }

    private Object bankRole(String name, OfflinePlayer p, boolean ownerOnly) {
        if (name == null || name.isBlank() || p == null) return resp(0, 0, "FAILURE", "Banco o jugador no encontrado");
        String key = name.toLowerCase(java.util.Locale.ROOT);
        if (main()) {
            if (!banks.containsKey(key)) return resp(0, 0, "FAILURE", null);
            java.util.Set<String> members = bankMembers.get(key);
            if (members == null) return resp(0, 0, "FAILURE", PENDING_MSG);
            boolean member = members.contains(p.getUniqueId().toString());
            boolean owner = p.getUniqueId().toString().equals(bankOwners.get(key));
            return resp(0, 0, ownerOnly ? (owner ? "SUCCESS" : "FAILURE")
                    : (member ? "SUCCESS" : "FAILURE"), null);
        }
        Long n = block(pl.db().tx(tx -> {
            String id = Sql.one(tx, "SELECT id FROM bank_accounts WHERE " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"), rs -> rs.getString(1), name);
            if (id == null) return 0L;
            return Sql.count(tx, ownerOnly
                    ? "SELECT COUNT(*) FROM bank_members WHERE account=? AND uuid=? AND role='OWNER'"
                    : "SELECT COUNT(*) FROM bank_members WHERE account=? AND uuid=?", id, p.getUniqueId().toString());
        }));
        return resp(0, 0, n != null && n > 0 ? "SUCCESS" : "FAILURE", n == null ? PENDING_MSG : null);
    }

    @Override
    public Object invoke(Object proxy, Method m, Object[] a) {
        String n = m.getName();
        switch (n) {
            case "toString": return "Source Economy Vault";
            case "hashCode": return System.identityHashCode(proxy);
            case "equals": return a != null && a.length == 1 && proxy == a[0];
            case "isEnabled": return pl.isEnabled();
            case "getName": return "Source Economy";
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
                    return resp(0, 0, "NOT_IMPLEMENTED", "Source Economy no soporta bancos de Vault");
                }
                if (m.getReturnType() == boolean.class) return false;
                if (m.getReturnType() == double.class) return 0.0;
                return null;
        }
    }
}
