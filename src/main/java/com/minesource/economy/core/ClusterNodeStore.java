package com.minesource.economy.core;

import java.sql.SQLException;

/** Presence records for operators and coordinators; heartbeat expiry is not proof of a crashed node. */
public final class ClusterNodeStore {
    private ClusterNodeStore() {}

    public record Node(String serverId, long startedAt, long heartbeatAt, String state, String metadata) {}

    /** Includes nodes for up to three configured heartbeat intervals, with a 45s floor. */
    public static long onlineWindowMillis(SourceEconomyPlugin plugin) {
        long seconds = Math.max(5L, Math.min(30L,
                plugin.getConfig().getLong("database.cluster.heartbeat-seconds", 15L)));
        return Math.max(45_000L, seconds * 3_000L);
    }

    public static void heartbeat(Tx tx, String serverId, String instanceId,
                                 long startedAt, long now, long staleAfterMillis,
                                 String state, String metadata) throws SQLException {
        if (serverId == null || !serverId.matches("[A-Za-z0-9_.:-]{1,128}")
                || instanceId == null || !instanceId.matches("[0-9a-fA-F-]{36}")
                || startedAt < 0 || now < startedAt || staleAfterMillis < 5_000L
                || staleAfterMillis > 300_000L
                || !("ONLINE".equals(state) || "DRAINING".equals(state) || "OFFLINE".equals(state))
                || metadata == null || metadata.length() > 2048) {
            throw new IllegalArgumentException("Invalid cluster node heartbeat");
        }
        // Outbox producers may create an unclaimed placeholder before this process's
        // first heartbeat. Never refresh or take ownership through this insert path.
        Sql.execIgnore(tx,
                "INSERT INTO cluster_nodes(server_id,started_at,heartbeat_at,state,metadata,instance_id) "
                        + "VALUES(?,?,?,'ONLINE','','')",
                "server_id", serverId, startedAt, now);
        String select = tx.dialect().selectForUpdate(
                "SELECT instance_id,heartbeat_at,state FROM cluster_nodes WHERE server_id=?");
        NodeSession previous = Sql.one(tx, select,
                rs -> new NodeSession(rs.getString(1), rs.getLong(2), rs.getString(3)), serverId);
        if (previous == null) throw new SQLException("Cluster node row disappeared while claiming its identity.");
        String owner = previous.instanceId() == null ? "" : previous.instanceId();
        long staleBefore = Math.max(0L, now - staleAfterMillis);
        boolean previousOwnerActive = "ONLINE".equals(previous.state()) || "DRAINING".equals(previous.state());
        if (!owner.isBlank() && !owner.equals(instanceId)
                && previousOwnerActive && previous.heartbeatAt() >= staleBefore) {
            throw new SQLException("Duplicate active database.cluster.server-id detected for node '"
                    + serverId + "'; assign a unique server-id to each Minecraft instance.");
        }
        if (Sql.exec(tx, "UPDATE cluster_nodes SET started_at=?,heartbeat_at=?,state=?,metadata=?,instance_id=? "
                        + "WHERE server_id=?", startedAt, now, state, metadata, instanceId, serverId) != 1) {
            throw new SQLException("Could not claim cluster node identity for " + serverId);
        }
    }

    private record NodeSession(String instanceId, long heartbeatAt, String state) {}

    /** Ensures the producer is included before its first heartbeat without stealing another process's identity. */
    public static void touchOnline(Tx tx, String serverId, long now) throws SQLException {
        if (serverId == null || !serverId.matches("[A-Za-z0-9_.:-]{1,128}") || now < 0) {
            throw new IllegalArgumentException("Invalid cluster server identity");
        }
        Sql.execIgnore(tx, "INSERT INTO cluster_nodes(server_id,started_at,heartbeat_at,state,metadata,instance_id) "
                        + "VALUES(?,?,?,'ONLINE','','')", "server_id", serverId, now, now);
    }

    public static boolean markOffline(Tx tx, String serverId, String instanceId, long now) throws SQLException {
        if (instanceId == null || !instanceId.matches("[0-9a-fA-F-]{36}")) {
            throw new IllegalArgumentException("Invalid cluster process identity");
        }
        return Sql.exec(tx, "UPDATE cluster_nodes SET state='OFFLINE',heartbeat_at=? "
                        + "WHERE server_id=? AND instance_id=?",
                now, serverId, instanceId) == 1;
    }
}
