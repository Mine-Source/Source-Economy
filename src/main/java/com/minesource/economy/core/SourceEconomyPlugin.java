package com.minesource.economy.core;

import com.minesource.economy.admin.AdminHub;
import com.minesource.economy.ah.AuctionModule;
import com.minesource.economy.analytics.AnalyticsModule;
import com.minesource.economy.api.SourceEconomyAPI;
import com.minesource.economy.api.SourceEconomyApiImpl;
import com.minesource.economy.bank.BankModule;
import com.minesource.economy.bazaar.BazaarModule;
import com.minesource.economy.company.CompanyModule;
import com.minesource.economy.eco.EconomyModule;
import com.minesource.economy.gui.GuiListener;
import com.minesource.economy.gui.Prompt;
import com.minesource.economy.market.MarketModule;
import com.minesource.economy.market.ShopModule;
import com.minesource.economy.pshop.PShopModule;
import com.minesource.economy.stock.StockModule;
import com.minesource.economy.trade.TradeModule;
import com.minesource.economy.trader.TraderModule;
import com.minesource.economy.treasury.TreasuryModule;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class SourceEconomyPlugin extends JavaPlugin {
    private static SourceEconomyPlugin instance;
    private Db db;
    private volatile ClusterCoordinator cluster;
    private Currencies currencies;
    private JoinListener joinListener;
    private AdminHub hub;
    private final Map<String, Module> modules = new LinkedHashMap<>();
    private final List<BukkitTask> tasks = new ArrayList<>();
    private final Map<String, List<BukkitTask>> moduleTasks = new LinkedHashMap<>();
    private String startingModule;
    private volatile long configuredClusterHeartbeatMillis = 15_000L;
    private volatile boolean configuredClusterEnabled;
    private volatile String configuredClusterServerId = "node";
    private volatile String configuredLargeTransferAlert = "1000000";

    public static SourceEconomyPlugin get() { return instance; }

    void signalClusterEvent(String eventId) {
        ClusterCoordinator active = cluster;
        if (active != null) active.publishWakeup(eventId);
    }

    public Db db() { return db; }
    public Currencies currencies() { return currencies; }

    long clusterOnlineWindowMillis() {
        ClusterCoordinator active = cluster;
        return active == null ? configuredClusterHeartbeatMillis * 3L : active.onlineWindowMillis();
    }

    private void loadClusterStartupConfig() {
        long seconds = Math.max(5L, Math.min(30L,
                getConfig().getLong("database.cluster.heartbeat-seconds", 15L)));
        configuredClusterHeartbeatMillis = seconds * 1_000L;
        configuredClusterEnabled = getConfig().getBoolean("database.cluster.enabled", false);
        String serverId = getConfig().getString("database.cluster.server-id", "node");
        configuredClusterServerId = serverId == null ? "node" : serverId.trim();
    }

    boolean clusterEnabled() { return configuredClusterEnabled; }
    String clusterInstanceId() { ClusterCoordinator active = cluster; return active == null ? null : active.instanceId(); }
    boolean clusterOperationsReady() {
        if (!clusterEnabled()) return true;
        ClusterCoordinator active = cluster;
        return active != null && active.readyForOperations();
    }
    boolean clusterStartupWritesAllowed() {
        ClusterCoordinator active = cluster;
        return clusterEnabled() && active != null && active.startupWritesAllowed();
    }
    public void whenClusterReady(Runnable action) {
        if (action == null || !isEnabled()) return;
        if (!clusterEnabled()) {
            Tasks.syncOrThrow(action);
            return;
        }
        ClusterCoordinator active = cluster;
        if (active == null) {
            Tasks.later(1L, () -> whenClusterReady(action));
            return;
        }
        active.whenReady(action);
    }
    public String clusterServerId() { return configuredClusterServerId; }
    String largeTransferAlertThreshold() { return configuredLargeTransferAlert; }

    private void refreshRuntimeSettings() {
        String threshold = getConfig().getString("analytics.alerts.large-transfer", "1000000");
        configuredLargeTransferAlert = threshold == null ? "1000000" : threshold;
    }
    public AdminHub hub() { return hub; }
    public Map<String, Module> modules() { return modules; }

    public Module module(String id) { return modules.get(id); }

    public void track(BukkitTask t) {
        if (t == null) return;
        tasks.add(t);
        if (startingModule != null) moduleTasks.computeIfAbsent(startingModule, ignored -> new ArrayList<>()).add(t);
    }

    @Override
    public void onEnable() {
        instance = this;
        Tasks.init(this);
        Compat.init();
        Cfg.mergeDefaults(this, "config.yml");
        Cfg.mergeDefaults(this, "messages.yml");
        reloadConfig();
        loadClusterStartupConfig();
        refreshRuntimeSettings();
        Msg.load(this);
        com.minesource.economy.gui.MenuCfg.load(this);

        db = new Db(this);
        currencies = new Currencies(this);
        try {
            db.open();
        } catch (Exception e) {
            getLogger().log(java.util.logging.Level.SEVERE, "No se pudo abrir la base de datos; Source Economy se desactiva.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        for (String cmd : getDescription().getCommands().keySet()) Cmds.disabled(this, cmd);

        joinListener = new JoinListener(this);
        getServer().getPluginManager().registerEvents(new GuiListener(), this);
        getServer().getPluginManager().registerEvents(new Prompt(), this);
        getServer().getPluginManager().registerEvents(joinListener, this);
        getServer().getPluginManager().registerEvents(new Mailbox(), this);

        // Claim the shared node identity before any journal recovery or module seed/write.
        // The outbox dispatcher itself starts later, after all module listeners are registered.
        try {
            cluster = ClusterCoordinator.claimIfEnabled(this);
            currencies.load();
        } catch (Exception failure) {
            getLogger().log(java.util.logging.Level.SEVERE,
                    "No se pudo reclamar la identidad del clúster o cargar el registro de divisas; Source Economy se desactiva.",
                    failure);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        Mailbox.recoverJournal(this);
        hub = new AdminHub(this);

        List<Module> all = new ArrayList<>();
        all.add(new EconomyModule());
        all.add(new ShopModule());
        all.add(new MarketModule());
        all.add(new AuctionModule());
        all.add(new BazaarModule());
        all.add(new TraderModule());
        all.add(new TradeModule());
        all.add(new PShopModule());
        all.add(new BankModule());
        all.add(new CompanyModule());
        all.add(new StockModule());
        all.add(new TreasuryModule());
        all.add(new AnalyticsModule());
        all.add(new com.minesource.economy.sinks.SinksModule());
        all.add(new com.minesource.economy.vault.VaultModule());
        all.add(new com.minesource.economy.showcase.ShowcaseModule());
        for (Module m : all) {
            m.bind(this);
            if (!getConfig().getBoolean("modules." + m.id(), true) && !m.id().equals("economy")) continue;
            startingModule = m.id();
            try {
                m.enable();
                modules.put(m.id(), m);
            } catch (Exception | LinkageError failure) {
                getLogger().log(java.util.logging.Level.SEVERE,
                        "Module " + m.id() + " failed to start; isolating it from the remaining economy modules.", failure);
                boolean cleanupFailed = false;
                try {
                    m.disable();
                } catch (Exception | LinkageError cleanup) {
                    cleanupFailed = true;
                    getLogger().log(java.util.logging.Level.SEVERE,
                            "Module " + m.id() + " cleanup after startup failure also failed; the plugin cannot safely continue.", cleanup);
                }
                if (m instanceof org.bukkit.event.Listener listener) {
                    org.bukkit.event.HandlerList.unregisterAll(listener);
                }
                for (BukkitTask task : moduleTasks.getOrDefault(m.id(), List.of())) {
                    task.cancel();
                    tasks.remove(task);
                }
                moduleTasks.remove(m.id());
                for (String command : ModuleStartupPolicy.commandsFor(m.id())) {
                    Cmds.disabled(this, command);
                }
                if (ModuleStartupPolicy.mustStopPlugin(m.id(), cleanupFailed)) {
                    getLogger().severe("The core economy module failed or module cleanup was incomplete; disabling Source Economy to protect balances and transactions.");
                    getServer().getPluginManager().disablePlugin(this);
                    startingModule = null;
                    return;
                }
                getLogger().warning("Optional module '" + m.id() + "' is disabled for this session; other modules remain available.");
            } finally {
                startingModule = null;
            }
        }
        // Start cache recovery and outbox dispatch only after every module has
        // registered its listeners; identity fencing was already claimed before startup writes.
        try {
            if (cluster != null) cluster.startAfterModules();
        } catch (Exception failure) {
            getLogger().log(java.util.logging.Level.SEVERE,
                    "No se pudo iniciar la coordinación de clúster; Source Economy se desactiva.", failure);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        hub.registerCommand();
        Cmds.logConflicts(this);

        SourceEconomyApiImpl economyApi = new SourceEconomyApiImpl(this);
        getServer().getServicesManager().register(SourceEconomyAPI.class, economyApi, this, ServicePriority.Normal);
        com.minesource.economy.api.VaultBridge.tryRegister(this);
        com.minesource.economy.api.Placeholders.tryRegister(this);
        joinListener.prepareAll();
        IntegrityAuditor.start(this);
        track(Tasks.timer(1200L, 1200L, db::logQueueHealth));

        if (getConfig().getBoolean("database.backup.enabled", true) && db.supportsFileBackup()) {
            long hours = Math.max(1, getConfig().getLong("database.backup.interval-hours", 6));
            long ticks = hours * 60L * 60L * 20L;
            track(Tasks.timer(ticks, ticks, () -> db.backup("economy")));
            db.backup("economy-startup");
        } else if (getConfig().getBoolean("database.backup.enabled", true)) {
            getLogger().info("Local file backups are unavailable for the selected remote SQL provider; use native database backups.");
        }
        getLogger().info("Source Economy enabled (" + modules.size() + " modules, MC " + Compat.version() + ")");
    }

    @Override
    public void onDisable() {
        for (BukkitTask t : tasks) t.cancel();
        tasks.clear();
        moduleTasks.clear();
        for (Module m : new ArrayList<>(modules.values())) {
            try { m.disable(); } catch (Exception | LinkageError t) { getLogger().warning("Module " + m.id() + " disable: " + t); }
        }
        getServer().getServicesManager().unregisterAll(this);
        com.minesource.economy.market.MarketHub.reset();
        if (cluster != null) {
            cluster.stop();
            cluster = null;
        }
        if (db != null) {
            if (getConfig().getBoolean("database.backup.on-shutdown", false) && db.supportsFileBackup()) {
                try { db.backup("economy-shutdown").get(30, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception e) { getLogger().warning("Backup de apagado falló: " + e); }
            }
            db.shutdown();
        }
        Mailbox.resetActiveOperations();
        if (instance == this) instance = null;
    }

    public void reloadAll() {
        Cfg.mergeDefaults(this, "config.yml");
        Cfg.mergeDefaults(this, "messages.yml");
        reloadConfig();
        refreshRuntimeSettings();

        Msg.load(this);
        com.minesource.economy.gui.MenuCfg.load(this);
    }
}
