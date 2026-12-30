package com.minesource.economy.staging;

import com.minesource.economy.api.OperationReceipt;
import com.minesource.economy.api.SourceEconomyAPI;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

/** CI-only probe that exercises the plugin's real serialized Db writer on Paper. */
public final class DbReconnectProbe extends JavaPlugin {
    private static final UUID ACCOUNT = UUID.fromString("f62e1c9e-86d9-4dd0-8a6f-6e84c08cba41");
    private static final String OPERATION = "ci-writer-restart-operation";
    private static final String BEFORE_COMMIT = "ci-network-before-commit-operation";
    private static final String AMBIGUOUS_COMMIT = "ci-network-ambiguous-commit-operation";

    @Override
    public void onEnable() {
        getLogger().info("DB_RECONNECT_PROBE_READY");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1) return false;
        SourceEconomyAPI api = getServer().getServicesManager().load(SourceEconomyAPI.class);
        if (api == null) {
            getLogger().severe("DB_RECONNECT_PROBE_FAIL: Source Economy API service unavailable");
            return true;
        }
        String currency = api.defaultCurrency();
        switch (args[0].toLowerCase(java.util.Locale.ROOT)) {
            case "seed" -> api.deposit(ACCOUNT, currency, new BigDecimal("1.00"),
                    "CI writer restart seed", "ci-writer-restart-seed")
                    .whenComplete((applied, error) -> {
                        if (error == null && Boolean.TRUE.equals(applied)) {
                            getLogger().info("DB_RECONNECT_SEED_PASS");
                        } else {
                            getLogger().log(java.util.logging.Level.SEVERE, "DB_RECONNECT_SEED_FAIL", error);
                        }
                    });
            case "outage" -> api.depositDetailed(ACCOUNT, currency, new BigDecimal("5.00"),
                    "CI operation while database is stopped", OPERATION)
                    .whenComplete((receipt, error) -> {
                        if (error != null) {
                            getLogger().warning("DB_RECONNECT_OUTAGE_EXPECTED: interrupted write failed explicitly");
                        } else {
                            getLogger().severe("DB_RECONNECT_OUTAGE_FAIL: unavailable database write was not rejected");
                        }
                    });
            case "recover" -> verifyRetry(api, currency, OPERATION, new BigDecimal("5.00"),
                    "CI retry after writer reconnection", true, new BigDecimal("6.00"),
                    "DB_RECONNECT_RECOVERY_PASS", "DB_RECONNECT_RECOVERY_FAIL");
            case "before-commit" -> expectFailure(api.depositDetailed(ACCOUNT, currency,
                    new BigDecimal("2.00"), "CI retry after pre-commit network cut", BEFORE_COMMIT),
                    "DB_NETWORK_PRECOMMIT_FAILURE_PASS", "DB_NETWORK_PRECOMMIT_FAILURE_FAIL");
            case "before-commit-retry" -> verifyRetry(api, currency, BEFORE_COMMIT, new BigDecimal("2.00"),
                    "CI retry after pre-commit network cut", true, new BigDecimal("3.00"),
                    "DB_NETWORK_PRECOMMIT_RETRY_PASS", "DB_NETWORK_PRECOMMIT_RETRY_FAIL");
            case "ambiguous-commit" -> expectFailure(api.depositDetailed(ACCOUNT, currency,
                    new BigDecimal("4.00"), "CI retry after ambiguous COMMIT acknowledgement", AMBIGUOUS_COMMIT),
                    "DB_NETWORK_AMBIGUOUS_FAILURE_PASS", "DB_NETWORK_AMBIGUOUS_FAILURE_FAIL");
            case "ambiguous-commit-retry" -> verifyRetry(api, currency, AMBIGUOUS_COMMIT,
                    new BigDecimal("4.00"), "CI retry after ambiguous COMMIT acknowledgement",
                    false, new BigDecimal("7.00"), "DB_NETWORK_AMBIGUOUS_RETRY_PASS",
                    "DB_NETWORK_AMBIGUOUS_RETRY_FAIL");
            case "stress" -> runRemoteLoad(api, currency);
            default -> { return false; }
        }
        return true;
    }

    private void expectFailure(CompletableFuture<OperationReceipt> operation, String pass, String fail) {
        operation.whenComplete((receipt, error) -> {
            if (error != null) {
                getLogger().info(pass + ": operation future completed exceptionally; no success was reported");
            } else {
                getLogger().severe(fail + ": operation unexpectedly returned applied="
                        + receipt.applied());
            }
        });
    }


    private void runRemoteLoad(SourceEconomyAPI api, String currency) {
        UUID source = UUID.randomUUID();
        java.util.List<UUID> destinations = new java.util.ArrayList<>();
        for (int i = 0; i < 32; i++) destinations.add(UUID.randomUUID());
        BigDecimal seed = new BigDecimal("100.00");
        long started = System.nanoTime();
        api.depositDetailed(source, currency, seed, "CI remote SQL load seed", "ci-remote-load-seed-" + source)
                .thenCompose(seedReceipt -> {
                    if (!seedReceipt.applied()) {
                        return CompletableFuture.failedFuture(new IllegalStateException("Remote load seed was not applied"));
                    }
                    CompletableFuture<Void> batch = CompletableFuture.completedFuture(null);
                    for (int round = 0; round < 5; round++) {
                        final int batchNumber = round;
                        batch = batch.thenCompose(ignored -> {
                            java.util.List<CompletableFuture<OperationReceipt>> operations = new java.util.ArrayList<>();
                            for (int i = 0; i < 1000; i++) {
                                UUID destination = destinations.get(i % destinations.size());
                                String operationId = "ci-remote-load-" + source + "-" + batchNumber + "-" + i;
                                operations.add(api.transferDetailed(source, destination, currency,
                                        new BigDecimal("0.01"), "CI concurrent remote SQL load", operationId));
                            }
                            return CompletableFuture.allOf(operations.toArray(CompletableFuture[]::new))
                                    .thenRun(() -> {
                                        long applied = operations.stream().map(CompletableFuture::join)
                                                .filter(OperationReceipt::applied).count();
                                        if (applied != 1000) {
                                            throw new IllegalStateException("Remote load batch " + batchNumber
                                                    + " applied " + applied + " of 1000 transfers");
                                        }
                                    });
                        });
                    }
                    return batch.thenCompose(ignored -> {
                        java.util.List<CompletableFuture<BigDecimal>> balances = new java.util.ArrayList<>();
                        balances.add(api.getBalance(source, currency));
                        for (UUID destination : destinations) balances.add(api.getBalance(destination, currency));
                        return CompletableFuture.allOf(balances.toArray(CompletableFuture[]::new))
                                .thenApply(done -> {
                                    BigDecimal total = BigDecimal.ZERO;
                                    for (CompletableFuture<BigDecimal> balance : balances) total = total.add(balance.join());
                                    BigDecimal remaining = balances.get(0).join();
                                    if (total.compareTo(seed) != 0 || remaining.compareTo(new BigDecimal("50.00")) != 0) {
                                        throw new IllegalStateException("Remote load ledger mismatch: total="
                                                + total + " source=" + remaining);
                                    }
                                    return remaining;
                                });
                    });
                })
                .whenComplete((remaining, error) -> {
                    if (error != null) {
                        getLogger().log(java.util.logging.Level.SEVERE, "DB_REMOTE_LOAD_FAIL", error);
                        return;
                    }
                    long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                    double throughput = elapsedMillis == 0 ? 5000.0 : 5000.0 * 1000.0 / elapsedMillis;
                    getLogger().info("DB_REMOTE_LOAD_PASS source=" + source + " operations=5000 batches=5 conserved=100.00 remaining="
                            + remaining.toPlainString() + " elapsedMs=" + elapsedMillis
                            + " throughputOpsPerSecond=" + String.format(java.util.Locale.ROOT, "%.2f", throughput));
                });
    }

    private void verifyRetry(SourceEconomyAPI api, String currency, String operationId,
                             BigDecimal amount, String reason, boolean expectedApplied,
                             BigDecimal expectedBalance, String pass, String fail) {
        CompletableFuture<OperationReceipt> first = api.depositDetailed(
                ACCOUNT, currency, amount, reason, operationId);
        first.thenCompose(receipt -> api.depositDetailed(ACCOUNT, currency, amount, reason, operationId)
                .thenCompose(duplicate -> api.getBalance(ACCOUNT, currency)
                        .thenApply(balance -> new RetryResult(receipt.applied(), duplicate.applied(), balance))))
                .whenComplete((result, error) -> {
                    if (error != null) {
                        getLogger().log(java.util.logging.Level.SEVERE, fail, error);
                        return;
                    }
                    if (result.firstApplied() == expectedApplied && !result.duplicateApplied()
                            && result.balance().compareTo(expectedBalance) == 0) {
                        getLogger().info(pass + " firstApplied=" + result.firstApplied()
                                + " duplicateApplied=false balance=" + result.balance().toPlainString());
                    } else {
                        getLogger().severe(fail + " firstApplied=" + result.firstApplied()
                                + " duplicateApplied=" + result.duplicateApplied()
                                + " balance=" + result.balance().toPlainString());
                    }
                });
    }

    private record RetryResult(boolean firstApplied, boolean duplicateApplied, BigDecimal balance) {}
}
