package com.minesource.economy.core;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ModuleStartupPolicyTest {
    @Test
    void everyOptionalModuleHasAnExplicitCommandOwnershipEntry() {
        Set<String> expected = Set.of("economy", "shop", "markets", "auction", "bazaar", "traders",
                "trade", "playershops", "bank", "company", "stocks", "treasury", "analytics",
                "sinks", "vault", "showcase");
        assertEquals(expected, ModuleStartupPolicy.moduleIds());
        assertEquals(java.util.List.of("balance", "pay", "baltop", "mailbox"),
                ModuleStartupPolicy.commandsFor("economy"));
        assertEquals(java.util.List.of("showcase"), ModuleStartupPolicy.commandsFor("showcase"));
        assertTrue(ModuleStartupPolicy.commandsFor("sinks").isEmpty());
    }


    @Test
    void everyPluginCommandHasExactlyOneModuleOwnerExceptAdminHub() throws Exception {
        Set<String> mapped = new HashSet<>();
        for (String module : ModuleStartupPolicy.moduleIds()) {
            for (String command : ModuleStartupPolicy.commandsFor(module)) {
                assertTrue(mapped.add(command), "Command has multiple module owners: " + command);
            }
        }

        try (InputStream input = getClass().getClassLoader().getResourceAsStream("plugin.yml")) {
            assertNotNull(input);
            YamlConfiguration descriptor = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(input, StandardCharsets.UTF_8));
            Set<String> declared = new HashSet<>(descriptor.getConfigurationSection("commands").getKeys(false));
            declared.remove("eco"); // Registered by the core administration hub after module startup.
            assertEquals(declared, mapped);
        }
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
