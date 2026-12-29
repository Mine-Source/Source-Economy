package com.minesource.economy.staging;

import com.minesource.economy.api.OperationReceipt;
import com.minesource.economy.api.SourceEconomyAPI;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
