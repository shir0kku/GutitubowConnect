package com.gutitubow.connect.command;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/**
 * Paper ネイティブコマンド: /c — 全オンラインプレイヤーの持ち物をクリアする
 */
public class ClearAllCommand implements BasicCommand {

    private static final String ADMIN_PERMISSION = "gutitubowconnect.admin";

    @Override
    public String permission() {
        return ADMIN_PERMISSION;
    }

    @Override
    public void execute(CommandSourceStack source, String[] args) {
        CommandSender sender = source.getSender();
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage("§c権限がありません (" + ADMIN_PERMISSION + ")。");
            return;
        }

        int count = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.getInventory().clear();
            player.getInventory().setArmorContents(null);
            player.getInventory().setItemInOffHand(null);
            player.setItemOnCursor(null);
            count++;
        }

        sender.sendMessage("§a[GutitubowConnect] 全プレイヤー（" + count + "名）の持ち物をクリアしました。");
    }
}
