package com.minesource.economy.api;

import java.math.BigDecimal;

/** Result of an idempotent public API money operation. */
public record OperationReceipt(String operationId, boolean applied, String currency,
                               BigDecimal amount, AccountRef from, AccountRef to) {}
