package com.gutitubow.connect.tracker;

import com.gutitubow.connect.config.PluginConfig;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;

import java.util.function.Supplier;

/**
 * チャット監視（任意）および弓ヒット・キル・死亡順の補助計測リスナー
 */
public class CombatFallbackListener implements Listener {

    private final Supplier<PluginConfig> configSupplier;
    private final MatchTracker tracker;

    public CombatFallbackListener(Supplier<PluginConfig> configSupplier, MatchTracker tracker) {
        this.configSupplier = configSupplier;
        this.tracker = tracker;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerChat(AsyncChatEvent event) {
        PluginConfig cfg = configSupplier.get();
        if (!cfg.isListenPlayerChat()) {
            return;
        }
        String plain = PlainTextComponentSerializer.plainText().serialize(event.message());
        if (!plain.isBlank()) {
            tracker.handleMessageLine(Log4jChatInterceptor.stripColors(plain));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onArrowDamage(EntityDamageByEntityEvent event) {
        PluginConfig cfg = configSupplier.get();
        if (!cfg.isCombatFallbackEnabled() || !cfg.isTrackArrowHits()) {
            return;
        }
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        Entity damager = event.getDamager();
        if (damager instanceof Arrow arrow && arrow.getShooter() instanceof Player shooter) {
            if (!shooter.getUniqueId().equals(victim.getUniqueId())) {
                tracker.recordFallbackHit(shooter.getName());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerDeath(PlayerDeathEvent event) {
        PluginConfig cfg = configSupplier.get();
        if (!cfg.isCombatFallbackEnabled() || !cfg.isTrackKillsAndDeaths()) {
            return;
        }
        Player victim = event.getEntity();
        Player killer = victim.getKiller();
        tracker.recordFallbackDeath(victim.getName(), killer != null ? killer.getName() : null);
    }
}
