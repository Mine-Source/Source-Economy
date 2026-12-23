package com.minesource.economy.core;

import java.sql.SQLException;

/** Presence records for operators and coordinators; heartbeat expiry is not proof of a crashed node. */
public final class ClusterNodeStore {
    private ClusterNodeStore() {}

    public record Node(String serverId, long startedAt, long heartbeatAt, String state, String metadata) {}

    public static void heartbeat(Tx tx, String serverId, long startedAt, long now,
                                 String state, String metadata) throws SQLException {
        if (serverId == null || serverId.isBlank() || serverId.length() > 128
                || startedAt < 0 || now < startedAt
                || !("ONLINE".equals(state) || "DRAINING".equals(state) || "OFFLINE".equals(state))
                || metadata == null || metadata.length() > 2048) {
            throw new IllegalArgumentException("Invalid cluster node heartbeat");
        }
        Node prior = Sql.one(tx,
                "SELECT server_id,started_at,heartbeat_at,state,metadata FROM cluster_nodes WHERE server_id=?",
                rs -> new Node(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getString(5)),
                serverId);
        if (prior == null) {
            Sql.exec(tx, "INSERT INTO cluster_nodes(server_id,started_at,heartbeat_at,state,metadata) VALUES(?,?,?,?,?)",
                    serverId, startedAt, now, state, metadata);
        } else {
            Sql.exec(tx, "UPDATE cluster_nodes SET started_at=?,heartbeat_at=?,state=?,metadata=? WHERE server_id=?",
                    startedAt, now, state, metadata, serverId);
        }
    }

    public static boolean markOffline(Tx tx, String serverId, long now) throws SQLException {
        return Sql.exec(tx, "UPDATE cluster_nodes SET state='OFFLINE',heartbeat_at=? WHERE server_id=?",
                now, serverId) == 1;
    }
}
