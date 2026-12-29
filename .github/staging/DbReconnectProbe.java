package com.minesource.economy.staging;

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
        if ("seed".equalsIgnoreCase(args[0])) {
            api.deposit(ACCOUNT, currency, new BigDecimal("1.00"), "CI writer restart seed", "ci-writer-restart-seed")
                    .whenComplete((applied, error) -> {
                        if (error == null && Boolean.TRUE.equals(applied)) {
                            getLogger().info("DB_RECONNECT_SEED_PASS");
                        } else {
                            getLogger().log(java.util.logging.Level.SEVERE, "DB_RECONNECT_SEED_FAIL", error);
                        }
                    });
            return true;
        }
        if ("outage".equalsIgnoreCase(args[0])) {
            api.depositDetailed(ACCOUNT, currency, new BigDecimal("5.00"),
                            "CI operation while database is stopped", OPERATION)
                    .whenComplete((receipt, error) -> {
                        if (error != null) {
                            getLogger().warning("DB_RECONNECT_OUTAGE_EXPECTED: interrupted write failed explicitly");
                        } else {
                            getLogger().severe("DB_RECONNECT_OUTAGE_FAIL: unavailable database write was not rejected");
                        }
                    });
            return true;
        }
        if ("recover".equalsIgnoreCase(args[0])) {
            CompletableFuture<com.minesource.economy.api.OperationReceipt> first = api.depositDetailed(
                    ACCOUNT, currency, new BigDecimal("5.00"), "CI retry after writer reconnection", OPERATION);
            first.thenCompose(applied -> api.depositDetailed(ACCOUNT, currency, new BigDecimal("5.00"),
                            "CI retry after writer reconnection", OPERATION)
                    .thenCompose(duplicate -> api.getBalance(ACCOUNT, currency)
                            .thenApply(balance -> new Recovery(applied.applied(), duplicate.applied(), balance))))
                    .whenComplete((result, error) -> {
                        if (error != null) {
                            getLogger().log(java.util.logging.Level.SEVERE, "DB_RECONNECT_RECOVERY_FAIL", error);
                            return;
                        }
                        if (Boolean.TRUE.equals(result.firstApplied())
                                && Boolean.FALSE.equals(result.duplicateApplied())
                                && result.balance().compareTo(new BigDecimal("6.00")) == 0) {
                            getLogger().info("DB_RECONNECT_RECOVERY_PASS firstApplied=true duplicateApplied=false balance="
                                    + result.balance().toPlainString());
                        } else {
                            getLogger().severe("DB_RECONNECT_RECOVERY_FAIL firstApplied=" + result.firstApplied()
                                    + " duplicateApplied=" + result.duplicateApplied()
                                    + " balance=" + result.balance().toPlainString());
                        }
                    });
            return true;
        }
        return false;
    }

    private record Recovery(Boolean firstApplied, Boolean duplicateApplied, BigDecimal balance) {}
}
