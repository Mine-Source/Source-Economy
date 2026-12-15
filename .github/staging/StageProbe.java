package com.economycore.staging;

import com.economycore.core.EconomyCore;
import com.economycore.core.ItemOperation;
import com.economycore.core.Mailbox;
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
        if (!(sender instanceof Player player) || args.length != 1) return false;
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
}
