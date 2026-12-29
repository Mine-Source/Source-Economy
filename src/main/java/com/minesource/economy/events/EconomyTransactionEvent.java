package com.minesource.economy.events;

import java.math.BigDecimal;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired synchronously after a ledger transaction commits.
 * This event is observational and cannot cancel or roll back committed money.
 */
public final class EconomyTransactionEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final long timestamp;
    private final String type;
    private final String fromType, fromId, toType, toId, currency, note, operationId;
    private final BigDecimal amount, fee, tax;

    public EconomyTransactionEvent(long timestamp, String type, String fromType, String fromId,
                                   String toType, String toId, String currency, BigDecimal amount,
                                   BigDecimal fee, BigDecimal tax, String note, String operationId) {
        this.timestamp = timestamp;
        this.type = type;
        this.fromType = fromType;
        this.fromId = fromId;
        this.toType = toType;
        this.toId = toId;
        this.currency = currency;
        this.amount = amount;
        this.fee = fee;
        this.tax = tax;
        this.note = note == null ? "" : note;
        this.operationId = operationId == null ? "" : operationId;
    }

    public long timestamp() { return timestamp; }
    public String type() { return type; }
    public String fromType() { return fromType; }
    public String fromId() { return fromId; }
    public String toType() { return toType; }
    public String toId() { return toId; }
    public String currency() { return currency; }
    public BigDecimal amount() { return amount; }
    public BigDecimal fee() { return fee; }
    public BigDecimal tax() { return tax; }
    public String note() { return note; }
    public String operationId() { return operationId; }
    public long getTimestamp() { return timestamp; }
    public String getType() { return type; }
    public String getFromType() { return fromType; }
    public String getFromId() { return fromId; }
    public String getToType() { return toType; }
    public String getToId() { return toId; }
    public String getCurrency() { return currency; }
    public BigDecimal getAmount() { return amount; }
    public BigDecimal getFee() { return fee; }
    public BigDecimal getTax() { return tax; }
    public String getNote() { return note; }
    public String getOperationId() { return operationId; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
