package com.minesource.economy.events;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired after a durable economic operation receipt transitions to COMMITTED.
 * The event exposes only operation metadata; persisted result payloads remain private.
 */
public final class EconomicOperationEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final String operationId, kind;
    private final long completedAt;

    public EconomicOperationEvent(String operationId, String kind, long completedAt) {
        this.operationId = operationId;
        this.kind = kind;
        this.completedAt = completedAt;
    }

    public String operationId() { return operationId; }
    public String kind() { return kind; }
    public long completedAt() { return completedAt; }
    public String getOperationId() { return operationId; }
    public String getKind() { return kind; }
    public long getCompletedAt() { return completedAt; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
