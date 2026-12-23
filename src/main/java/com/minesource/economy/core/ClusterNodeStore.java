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
        Sql.execUpsert(tx,
                "INSERT INTO cluster_nodes(server_id,started_at,heartbeat_at,state,metadata) VALUES(?,?,?,?,?)",
                "server_id", new String[]{"started_at","heartbeat_at","state","metadata"},
                serverId, startedAt, now, state, metadata);
    }

    /** Ensures the producer itself is included in an outbox fan-out, even before its first scheduled heartbeat. */
    public static void touchOnline(Tx tx, String serverId, long now) throws SQLException {
        if (serverId == null || !serverId.matches("[A-Za-z0-9_.:-]{1,128}") || now < 0) {
            throw new IllegalArgumentException("Invalid cluster server identity");
        }
        Sql.execUpsert(tx, "INSERT INTO cluster_nodes(server_id,started_at,heartbeat_at,state,metadata) "
                        + "VALUES(?,?,?,'ONLINE','')", "server_id",
                new String[]{"heartbeat_at","state"}, serverId, now, now);
    }

    public static boolean markOffline(Tx tx, String serverId, long now) throws SQLException {
        return Sql.exec(tx, "UPDATE cluster_nodes SET state='OFFLINE',heartbeat_at=? WHERE server_id=?",
                now, serverId) == 1;
    }
}
