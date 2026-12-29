package com.minesource.economy.api;

import com.minesource.economy.core.EcoException;
import java.sql.SQLException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Typed API failure. The code is stable; the message is diagnostic and may be localized by callers. */
public final class ApiException extends RuntimeException {
    private final ApiErrorCode code;
    private final String sourceCode;

    public ApiException(ApiErrorCode code, String message) {
        this(code, message, null, null);
    }

    public ApiException(ApiErrorCode code, String message, String sourceCode, Throwable cause) {
        super(message == null || message.isBlank() ? (code == null ? "INTERNAL_ERROR" : code.name()) : message, cause);
        this.code = code == null ? ApiErrorCode.INTERNAL_ERROR : code;
        this.sourceCode = sourceCode;
    }

    public ApiErrorCode code() { return code; }
    /** Original Source Economy message key, when the failure came from a business rule. */
    public String sourceCode() { return sourceCode; }

    public static ApiException from(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof ApiException api) return api;
        if (cause instanceof EcoException eco) {
            ApiErrorCode code = switch (eco.key()) {
                case "unknown-currency" -> ApiErrorCode.UNKNOWN_CURRENCY;
                case "insufficient-funds" -> ApiErrorCode.INSUFFICIENT_FUNDS;
                case "operation-id-conflict" -> ApiErrorCode.OPERATION_ID_CONFLICT;
                case "operation-incomplete" -> ApiErrorCode.OPERATION_INCOMPLETE;
                case "product-gone", "company-gone", "bank-gone", "budget-gone", "market-not-found", "auction-gone", "bank-not-found" -> ApiErrorCode.NOT_FOUND;
                case "no-permission", "bank-no-withdraw" -> ApiErrorCode.PERMISSION_DENIED;
                case "out-of-stock" -> ApiErrorCode.OUT_OF_STOCK;
                case "market-closed", "market-closed-hours" -> ApiErrorCode.MARKET_CLOSED;
                case "limit-reached", "max-orders", "max-listings", "bank-limit", "budget-exceeded" -> ApiErrorCode.LIMIT_REACHED;
                case "invalid-amount", "invalid-number" -> ApiErrorCode.INVALID_ARGUMENT;
                default -> ApiErrorCode.BUSINESS_RULE_VIOLATION;
            };
            return new ApiException(code, eco.key(), eco.key(), eco);
        }
        if (cause instanceof IllegalArgumentException || cause instanceof NullPointerException) {
            return new ApiException(ApiErrorCode.INVALID_ARGUMENT, cause.getMessage(), null, cause);
        }
        if (cause instanceof SQLException) {
            return new ApiException(ApiErrorCode.DATABASE_UNAVAILABLE, cause.getMessage(), null, cause);
        }
        return new ApiException(ApiErrorCode.INTERNAL_ERROR,
                cause == null ? "Unknown API failure" : cause.getMessage(), null, cause);
    }
}
