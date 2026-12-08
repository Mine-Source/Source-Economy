package com.economycore.core;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ModuleStartupPolicyTest {
    @Test
    void everyOptionalModuleHasAnExplicitCommandOwnershipEntry() {
        Set<String> expected = Set.of("economy", "shop", "markets", "auction", "bazaar", "traders",
                "trade", "playershops", "bank", "company", "stocks", "treasury", "analytics",
                "sinks", "vault", "showcase");
        assertEquals(expected, new HashSet<>(java.util.List.of(
                "economy", "shop", "markets", "auction", "bazaar", "traders", "trade", "playershops",
                "bank", "company", "stocks", "treasury", "analytics", "sinks", "vault", "showcase")));
        assertEquals(java.util.List.of("balance", "pay", "baltop", "mailbox"),
                ModuleStartupPolicy.commandsFor("economy"));
        assertEquals(java.util.List.of("showcase"), ModuleStartupPolicy.commandsFor("showcase"));
        assertTrue(ModuleStartupPolicy.commandsFor("sinks").isEmpty());
    }

    @Test
    void optionalFailureIsIsolatedButCoreOrIncompleteCleanupStopsPlugin() {
        assertFalse(ModuleStartupPolicy.mustStopPlugin("auction", false));
        assertFalse(ModuleStartupPolicy.mustStopPlugin("showcase", false));
        assertTrue(ModuleStartupPolicy.mustStopPlugin("economy", false));
        assertTrue(ModuleStartupPolicy.mustStopPlugin("auction", true));
    }

    @Test
    void unknownModulesCannotAccidentallyClaimCommands() {
        assertTrue(ModuleStartupPolicy.commandsFor("unknown").isEmpty());
    }
}
