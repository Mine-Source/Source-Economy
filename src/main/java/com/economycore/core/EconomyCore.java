package com.economycore.core;

import com.economycore.admin.AdminHub;
import com.economycore.ah.AuctionModule;
import com.economycore.analytics.AnalyticsModule;
import com.economycore.api.EconomyAPI;
import com.economycore.api.EconomyApiImpl;
import com.economycore.bank.BankModule;
import com.economycore.bazaar.BazaarModule;
import com.economycore.company.CompanyModule;
import com.economycore.eco.EconomyModule;
import com.economycore.gui.GuiListener;
import com.economycore.gui.Prompt;
import com.economycore.market.MarketModule;
import com.economycore.market.ShopModule;
import com.economycore.pshop.PShopModule;
import com.economycore.stock.StockModule;
import com.economycore.trade.TradeModule;
import com.economycore.trader.TraderModule;
import com.economycore.treasury.TreasuryModule;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class EconomyCore extends JavaPlugin {
    private static EconomyCore instance;
    private Db db;
    private Currencies currencies;
    private JoinListener joinListener;
    private AdminHub hub;
    private final Map<String, Module> modules = new LinkedHashMap<>();
    private final List<BukkitTask> tasks = new ArrayList<>();
    private final Map<String, List<BukkitTask>> moduleTasks = new LinkedHashMap<>();
    private String startingModule;

    public static EconomyCore get() { return instance; }

    public Db db() { return db; }
    public Currencies currencies() { return currencies; }
    public AdminHub hub() { return hub; }
    public Map<String, Module> modules() { return modules; }

    public Module module(String id) { return modules.get(id); }

    public void track(BukkitTask t) {
        if (t == null) return;
        tasks.add(t);
        if (startingModule != null) moduleTasks.computeIfAbsent(startingModule, ignored -> new ArrayList<>()).add(t);
    }

    /**
     * The plugin used to be called EconomyCore. If the old data folder exists and the new one has no database yet,
     * copy it over (copy, never move: the old folder stays as a backup).
     */
    @Override
    public void onLoad() {
        try {
            java.io.File old = new java.io.File(getDataFolder().getParentFile(), "EconomyCore");
            java.io.File db = new java.io.File(getDataFolder(), "data/economy.db");
            if (!old.isDirectory() || db.exists() || old.getAbsoluteFile().equals(getDataFolder().getAbsoluteFile())) return;
            if (!new java.io.File(old, "data/economy.db").exists()) return;
            java.nio.file.Path from = old.toPath(), to = getDataFolder().toPath();
            try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(from)) {
                for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) walk::iterator) {
                    java.nio.file.Path dest = to.resolve(from.relativize(p).toString());
                    if (java.nio.file.Files.isDirectory(p)) java.nio.file.Files.createDirectories(dest);
                    else if (!java.nio.file.Files.exists(dest)) java.nio.file.Files.copy(p, dest);
                }
            }
            getLogger().info("Datos migrados desde plugins/EconomyCore (la carpeta antigua se conserva como copia de seguridad).");
        } catch (Exception e) {
            getLogger().severe("No se pudo migrar la carpeta antigua EconomyCore: " + e);
        }
    }

    @Override
    public void onEnable() {
        instance = this;
        Tasks.init(this);
        Compat.init();
        Cfg.mergeDefaults(this, "config.yml");
        Cfg.mergeDefaults(this, "messages.yml");
        reloadConfig();
        Msg.load(this);
        com.economycore.gui.MenuCfg.load(this);

        db = new Db(this);
        currencies = new Currencies(this);
        try {
            db.open();
            currencies.load(db.raw());
        } catch (Exception e) {
            getLogger().log(java.util.logging.Level.SEVERE, "No se pudo abrir la base de datos; Source-Economy se desactiva.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        for (String cmd : getDescription().getCommands().keySet()) Cmds.disabled(this, cmd);

        joinListener = new JoinListener(this);
        getServer().getPluginManager().registerEvents(new GuiListener(), this);
        getServer().getPluginManager().registerEvents(new Prompt(), this);
        getServer().getPluginManager().registerEvents(joinListener, this);
        getServer().getPluginManager().registerEvents(new Mailbox(), this);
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
        all.add(new com.economycore.sinks.SinksModule());
        all.add(new com.economycore.vault.VaultModule());
        all.add(new com.economycore.showcase.ShowcaseModule());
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
                    getLogger().severe("The core economy module failed or module cleanup was incomplete; disabling Source-Economy to protect balances and transactions.");
                    getServer().getPluginManager().disablePlugin(this);
                    startingModule = null;
                    return;
                }
                getLogger().warning("Optional module '" + m.id() + "' is disabled for this session; other modules remain available.");
            } finally {
                startingModule = null;
            }
        }
        hub.registerCommand();
        Cmds.logConflicts(this);

        EconomyApiImpl economyApi = new EconomyApiImpl(this);
        getServer().getServicesManager().register(EconomyAPI.class, economyApi, this, ServicePriority.Normal);
        getServer().getServicesManager().register(com.minesource.economy.api.SourceEconomyAPI.class, economyApi, this, ServicePriority.Normal);
        com.economycore.api.VaultBridge.tryRegister(this);
        com.economycore.api.Placeholders.tryRegister(this);
        joinListener.prepareAll();
        IntegrityAuditor.start(this);

        if (getConfig().getBoolean("database.backup.enabled", true)) {
            long hours = Math.max(1, getConfig().getLong("database.backup.interval-hours", 6));
            long ticks = hours * 60L * 60L * 20L;
            track(Tasks.timer(ticks, ticks, () -> db.backup("economy")));
            db.backup("economy-startup");
        }
        getLogger().info("Source-Economy enabled (" + modules.size() + " modules, MC " + Compat.version() + ")");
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
        if (db != null) {
            if (getConfig().getBoolean("database.backup.on-shutdown", false)) {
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
        Msg.load(this);
        com.economycore.gui.MenuCfg.load(this);
    }
}
