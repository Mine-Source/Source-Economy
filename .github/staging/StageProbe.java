package com.economycore.staging;

import com.economycore.api.EconomyAPI;
import com.economycore.core.EconomyCore;
import com.economycore.core.ItemOperation;
import com.economycore.core.Mailbox;
import com.economycore.gui.Menu;
import java.lang.reflect.Field;
import java.util.Map;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

public final class StageProbe extends JavaPlugin {
    @Override
    public void onEnable() {
        getLogger().info("STAGE_PROBE_READY");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1) return false;
        if ("audit".equalsIgnoreCase(args[0]) && sender instanceof Player player) {
            auditOpenMenu(player);
            return true;
        }
        if ("stress".equalsIgnoreCase(args[0])) {
            runStress();
            return true;
        }
        if (!(sender instanceof Player player)) return false;
        try {
            ItemOperation operation = Mailbox.prepareRemoval(player, new ItemStack(Material.DIAMOND), 2, "ci-crash-recovery");
            if ("crash".equalsIgnoreCase(args[0])) {
                getLogger().severe("STAGE_CRASH_UNCOMMITTED operation=" + operation.operationId());
                Runtime.getRuntime().halt(73);
                return true;
            }
            if ("commit-crash".equalsIgnoreCase(args[0])) {
                EconomyCore.get().db().tx(tx -> {
                    Mailbox.commitItemOperation(tx, operation);
                    return null;
                }).get(15, TimeUnit.SECONDS);
                getLogger().severe("STAGE_CRASH_COMMITTED operation=" + operation.operationId());
                Runtime.getRuntime().halt(74);
                return true;
            }
            Mailbox.refundItemOperation(operation);
            return false;
        } catch (Throwable error) {
            getLogger().log(java.util.logging.Level.SEVERE, "STAGE_PROBE_FAILED", error);
            return false;
        }
    }


    private void auditOpenMenu(Player player) {
        try {
            var top = player.getOpenInventory().getTopInventory();
            if (!(top.getHolder() instanceof Menu menu)) {
                player.sendMessage("STAGE_GUI_ACTIONS:NONE");
                return;
            }
            Field field = Menu.class.getDeclaredField("actions");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Integer, ?> actions = (Map<Integer, ?>) field.get(menu);
            String slots = actions.keySet().stream().sorted().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
            String title = player.getOpenInventory().getTitle().replace("|", "/");
            StringBuilder fingerprint = new StringBuilder();
            for (int slot = 0; slot < top.getSize(); slot++) {
                ItemStack item = top.getItem(slot);
                if (item == null || item.getType().isAir()) continue;
                String display = item.hasItemMeta() && item.getItemMeta().hasDisplayName()
                        ? item.getItemMeta().getDisplayName() : "";
                fingerprint.append(slot).append(':').append(item.getType().name()).append(':')
                        .append(item.getAmount()).append(':').append(display).append(';');
            }
            String encoded = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(fingerprint.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String result = "STAGE_GUI_ACTIONS:" + title + "|" + slots + "|" + encoded;
            getLogger().info(result);
            player.sendMessage(result);
        } catch (Throwable error) {
            getLogger().log(java.util.logging.Level.SEVERE, "STAGE_GUI_AUDIT_FAIL", error);
            player.sendMessage("STAGE_GUI_AUDIT_FAIL:" + error.getClass().getSimpleName());
        }
    }

    private void runStress() {
        EconomyAPI api = getServer().getServicesManager().load(EconomyAPI.class);
        if (api == null) {
            getLogger().severe("STAGE_STRESS_FAIL: EconomyAPI service unavailable");
            return;
        }
        String currency = api.defaultCurrency();
        UUID source = UUID.randomUUID();
        List<UUID> destinations = new ArrayList<>();
        for (int i = 0; i < 20; i++) destinations.add(UUID.randomUUID());
        BigDecimal seed = new BigDecimal("100.00");
        api.deposit(source, currency, seed, "ci-stress-seed")
                .thenCompose(deposited -> {
                    if (!deposited) return CompletableFuture.failedFuture(new IllegalStateException("Could not seed stress account"));
                    List<CompletableFuture<Boolean>> transfers = new ArrayList<>();
                    for (int i = 0; i < 1000; i++) {
                        UUID destination = destinations.get(i % destinations.size());
                        transfers.add(api.transfer(source, destination, currency, new BigDecimal("0.01"), "ci-concurrent-transfer"));
                    }
                    return CompletableFuture.allOf(transfers.toArray(CompletableFuture[]::new))
                            .thenCompose(ignored -> {
                                if (transfers.stream().anyMatch(future -> !Boolean.TRUE.equals(future.join()))) {
                                    return CompletableFuture.failedFuture(new IllegalStateException("One or more concurrent transfers failed"));
                                }
                                List<CompletableFuture<BigDecimal>> balances = new ArrayList<>();
                                balances.add(api.getBalance(source, currency));
                                for (UUID destination : destinations) balances.add(api.getBalance(destination, currency));
                                return CompletableFuture.allOf(balances.toArray(CompletableFuture[]::new))
                                        .thenApply(done -> {
                                            BigDecimal total = BigDecimal.ZERO;
                                            for (CompletableFuture<BigDecimal> balance : balances) total = total.add(balance.join());
                                            BigDecimal sourceBalance = balances.get(0).join();
                                            if (total.compareTo(seed) != 0 || sourceBalance.compareTo(new BigDecimal("90.00")) != 0) {
                                                throw new IllegalStateException("Ledger conservation mismatch: total=" + total + " source=" + sourceBalance);
                                            }
                                            return sourceBalance;
                                        });
                            });
                })
                .thenCompose(sourceBalance -> api.transfer(source, destinations.get(0), currency,
                        new BigDecimal("1000.00"), "ci-insufficient-funds"))
                .thenCompose(unexpectedSuccess -> {
                    if (unexpectedSuccess) return CompletableFuture.failedFuture(new IllegalStateException("Insufficient-funds transfer unexpectedly succeeded"));
                    return api.getBalance(source, currency);
                })
                .whenComplete((balance, error) -> {
                    if (error != null) {
                        getLogger().log(java.util.logging.Level.SEVERE, "STAGE_STRESS_FAIL", error);
                    } else if (balance.compareTo(new BigDecimal("90.00")) == 0) {
                        getLogger().info("STAGE_STRESS_PASS operations=1000 conserved=100.00 remaining=90.00");
                    } else {
                        getLogger().severe("STAGE_STRESS_FAIL: unexpected post-rejection balance " + balance);
                    }
                });
    }
}
