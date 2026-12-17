package dev.minesource.qa;

import java.util.Map;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.UUID;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import java.util.Arrays;
import java.util.Deque;
import java.util.Locale;
import org.bukkit.scheduler.BukkitTask;
import java.util.Properties;
import java.io.InputStream;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Temporary test-only bridge. It is installed only in the ephemeral QA server.
 * It exposes no network listener and accepts commands only from the server console.
 */
public final class PermissionBridgePlugin extends JavaPlugin implements Listener {
    private final Map<UUID, PermissionAttachment> attachments = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Boolean>> permissionProfiles = new ConcurrentHashMap<>();
    private final Deque<Long> tickIntervalsNanos = new ArrayDeque<>();
    private final Deque<Double> processCpuLoadSamples = new ArrayDeque<>();
    private volatile long lastTickNanos;
    private BukkitTask tickMonitor;
    private BukkitTask cpuMonitor;
    private SqliteLockManager sqliteLockManager;

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        tickMonitor = Bukkit.getScheduler().runTaskTimer(this, this::recordTickInterval, 1L, 1L);
        cpuMonitor = Bukkit.getScheduler().runTaskTimer(this, this::recordProcessCpuLoad, 20L, 20L);
        try {
            sqliteLockManager = new SqliteLockManager(Bukkit.getWorldContainer().toPath());
        } catch (Exception exception) {
            throw new IllegalStateException("Could not initialize sandboxed SQLite fault injector.", exception);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        PermissionAttachment attachment = attachments.remove(id);
        if (attachment != null) {
            try {
                event.getPlayer().removeAttachment(attachment);
            } catch (IllegalArgumentException ignored) {
                // Bukkit may already have cleared the attachment during disconnect.
            }
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Map<String, Boolean> permissions = permissionProfiles.get(id);
        if (permissions == null || permissions.isEmpty()) return;
        PermissionAttachment attachment = event.getPlayer().addAttachment(this);
        for (Map.Entry<String, Boolean> entry : permissions.entrySet()) {
            attachment.setPermission(entry.getKey(), entry.getValue());
        }
        attachments.put(id, attachment);
    }

    private PermissionAttachment attachmentFor(Player player) {
        return attachments.computeIfAbsent(player.getUniqueId(), ignored -> {
            PermissionAttachment attachment = player.addAttachment(this);
            Map<String, Boolean> permissions = permissionProfiles.get(player.getUniqueId());
            if (permissions != null) {
                for (Map.Entry<String, Boolean> entry : permissions.entrySet()) {
                    attachment.setPermission(entry.getKey(), entry.getValue());
                }
            }
            return attachment;
        });
    }

    private synchronized void recordTickInterval() {
        long now = System.nanoTime();
        if (lastTickNanos != 0L) {
            tickIntervalsNanos.addLast(now - lastTickNanos);
            while (tickIntervalsNanos.size() > 2400) tickIntervalsNanos.removeFirst();
        }
        lastTickNanos = now;
    }

    private static double percentileMillis(long[] values, double percentile) {
        if (values.length == 0) return Double.NaN;
        Arrays.sort(values);
        int index = Math.min(values.length - 1,
            Math.max(0, (int) Math.ceil(percentile * values.length) - 1));
        return values[index] / 1_000_000.0;
    }

    private double paperMsptP95() {
        try {
            Object value = Bukkit.class.getMethod("getTickTimes").invoke(null);
            if (!(value instanceof long[] samples)) return Double.NaN;
            return percentileMillis(Arrays.stream(samples).filter(sample -> sample > 0).toArray(), 0.95);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return Double.NaN;
        }
    }

    private synchronized double tickIntervalP95Ms() {
        long[] samples = tickIntervalsNanos.stream().mapToLong(Long::longValue).toArray();
        return percentileMillis(samples, 0.95);
    }

    private synchronized void recordProcessCpuLoad() {
        var bean = ManagementFactory.getOperatingSystemMXBean();
        if (!(bean instanceof com.sun.management.OperatingSystemMXBean processBean)) return;
        double value = processBean.getProcessCpuLoad();
        if (!Double.isFinite(value) || value < 0.0) return;
        processCpuLoadSamples.addLast(value);
        while (processCpuLoadSamples.size() > 120) processCpuLoadSamples.removeFirst();
    }

    private synchronized double processCpuLoadP95() {
        double[] samples = processCpuLoadSamples.stream().mapToDouble(Double::doubleValue).toArray();
        if (samples.length == 0) return Double.NaN;
        Arrays.sort(samples);
        int index = Math.min(samples.length - 1,
            Math.max(0, (int) Math.ceil(0.95 * samples.length) - 1));
        return samples[index];
    }

    @Override
    public void onDisable() {
        if (tickMonitor != null) {
            tickMonitor.cancel();
            tickMonitor = null;
        }
        if (cpuMonitor != null) {
            cpuMonitor.cancel();
            cpuMonitor = null;
        }
        for (Map.Entry<UUID, PermissionAttachment> entry : attachments.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null) {
                try {
                    player.removeAttachment(entry.getValue());
                } catch (IllegalArgumentException ignored) {
                    // The server may already have detached it during shutdown.
                }
            }
        }
        attachments.clear();
        permissionProfiles.clear();
        if (sqliteLockManager != null) {
            try {
                sqliteLockManager.close();
            } catch (Exception exception) {
                getLogger().log(java.util.logging.Level.SEVERE,
                    "Failed to release one or more SQLite QA locks during plugin shutdown.", exception);
            } finally {
                sqliteLockManager = null;
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.equals(Bukkit.getConsoleSender())) {
            sender.sendMessage("MSQA|ERROR|CONSOLE_ONLY");
            return true;
        }
        if (args.length < 1) {
            sender.sendMessage("MSQA|ERROR|USAGE");
            return true;
        }

        String operation = args[0].toLowerCase(java.util.Locale.ROOT);
        boolean serverOperation = operation.equals("createworld") || operation.equals("metrics") || operation.equals("info") || operation.equals("db-lock") || operation.equals("db-unlock");
        if (!serverOperation && args.length < 2) {
            sender.sendMessage("MSQA|ERROR|USAGE");
            return true;
        }
        Player player = serverOperation ? null : Bukkit.getPlayerExact(args[1]);
        if (player == null && !serverOperation) {
            sender.sendMessage("MSQA|ERROR|PLAYER_OFFLINE|" + args[1]);
            return true;
        }

        switch (operation) {
            case "info" -> {
                Properties properties = new Properties();
                try (InputStream input = getResource("bridge.properties")) {
                    if (input == null) {
                        sender.sendMessage("MSQA|ERROR|BRIDGE_METADATA_MISSING");
                        return true;
                    }
                    properties.load(input);
                } catch (Exception exception) {
                    sender.sendMessage("MSQA|ERROR|BRIDGE_METADATA_INVALID");
                    return true;
                }
                sender.sendMessage("MSQA|INFO|" + getDescription().getName() + "|" +
                    getDescription().getVersion() + "|" + properties.getProperty("paperApiVersion", "unknown"));
                return true;
            }
            case "metrics" -> {
                if (args.length != 2 || !args[1].matches("[A-Za-z0-9_-]{1,64}")) {
                    sender.sendMessage("MSQA|ERROR|INVALID_PLUGIN_NAME");
                    return true;
                }
                var target = Bukkit.getPluginManager().getPlugin(args[1]);
                if (target == null) {
                    sender.sendMessage("MSQA|ERROR|PLUGIN_NOT_FOUND|" + args[1]);
                    return true;
                }
                MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
                long gcCount = ManagementFactory.getGarbageCollectorMXBeans().stream()
                    .mapToLong(bean -> Math.max(0L, bean.getCollectionCount())).sum();
                long gcTime = ManagementFactory.getGarbageCollectorMXBeans().stream()
                    .mapToLong(bean -> Math.max(0L, bean.getCollectionTime())).sum();
                int pluginTasks = (int) Bukkit.getScheduler().getPendingTasks().stream()
                    .filter(task -> task.getOwner().equals(target)).count();
                int entityCount = Bukkit.getWorlds().stream()
                    .mapToInt(world -> world.getEntities().size()).sum();
                int loadedChunks = Bukkit.getWorlds().stream()
                    .mapToInt(world -> world.getLoadedChunks().length).sum();
                int players = Bukkit.getOnlinePlayers().size();
                int threads = ManagementFactory.getThreadMXBean().getThreadCount();
                double paperMspt = paperMsptP95();
                double tickInterval = tickIntervalP95Ms();
                StringBuilder metrics = new StringBuilder("MSQA|METRICS|").append(target.getName())
                    .append("|heapUsedBytes|").append(Math.max(0, heap.getUsed()))
                    .append("|heapCommittedBytes|").append(Math.max(0, heap.getCommitted()))
                    .append("|heapMaxBytes|").append(Math.max(0, heap.getMax()))
                    .append("|nonHeapUsedBytes|").append(Math.max(0, nonHeap.getUsed()))
                    .append("|gcCollectionCount|").append(gcCount)
                    .append("|gcCollectionTimeMs|").append(gcTime)
                    .append("|threadCount|").append(threads)
                    .append("|pluginPendingTasks|").append(pluginTasks)
                    .append("|totalPendingTasks|").append(Bukkit.getScheduler().getPendingTasks().size())
                    .append("|entityCount|").append(entityCount)
                    .append("|loadedChunks|").append(loadedChunks)
                    .append("|onlinePlayers|").append(players);
                if (Double.isFinite(paperMspt))
                    metrics.append("|msptP95|").append(String.format(Locale.ROOT, "%.3f", paperMspt));
                if (Double.isFinite(tickInterval))
                    metrics.append("|tickIntervalP95Ms|").append(String.format(Locale.ROOT, "%.3f", tickInterval));
                double processCpuP95 = processCpuLoadP95();
                if (Double.isFinite(processCpuP95))
                    metrics.append("|processCpuLoadP95|").append(String.format(Locale.ROOT, "%.5f", processCpuP95));
                sender.sendMessage(metrics.toString());
                return true;
            }
            case "createworld" -> {
                if (args.length != 2 || !args[1].matches("[A-Za-z0-9_-]{1,32}")) {
                    sender.sendMessage("MSQA|ERROR|INVALID_WORLD_NAME");
                    return true;
                }
                World existing = Bukkit.getWorld(args[1]);
                World world = existing != null ? existing : Bukkit.createWorld(
                    new WorldCreator(args[1]).environment(World.Environment.NORMAL)
                        .type(WorldType.FLAT).generateStructures(false).seed(0x4d534151L));
                if (world == null) {
                    sender.sendMessage("MSQA|ERROR|WORLD_CREATE_FAILED|" + args[1]);
                    return true;
                }
                sender.sendMessage("MSQA|WORLD_CREATED|" + world.getName());
                return true;
            }
            case "teleportworld" -> {
                if (args.length != 3 || !args[2].matches("[A-Za-z0-9_-]{1,32}")) {
                    sender.sendMessage("MSQA|ERROR|INVALID_WORLD_ARGUMENTS");
                    return true;
                }
                World world = Bukkit.getWorld(args[2]);
                if (world == null) {
                    sender.sendMessage("MSQA|ERROR|WORLD_NOT_FOUND|" + args[2]);
                    return true;
                }
                boolean success = player.teleport(world.getSpawnLocation());
                sender.sendMessage("MSQA|TELEPORTED|" + player.getName() + "|" +
                    world.getName() + "|" + success);
                return true;
            }
            case "db-lock" -> {
                if (args.length != 3 || sqliteLockManager == null) {
                    sender.sendMessage("MSQA|ERROR|DB_LOCK_USAGE");
                    return true;
                }
                try {
                    String database = sqliteLockManager.acquire(args[1], args[2]);
                    sender.sendMessage("MSQA|DB_LOCK|" + args[1] + "|ACQUIRED");
                } catch (Exception exception) {
                    sender.sendMessage("MSQA|ERROR|DB_LOCK_FAILED|" +
                        exception.getClass().getSimpleName());
                }
                return true;
            }
            case "db-unlock" -> {
                if (args.length != 2 || sqliteLockManager == null ||
                        !args[1].matches("[A-Za-z0-9_-]{1,48}")) {
                    sender.sendMessage("MSQA|ERROR|DB_UNLOCK_USAGE");
                    return true;
                }
                try {
                    boolean released = sqliteLockManager.release(args[1]);
                    sender.sendMessage("MSQA|DB_UNLOCK|" + args[1] + "|" + released);
                } catch (Exception exception) {
                    sender.sendMessage("MSQA|ERROR|DB_UNLOCK_FAILED|" +
                        exception.getClass().getSimpleName());
                }
                return true;
            }
            case "perm" -> {
                if (args.length != 4 || !args[2].matches("[A-Za-z0-9._:-]{1,128}") ||
                    !(args[3].equalsIgnoreCase("true") || args[3].equalsIgnoreCase("false"))) {
                    sender.sendMessage("MSQA|ERROR|INVALID_PERMISSION_ARGUMENTS");
                    return true;
                }
                boolean granted = Boolean.parseBoolean(args[3]);
                permissionProfiles.computeIfAbsent(player.getUniqueId(), ignored -> new ConcurrentHashMap<>())
                    .put(args[2], granted);
                PermissionAttachment attachment = attachmentFor(player);
                attachment.setPermission(args[2], granted);
                sender.sendMessage("MSQA|PERM|" + player.getName() + "|" + args[2] + "|" +
                    player.hasPermission(args[2]));
                return true;
            }
            case "check" -> {
                if (args.length != 3 || !args[2].matches("[A-Za-z0-9._:-]{1,128}")) {
                    sender.sendMessage("MSQA|ERROR|INVALID_PERMISSION_NODE");
                    return true;
                }
                sender.sendMessage("MSQA|CHECK|" + player.getName() + "|" + args[2] + "|" +
                    player.hasPermission(args[2]));
                return true;
            }
            case "world" -> {
                World world = player.getWorld();
                sender.sendMessage("MSQA|WORLD|" + player.getName() + "|" + world.getName());
                return true;
            }
            default -> {
                sender.sendMessage("MSQA|ERROR|UNKNOWN_OPERATION");
                return true;
            }
        }
    }
}