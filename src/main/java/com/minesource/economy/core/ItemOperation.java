package com.minesource.economy.core;

import java.util.UUID;

/** Durable intent for an exact inventory removal that must be committed or refunded with its DB transaction. */
public record ItemOperation(String operationId, UUID owner, String itemData, int amount, int baseline, String source) {
    public ItemOperation {
        if (operationId == null || operationId.isBlank() || operationId.length() > 64
                || owner == null || itemData == null || itemData.isBlank()
                || itemData.length() > 8_388_608 || amount <= 0 || baseline < amount
                || source == null || source.isBlank() || source.length() > 128) {
            throw new IllegalArgumentException("Invalid durable item operation");
        }
    }
}
