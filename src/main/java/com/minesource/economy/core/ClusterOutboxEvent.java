package com.minesource.economy.core;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Notification fired on the Bukkit main thread for a durable event addressed to this server.
 * Dispatch acknowledgement means the Bukkit event was broadcast, not that every listener's
 * external side effect succeeded. Consumers requiring durable processing must use a transactional
 * outbox receipt in the same SQL transaction as their own database effect.
 */
public final class ClusterOutboxEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final OutboxStore.Event outboxEvent;
    private final String consumerId;

    public ClusterOutboxEvent(OutboxStore.Event outboxEvent, String consumerId) {
        super(false);
        this.outboxEvent = java.util.Objects.requireNonNull(outboxEvent, "outboxEvent");
        this.consumerId = java.util.Objects.requireNonNull(consumerId, "consumerId");
    }

    public OutboxStore.Event outboxEvent() { return outboxEvent; }
    public String consumerId() { return consumerId; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
