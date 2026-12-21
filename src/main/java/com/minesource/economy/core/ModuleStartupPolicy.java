package com.minesource.economy.core;

import java.util.List;
import java.util.Map;

/** Startup ownership map used to isolate optional module failures without leaving ghost commands. */
final class ModuleStartupPolicy {
    private static final Map<String, List<String>> COMMANDS = Map.ofEntries(
            Map.entry("economy", List.of("balance", "pay", "baltop", "mailbox")),
            Map.entry("shop", List.of("shop", "sellall")),
            Map.entry("markets", List.of("markets")),
            Map.entry("auction", List.of("ah")),
            Map.entry("bazaar", List.of("bazaar")),
            Map.entry("traders", List.of("trader")),
            Map.entry("trade", List.of("trade")),
            Map.entry("playershops", List.of("pshop")),
            Map.entry("bank", List.of("bank")),
            Map.entry("company", List.of("company")),
            Map.entry("stocks", List.of("stocks")),
            Map.entry("treasury", List.of("treasury")),
            Map.entry("analytics", List.of("ecostats")),
            Map.entry("sinks", List.of()),
            Map.entry("vault", List.of("vault")),
            Map.entry("showcase", List.of("showcase"))
    );

    private ModuleStartupPolicy() {}

    static java.util.Set<String> moduleIds() { return COMMANDS.keySet(); }

    static List<String> commandsFor(String moduleId) {
        return COMMANDS.getOrDefault(moduleId, List.of());
    }

    static boolean mustStopPlugin(String moduleId, boolean cleanupFailed) {
        return cleanupFailed || "economy".equals(moduleId);
    }
}
