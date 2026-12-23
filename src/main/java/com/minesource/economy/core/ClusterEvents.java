package com.minesource.economy.core;

import java.sql.SQLException;
import java.util.UUID;

/** Transactional publication of small cluster cache/config invalidation events. */
public final class ClusterEvents {
    private ClusterEvents() {}

    public static void publish(Tx tx, SourceEconomyPlugin plugin, String eventType, String payload)
            throws SQLException {
        if (tx == null || plugin == null || eventType == null
                || !eventType.matches("[A-Z0-9_]{1,64}")
                || payload == null || payload.length() > 4096) {
            throw new IllegalArgumentException("Invalid cluster event");
        }
        if (!plugin.getConfig().getBoolean("database.cluster.enabled", false)) return;

        long now = Sql.now(tx);
        String serverId = plugin.getConfig().getString("database.cluster.server-id", "").trim();
        ClusterNodeStore.touchOnline(tx, serverId, now);
        String eventId = "cluster-event:" + eventType.toLowerCase(java.util.Locale.ROOT)
                + ":" + UUID.randomUUID();
        OutboxStore.enqueue(tx, eventId, eventType, payload, now, now);
        OutboxStore.fanOutToOnlineNodes(tx, eventId, now, 45_000L);
        tx.afterCommit(() -> {
            if (plugin.isEnabled()) plugin.signalClusterEvent(eventId);
        });
    }
}
