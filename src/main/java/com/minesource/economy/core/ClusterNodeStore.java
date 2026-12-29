package com.minesource.economy.core;

import java.sql.SQLException;

/** Presence records for operators and coordinators; heartbeat expiry is not proof of a crashed node. */
public final class ClusterNodeStore {
    private ClusterNodeStore() {}

    public record Node(String serverId, long startedAt, long heartbeatAt, String state, String metadata) {}


    /** Serializes new node claims and rejects mixed plugin versions among live cluster members. */
    private static void assertCompatibleVersion(Tx tx, String serverId, String version,
                                                long now, long staleAfterMillis,
                                                boolean firstClaim) throws SQLException {
        String versionKey = "cluster:plugin-version";
        String storedVersion = null;
        if (firstClaim) {
            Sql.execIgnore(tx, "INSERT INTO meta(" + tx.dialect().quoteIdentifier("key") + ",value) VALUES(?,?)", "key", versionKey, version);
            storedVersion = Sql.one(tx, tx.dialect().selectForUpdate(
                            "SELECT value FROM meta WHERE " + tx.dialect().quoteIdentifier("key") + "=?"),
                    rs -> rs.getString(1), versionKey);
            if (storedVersion == null) throw new SQLException("Cluster version marker could not be locked.");
            now = Sql.now(tx);
        }
        long staleBefore = Math.max(0L, now - staleAfterMillis);
        String[] incompatibleNode = Sql.one(tx,
                "SELECT server_id,metadata,instance_id FROM cluster_nodes WHERE server_id<>? "
                        + "AND state IN ('ONLINE','DRAINING') AND heartbeat_at>=? "
                        + "AND (instance_id='' OR metadata<>?) "
                        + "ORDER BY server_id LIMIT 1",
                rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)},
                serverId, staleBefore, version);
        if (incompatibleNode != null) {
            String node = incompatibleNode[0];
            String activeVersion = incompatibleNode[1];
            if (incompatibleNode[2] == null || incompatibleNode[2].isBlank()) {
                throw new SQLException("Active legacy cluster node '" + node
                        + "' has no process identity; stop it cleanly or mark it OFFLINE before starting this version.");
            }
            throw new SQLException("Cluster version mismatch: active node '" + node
                    + "' runs Source Economy '" + activeVersion + "' while this node runs '"
                    + version + "'. All active nodes must use the same exact plugin version.");
        }
        if (firstClaim && !version.equals(storedVersion)) {
            Sql.exec(tx, "UPDATE meta SET value=? WHERE " + tx.dialect().quoteIdentifier("key") + "=?", version, versionKey);
        }
    }

    public static void heartbeat(Tx tx, String serverId, String instanceId,
                                 long startedAt, long now, long staleAfterMillis,
                                 String state, String pluginVersion) throws SQLException {
        if (serverId == null || !serverId.matches("[A-Za-z0-9_.:-]{1,128}")
                || instanceId == null || !instanceId.matches("[0-9a-fA-F-]{36}")
                || startedAt < 0 || now < startedAt || staleAfterMillis < 5_000L
                || staleAfterMillis > 300_000L
                || !("ONLINE".equals(state) || "DRAINING".equals(state) || "OFFLINE".equals(state))
                || pluginVersion == null || pluginVersion.isBlank() || pluginVersion.length() > 2048) {
            throw new IllegalArgumentException("Invalid cluster node heartbeat");
        }
        // Insert a placeholder only when the node row is absent; the subsequent
        // locked claim below remains the sole path that assigns a process identity.
        boolean inserted = Sql.execIgnore(tx,
                "INSERT INTO cluster_nodes(server_id,started_at,heartbeat_at,state,metadata,instance_id) "
                        + "VALUES(?,?,?,'ONLINE','','')",
                "server_id", serverId, startedAt, now) > 0;
        String select = tx.dialect().selectForUpdate(
                "SELECT instance_id,heartbeat_at,state FROM cluster_nodes WHERE server_id=?");
        NodeSession previous = Sql.one(tx, select,
                rs -> new NodeSession(rs.getString(1), rs.getLong(2), rs.getString(3)), serverId);
        if (previous == null) throw new SQLException("Cluster node row disappeared while claiming its identity.");
        String owner = previous.instanceId() == null ? "" : previous.instanceId();
        long effectiveNow = Sql.now(tx);
        if (effectiveNow < startedAt) throw new SQLException("Database clock moved backwards during cluster heartbeat.");
        assertCompatibleVersion(tx, serverId, pluginVersion, effectiveNow, staleAfterMillis, !owner.equals(instanceId));
        effectiveNow = Sql.now(tx);
        if (effectiveNow < startedAt) throw new SQLException("Database clock moved backwards during cluster heartbeat.");
        long staleBefore = Math.max(0L, effectiveNow - staleAfterMillis);
        boolean previousOwnerActive = "ONLINE".equals(previous.state()) || "DRAINING".equals(previous.state());
        if (!owner.equals(instanceId) && previousOwnerActive && previous.heartbeatAt() >= staleBefore
                && (!owner.isBlank() || !inserted)) {
            throw new SQLException("Duplicate or unclaimed active database.cluster.server-id detected for node '"
                    + serverId + "'; stop the previous process or assign a unique server-id to each Minecraft instance.");
        }
        if (!owner.equals(instanceId)) {
            // A stale previous process (or an unclaimed placeholder) may have left presence rows.
            // Clear them before this instance is marked ONLINE; live players are republished
            // by JoinListener after cache recovery completes.
            Sql.exec(tx, "DELETE FROM cluster_player_presence WHERE server_id=?", serverId);
        }
        if (Sql.exec(tx, "UPDATE cluster_nodes SET started_at=?,heartbeat_at=?,state=?,metadata=?,instance_id=? "
                        + "WHERE server_id=?", startedAt, effectiveNow, state, pluginVersion, instanceId, serverId) != 1) {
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

    /** Serializes one-time shared-schema seed/bootstrap work across all database nodes. */
    public static void lockBootstrap(Tx tx) throws SQLException {
        String version = Sql.one(tx, tx.dialect().selectForUpdate("SELECT value FROM meta WHERE " + tx.dialect().quoteIdentifier("key") + "=?"),
                rs -> rs.getString(1), "schema_version");
        if (version == null) throw new SQLException("Database schema version is missing during shared bootstrap.");
    }

    /** Removes presence owned by nodes that are offline, unclaimed, or past their heartbeat lease. */
    public static int purgeStalePresence(Tx tx, long now, long staleAfterMillis) throws SQLException {
        if (tx == null || now < 0 || staleAfterMillis < 5_000L || staleAfterMillis > 300_000L) {
            throw new IllegalArgumentException("Invalid stale presence cleanup request");
        }
        long cutoff = Math.max(0L, now - staleAfterMillis);
        return Sql.exec(tx, "DELETE FROM cluster_player_presence WHERE NOT EXISTS("
                        + "SELECT 1 FROM cluster_nodes n WHERE n.server_id=cluster_player_presence.server_id "
                        + "AND n.state='ONLINE' AND n.instance_id<>'' AND n.heartbeat_at>=?)",
                cutoff);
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
                        + "WHERE server_id=? AND (instance_id=? OR instance_id='')",
                now, serverId, instanceId) == 1;
    }
}
