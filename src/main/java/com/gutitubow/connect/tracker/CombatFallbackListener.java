package com.gutitubow.connect.tracker;

import com.gutitubow.connect.config.PluginConfig;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.GameMode;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * チャット監視（任意）および弓ヒット・キル・脱落順の補助計測リスナー
 * ※ Gutitubow がバニラダメージをキャンセルして独自HP/スペクテイター移行を行う場合にも対応
 */
public class CombatFallbackListener implements Listener {

    private record LastHit(String attackerMcid, long timestampMs) {}

    private static final long KILL_CREDIT_WINDOW_MS = 15_000L;
    private static final long DEATH_DEDUP_WINDOW_MS = 3_000L;

    private final Supplier<PluginConfig> configSupplier;
    private final MatchTracker tracker;

    // 重複カウント防止
    private final Map<UUID, Long> countedProjectiles = new ConcurrentHashMap<>();
    // 最後に攻撃したプレイヤー（カスタム死亡・スペクテイター移行時のキル判定用）
    private final Map<UUID, LastHit> lastAttackerByVictim = new ConcurrentHashMap<>();
    // 同一プレイヤーの死亡／脱落を複数イベントで二重計測しないためのデバウンス
    private final Map<UUID, Long> recentDeaths = new ConcurrentHashMap<>();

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

    @EventHandler(priority = EventPriority.MONITOR)
    public void onProjectileHit(ProjectileHitEvent event) {
        PluginConfig cfg = configSupplier.get();
        if (!cfg.isCombatFallbackEnabled() || !cfg.isTrackArrowHits()) {
            return;
        }
        if (!(event.getHitEntity() instanceof Player victim)) {
            return;
        }
        Projectile proj = event.getEntity();
        if (!(proj.getShooter() instanceof Player shooter)) {
            return;
        }
        if (shooter.getUniqueId().equals(victim.getUniqueId())) {
            return;
        }
        // 攻撃者を常に記録（矢以外の能力プロジェクタイルでのキルにも対応）
        lastAttackerByVictim.put(victim.getUniqueId(), new LastHit(shooter.getName(), System.currentTimeMillis()));
        if (proj instanceof AbstractArrow arrow) {
            recordArrowHitOnce(arrow.getUniqueId(), shooter, victim);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDamage(EntityDamageByEntityEvent event) {
        PluginConfig cfg = configSupplier.get();
        if (!cfg.isCombatFallbackEnabled()) {
            return;
        }
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        Entity damager = event.getDamager();
        Player attacker = null;

        if (damager instanceof AbstractArrow arrow && arrow.getShooter() instanceof Player shooter) {
            attacker = shooter;
            if (cfg.isTrackArrowHits() && !shooter.getUniqueId().equals(victim.getUniqueId())) {
                recordArrowHitOnce(arrow.getUniqueId(), shooter, victim);
            }
        } else if (damager instanceof Projectile proj && proj.getShooter() instanceof Player shooter) {
            attacker = shooter;
        } else if (damager instanceof Player p) {
            attacker = p;
        }

        if (attacker != null && !attacker.getUniqueId().equals(victim.getUniqueId())) {
            lastAttackerByVictim.put(victim.getUniqueId(), new LastHit(attacker.getName(), System.currentTimeMillis()));

            // Gutitubowが致死ダメージをキャンセルして独自リスポーン／観戦処理を行う場合のキル検知
            if (cfg.isTrackKillsAndDeaths()
                    && event.isCancelled()
                    && event.getFinalDamage() >= victim.getHealth()
                    && victim.getGameMode() != GameMode.SPECTATOR) {
                recordDeathOnce(victim, attacker.getName());
            }
        }
    }

    private void recordArrowHitOnce(UUID projectileId, Player shooter, Player victim) {
        long now = System.currentTimeMillis();
        Long prev = countedProjectiles.putIfAbsent(projectileId, now);
        if (prev != null) {
            return;
        }
        if (countedProjectiles.size() > 500) {
            countedProjectiles.entrySet().removeIf(e -> now - e.getValue() > 30_000L);
        }
        lastAttackerByVictim.put(victim.getUniqueId(), new LastHit(shooter.getName(), now));
        tracker.recordFallbackHit(shooter.getName());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerDeath(PlayerDeathEvent event) {
        PluginConfig cfg = configSupplier.get();
        if (!cfg.isCombatFallbackEnabled() || !cfg.isTrackKillsAndDeaths()) {
            return;
        }
        Player victim = event.getEntity();
        Player killer = victim.getKiller();
        String killerName = killer != null ? killer.getName() : consumeRecentAttacker(victim.getUniqueId());
        recordDeathOnce(victim, killerName);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        PluginConfig cfg = configSupplier.get();
        if (!cfg.isCombatFallbackEnabled() || !cfg.isTrackKillsAndDeaths()) {
            return;
        }
        if (event.getNewGameMode() != GameMode.SPECTATOR) {
            return;
        }
        Player victim = event.getPlayer();
        GameMode oldMode = victim.getGameMode();
        if (oldMode == GameMode.SURVIVAL || oldMode == GameMode.ADVENTURE) {
            String killerName = consumeRecentAttacker(victim.getUniqueId());
            if (killerName != null || tracker.isMatchInProgress()) {
                recordDeathOnce(victim, killerName);
            }
        }
    }

    private void recordDeathOnce(Player victim, String killerName) {
        long now = System.currentTimeMillis();
        Long lastDeath = recentDeaths.get(victim.getUniqueId());
        if (lastDeath != null && (now - lastDeath) < DEATH_DEDUP_WINDOW_MS) {
            return;
        }
        recentDeaths.put(victim.getUniqueId(), now);
        lastAttackerByVictim.remove(victim.getUniqueId());
        tracker.recordFallbackDeath(victim.getName(), killerName);
    }

    private String consumeRecentAttacker(UUID victimId) {
        LastHit last = lastAttackerByVictim.remove(victimId);
        if (last == null) {
            return null;
        }
        if (System.currentTimeMillis() - last.timestampMs() <= KILL_CREDIT_WINDOW_MS) {
            return last.attackerMcid();
        }
        return null;
    }
}
