package com.minesource.economy.events;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired after a durable economic operation receipt transitions to COMMITTED.
 * The result is the persisted operation result string, not a localized player message.
 */
public final class EconomicOperationEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final String operationId, kind, result;
    private final long completedAt;

    public EconomicOperationEvent(String operationId, String kind, String result, long completedAt) {
        this.operationId = operationId;
        this.kind = kind;
        this.result = result == null ? "" : result;
        this.completedAt = completedAt;
    }

    public String operationId() { return operationId; }
    public String kind() { return kind; }
    public String result() { return result; }
    public long completedAt() { return completedAt; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
