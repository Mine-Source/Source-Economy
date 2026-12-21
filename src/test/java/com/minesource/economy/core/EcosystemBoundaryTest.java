package com.minesource.economy.core;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EcosystemBoundaryTest {
    @Test
    void economyHasNoDependenciesOnPeerSourcePlugins() throws Exception {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream("plugin.yml")) {
            assertNotNull(input);
            YamlConfiguration descriptor = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(input, StandardCharsets.UTF_8));
            List<String> peers = List.of("SourceAdmin", "SourceChat", "SourceCore", "SourceWarp", "SourceGames");
            for (String peer : peers) {
                assertFalse(descriptor.getStringList("depend").stream().anyMatch(peer::equalsIgnoreCase), peer);
                assertFalse(descriptor.getStringList("softdepend").stream().anyMatch(peer::equalsIgnoreCase), peer);
            }
            assertTrue(descriptor.contains("commands.pay"));
            assertTrue(descriptor.contains("commands.mailbox"));
        }
    }
}
