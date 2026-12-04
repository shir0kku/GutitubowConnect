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
 * ※ キルとヒットは完全に別カウントとし、キルを取った最後の一撃はヒットに加算しない
 */
public class CombatFallbackListener implements Listener {

    private record LastHit(String attackerMcid, long timestampMs, boolean countedAsArrowHit) {}

    private static final long KILL_CREDIT_WINDOW_MS = 15_000L;
    private static final long DEATH_DEDUP_WINDOW_MS = 3_000L;

    private final Supplier<PluginConfig> configSupplier;
    private final MatchTracker tracker;

    // 重複カウント防止
    private final Map<UUID, Long> countedProjectiles = new ConcurrentHashMap<>();
    // 最後に攻撃したプレイヤー（キル判定＋キル時ヒット取り消し用）
    private final Map<UUID, LastHit> lastAttackerByVictim = new ConcurrentHashMap<>();
    // 同一プレイヤーの死亡／脱落を複数イベントで二重計測しないためのデバウンス
    private final Map<UUID, Long> recentDeaths = new ConcurrentHashMap<>();

    public CombatFallbackListener(Supplier<PluginConfig> configSupplier, MatchTracker tracker) {
        this.configSupplier = configSupplier;
        this.tracker = tracker;
    }

    /**
     * ゲーム開始時に試合前の攻撃履歴・プロジェクタイル・死亡デバウンスを全クリアする
     */
    public void resetCombatState() {
        countedProjectiles.clear();
        lastAttackerByVictim.clear();
        recentDeaths.clear();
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
        if (proj instanceof AbstractArrow arrow) {
            recordArrowHitOnce(arrow.getUniqueId(), shooter, victim);
        } else {
            lastAttackerByVictim.put(victim.getUniqueId(), new LastHit(shooter.getName(), System.currentTimeMillis(), false));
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
        boolean isArrow = false;

        if (damager instanceof AbstractArrow arrow && arrow.getShooter() instanceof Player shooter) {
            attacker = shooter;
            isArrow = true;
            if (cfg.isTrackArrowHits() && !shooter.getUniqueId().equals(victim.getUniqueId())) {
                recordArrowHitOnce(arrow.getUniqueId(), shooter, victim);
            }
        } else if (damager instanceof Projectile proj && proj.getShooter() instanceof Player shooter) {
            attacker = shooter;
        } else if (damager instanceof Player p) {
            attacker = p;
        }

        if (attacker != null && !attacker.getUniqueId().equals(victim.getUniqueId())) {
            if (!isArrow) {
                lastAttackerByVictim.put(victim.getUniqueId(), new LastHit(attacker.getName(), System.currentTimeMillis(), false));
            }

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
        lastAttackerByVictim.put(victim.getUniqueId(), new LastHit(shooter.getName(), now, true));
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
        String killerName = killer != null ? killer.getName() : null;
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
            LastHit peek = lastAttackerByVictim.get(victim.getUniqueId());
            if ((peek != null && System.currentTimeMillis() - peek.timestampMs() <= KILL_CREDIT_WINDOW_MS)
                    || tracker.isMatchInProgress()) {
                recordDeathOnce(victim, null);
            }
        }
    }

    private void recordDeathOnce(Player victim, String explicitKillerName) {
        long now = System.currentTimeMillis();
        Long lastDeath = recentDeaths.get(victim.getUniqueId());
        if (lastDeath != null && (now - lastDeath) < DEATH_DEDUP_WINDOW_MS) {
            return;
        }
        recentDeaths.put(victim.getUniqueId(), now);

        LastHit lastHit = lastAttackerByVictim.remove(victim.getUniqueId());
        boolean recentValid = lastHit != null && (now - lastHit.timestampMs()) <= KILL_CREDIT_WINDOW_MS;

        String killerName = explicitKillerName;
        if (killerName == null && recentValid) {
            killerName = lastHit.attackerMcid();
        }

        // キルを取った最後の一撃が直前に矢ヒットとしてカウントされていた場合、ヒット側を1戻してキルと分離する
        if (killerName != null && recentValid && lastHit.countedAsArrowHit()
                && killerName.equalsIgnoreCase(lastHit.attackerMcid())) {
            tracker.decrementFallbackHit(killerName);
        }

        tracker.recordFallbackDeath(victim.getName(), killerName);
    }
}
