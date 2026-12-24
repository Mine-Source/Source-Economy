package com.minesource.economy.core;

import java.sql.SQLException;

/** Presence records for operators and coordinators; heartbeat expiry is not proof of a crashed node. */
public final class ClusterNodeStore {
    private ClusterNodeStore() {}

    public record Node(String serverId, long startedAt, long heartbeatAt, String state, String metadata) {}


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

    /** Locks the node row for the duration of a write transaction, preventing split-brain writes. */
    static boolean lockCurrentInstance(Tx tx, String serverId, String instanceId,
                                       long staleAfterMillis) throws SQLException {
        if (tx == null || serverId == null || serverId.isBlank() || instanceId == null || instanceId.isBlank()
                || staleAfterMillis < 5_000L || staleAfterMillis > 300_000L) {
            throw new IllegalArgumentException("Invalid cluster write identity check");
        }
        NodeSession current = Sql.one(tx, tx.dialect().selectForUpdate(
                        "SELECT instance_id,heartbeat_at,state FROM cluster_nodes WHERE server_id=?"),
                rs -> new NodeSession(rs.getString(1), rs.getLong(2), rs.getString(3)), serverId);
        long now = Sql.now(tx);
        long staleBefore = Math.max(0L, now - staleAfterMillis);
        return current != null && instanceId.equals(current.instanceId())
                && "ONLINE".equals(current.state()) && current.heartbeatAt() >= staleBefore;
    }

    /** Checks whether this process still owns a fresh ONLINE node identity before a cluster job starts. */
    static boolean isCurrentInstance(Tx tx, String serverId, String instanceId,
                                     long now, long staleAfterMillis) throws SQLException {
        if (tx == null || serverId == null || instanceId == null || now < 0
                || staleAfterMillis < 5_000L || staleAfterMillis > 300_000L) {
            throw new IllegalArgumentException("Invalid cluster node ownership check");
        }
        NodeSession current = Sql.one(tx,
                "SELECT instance_id,heartbeat_at,state FROM cluster_nodes WHERE server_id=?",
                rs -> new NodeSession(rs.getString(1), rs.getLong(2), rs.getString(3)), serverId);
        long staleBefore = Math.max(0L, now - staleAfterMillis);
        return current != null && instanceId.equals(current.instanceId())
                && "ONLINE".equals(current.state()) && current.heartbeatAt() >= staleBefore;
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
