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

    /** Ensures the producer itself is included in an outbox fan-out, even before its first scheduled heartbeat. */
    public static void touchOnline(Tx tx, String serverId, long now) throws SQLException {
        if (serverId == null || !serverId.matches("[A-Za-z0-9_.:-]{1,128}") || now < 0) {
            throw new IllegalArgumentException("Invalid cluster server identity");
        }
        Sql.exec(tx, "INSERT INTO cluster_nodes(server_id,started_at,heartbeat_at,state,metadata) "
                        + "VALUES(?,?,?,'ONLINE','') ON CONFLICT(server_id) DO UPDATE SET "
                        + "heartbeat_at=excluded.heartbeat_at,state='ONLINE'",
                serverId, now, now);
    }

    public static boolean markOffline(Tx tx, String serverId, long now) throws SQLException {
        return Sql.exec(tx, "UPDATE cluster_nodes SET state='OFFLINE',heartbeat_at=? WHERE server_id=?",
                now, serverId) == 1;
    }
}
