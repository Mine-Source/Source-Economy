package com.minesource.economy;

import com.minesource.economy.api.SourceEconomyAPI;
import com.minesource.economy.api.AccountRef;
import com.minesource.economy.api.CurrencyInfo;
import com.minesource.economy.api.TransactionRecord;
import com.minesource.economy.api.OperationReceipt;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class EcosystemBoundaryTest {
    private static String read(String path) throws IOException {
        return Files.readString(Path.of(path));
    }

    private static boolean dependencyHasScope(String pom, String artifact, String scope) {
        Pattern dependency = Pattern.compile(
                "(?s)<dependency>\\s*<groupId>[^<]+</groupId>\\s*<artifactId>"
                        + Pattern.quote(artifact)
                        + "</artifactId>(.*?)</dependency>");
        Matcher matcher = dependency.matcher(pom);
        while (matcher.find()) {
            if (Pattern.compile("<scope>" + Pattern.quote(scope) + "</scope>")
                    .matcher(matcher.group(1)).find()) return true;
        }
        return false;
    }

    @Test
    void optionalPluginsRemainSoftDependencies() throws IOException {
        String plugin = read("src/main/resources/plugin.yml");
        assertTrue(plugin.contains("softdepend: [LuckPerms, Vault, PlaceholderAPI]"));
        assertFalse(Pattern.compile("(?m)^depend:.*(?:LuckPerms|Vault|PlaceholderAPI)")
                .matcher(plugin).find());
        assertFalse(plugin.contains("folia-supported: true"));
    }

    @Test
    void serverAndIntegrationApisAreNeverRuntimeShadedDependencies() throws IOException {
        String pom = read("pom.xml");
        assertTrue(dependencyHasScope(pom, "paper-api", "provided"));
        assertTrue(dependencyHasScope(pom, "spigot-api", "provided"));
        assertTrue(dependencyHasScope(pom, "placeholderapi", "provided"));
        assertTrue(dependencyHasScope(pom, "sqlite-jdbc", "runtime"));
        assertFalse(pom.contains("<artifactId>Vault</artifactId>"));
        assertFalse(pom.contains("<artifactId>vault</artifactId>"));
        assertFalse(pom.contains("<artifactId>LuckPerms</artifactId>"));
        assertFalse(pom.contains("<artifactId>luckperms-api</artifactId>"));
    }

    @Test
    void publicEconomyDataContractsDoNotExposeBukkitTypes() throws Exception {
        assertTrue(SourceEconomyAPI.class.isInterface());
        assertEquals("com.minesource.economy.api", SourceEconomyAPI.class.getPackageName());
        assertEquals(CompletableFuture.class,
                SourceEconomyAPI.class.getMethod("getBalance", java.util.UUID.class, String.class).getReturnType());
        assertEquals(CompletableFuture.class,
                SourceEconomyAPI.class.getMethod("transfer", java.util.UUID.class, java.util.UUID.class,
                        String.class, BigDecimal.class, String.class).getReturnType());

        // The API keeps Player-aware authorization helpers on its service surface,
        // but its portable value objects must remain independent of Bukkit.
        for (Class<?> contract : List.of(AccountRef.class, CurrencyInfo.class,
                TransactionRecord.class, OperationReceipt.class)) {
            boolean exposesBukkit = java.util.Arrays.stream(contract.getRecordComponents())
                    .anyMatch(component -> component.getType().getName().startsWith("org.bukkit."));
            assertFalse(exposesBukkit, contract.getSimpleName() + " must not contain Bukkit types.");
        }
    }

    @Test
    void vaultAndLuckPermsAreIsolatedBehindOptionalIntegrationBoundaries() throws IOException {
        String vault = read("src/main/java/com/minesource/economy/api/VaultBridge.java");
        String papi = read("src/main/java/com/minesource/economy/api/PapiExpansion.java");
        String allSources;
        try (Stream<Path> paths = Files.walk(Path.of("src/main/java"))) {
            allSources = paths.filter(path -> path.toString().endsWith(".java"))
                    .map(path -> {
                        try { return Files.readString(path); }
                        catch (IOException error) { throw new java.io.UncheckedIOException(error); }
                    }).reduce("", (left, right) -> left + "\n" + right);
        }
        assertFalse(allSources.contains("import net.milkbowl.vault."));
        assertFalse(allSources.contains("import net.luckperms.api."));
        assertTrue(vault.contains("Class.forName") || vault.contains("getRegistration"));
        assertTrue(papi.contains("PlaceholderExpansion"));
    }

    @Test
    void safeProviderAndStorageDefaultsStayConservative() throws IOException {
        String config = read("src/main/resources/config.yml");
        assertTrue(config.contains("synchronous: FULL"));
        assertTrue(config.contains("force-priority: false"));
    }
}
