package com.minesource.economy.api;

import java.math.BigDecimal;

/** Immutable journal entry returned by the public transaction-history API. */
public record TransactionRecord(long timestamp, String type,
                                String fromType, String fromId, String toType, String toId,
                                String currency, BigDecimal amount, BigDecimal fee, BigDecimal tax,
                                String note, String operationId) {}
