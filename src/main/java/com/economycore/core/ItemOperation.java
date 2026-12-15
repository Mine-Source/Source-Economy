package com.economycore.core;

import java.util.UUID;

/** Durable intent for an exact inventory removal that must be committed or refunded atomically with its DB transaction. */
public record ItemOperation(String operationId, UUID owner, String itemData, int amount, int baseline, String source) {}
