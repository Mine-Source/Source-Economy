package com.minesource.economy.compat;

import com.minesource.economy.api.SourceEconomyAPI;
import java.util.UUID;
import me.clip.placeholderapi.PlaceholderAPI;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class CompatProbe extends JavaPlugin {
    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(new Listener() {
            @EventHandler
            public void onPluginEnable(PluginEnableEvent event) {
                if ("SourceEconomy".equals(event.getPlugin().getName())) {
                    Bukkit.getScheduler().runTaskLater(CompatProbe.this, () -> verify("after-restore"), 2L);
                }
            }
        }, this);
        verify("initial");
    }

    private void verify(String stage) {
        try {
            SourceEconomyAPI api = Bukkit.getServicesManager().load(SourceEconomyAPI.class);
            if (api == null || api.currencies() == null || api.currencies().isEmpty()) {
                throw new IllegalStateException("Source-Economy Bukkit EconomyAPI service is unavailable");
            }

            Economy vault = Bukkit.getServicesManager().load(Economy.class);
            if (vault == null || !"Source Economy".equals(vault.getName())) {
                throw new IllegalStateException("Vault did not select the Source-Economy provider");
            }

            OfflinePlayer account = Bukkit.getOfflinePlayer(UUID.fromString("00000000-0000-0000-0000-000000000321"));
            if (!vault.hasAccount(account) && !vault.createPlayerAccount(account)) {
                throw new IllegalStateException("Vault could not create an offline player account");
            }
            double before = vault.getBalance(account);
            EconomyResponse deposit = vault.depositPlayer(account, 25.0);
            if (!deposit.transactionSuccess()) throw new IllegalStateException("Vault deposit failed: " + deposit.errorMessage);
            EconomyResponse withdraw = vault.withdrawPlayer(account, 10.0);
            if (!withdraw.transactionSuccess()) throw new IllegalStateException("Vault withdrawal failed: " + withdraw.errorMessage);
            double after = vault.getBalance(account);
            if (Math.abs(after - (before + 15.0)) > 0.0001) {
                throw new IllegalStateException("Vault balance mismatch after committed deposit/withdraw: " + before + " -> " + after);
            }

            String symbol = PlaceholderAPI.setPlaceholders(null, "%sourceeconomy_symbol%");
            if (symbol == null || symbol.isBlank() || symbol.contains("%economycore_")) {
                throw new IllegalStateException("PlaceholderAPI did not resolve %economycore_symbol%");
            }

            var luckPerms = Bukkit.getPluginManager().getPlugin("LuckPerms");
            if (luckPerms == null || !luckPerms.isEnabled()) {
                throw new IllegalStateException("LuckPerms did not load");
            }
            Class<?> luckPermsApi = Class.forName("net.luckperms.api.LuckPerms", true, luckPerms.getClass().getClassLoader());
            Object permissionService = Bukkit.getServicesManager().load(luckPermsApi);
            if (permissionService == null) throw new IllegalStateException("LuckPerms API service is unavailable");

            getLogger().info("COMPAT_PROBE: PASS [" + stage + "] — SourceEconomyAPI, Vault transactions, PlaceholderAPI expansion, and LuckPerms service.");
        } catch (Throwable error) {
            getLogger().severe("COMPAT_PROBE: FAIL [" + stage + "] — " + error.getClass().getSimpleName() + ": " + error.getMessage());
            error.printStackTrace();
        }
    }
}
