package com.minesource.economy.api;

import java.math.BigDecimal;

/** Immutable public currency metadata. */
public record CurrencyInfo(String id, String name, String symbol, int decimals,
                           BigDecimal startBalance, boolean transferable, boolean defaultCurrency) {}
