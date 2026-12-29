package com.minesource.economy.api;

/** Stable, machine-readable error categories for the public Source Economy API. */
public enum ApiErrorCode {
    INVALID_ARGUMENT,
    UNKNOWN_CURRENCY,
    INSUFFICIENT_FUNDS,
    OPERATION_ID_CONFLICT,
    OPERATION_INCOMPLETE,
    ACCOUNT_NOT_FOUND,
    MODULE_DISABLED,
    DATABASE_UNAVAILABLE,
    NOT_FOUND,
    PERMISSION_DENIED,
    OUT_OF_STOCK,
    LIMIT_REACHED,
    MARKET_CLOSED,
    INVALID_STATE,
    BUSINESS_RULE_VIOLATION,
    INTERNAL_ERROR
}
