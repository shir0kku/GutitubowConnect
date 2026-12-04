package com.gutitubow.connect.tracker;

import com.gutitubow.connect.config.PluginConfig;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Score;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.ScoreboardManager;
import org.bukkit.scoreboard.Team;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gutitubowプラグインがメインスコアボードおよび各プレイヤーの個別スコアボード（サイドバー含む）に
 * 書き込んでいる HIT / KILL / RANK を読み取るリーダー
 */
public class ScoreboardDataReader {

    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final Pattern SIDEBAR_HIT_PATTERN = Pattern.compile("(?i)\\b(?:HIT|HITS|ヒット)\\b\\s*[:：\\-]?\\s*(\\d+)");
    private static final Pattern SIDEBAR_KILL_PATTERN = Pattern.compile("(?i)\\b(?:KILL|KILLS|キル)\\b\\s*[:：\\-]?\\s*(\\d+)");

    public record Snapshot(
            Map<String, Integer> hitsByPlayer,
            Map<String, Integer> killsByPlayer,
            Map<String, Integer> rankByPlayer
    ) {
        public static Snapshot empty() {
            return new Snapshot(Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
        }
    }

    /**
     * メインスレッドから呼び出し、メインスコアボード＋各オンラインプレイヤーの個別スコアボードから
     * HIT / KILL / RANK を一括読み取りする
     */
    public Snapshot readSnapshot(PluginConfig config) {
        if (!config.isScoreboardSourceEnabled()) {
            return Snapshot.empty();
        }
        ScoreboardManager manager = Bukkit.getScoreboardManager();
        if (manager == null) {
            return Snapshot.empty();
        }

        Map<String, Integer> hits = new HashMap<>();
        Map<String, Integer> kills = new HashMap<>();
        Map<String, Integer> ranks = new HashMap<>();

        // 1. メインスコアボードの Objective から読み取り
        Scoreboard main = manager.getMainScoreboard();
        mergeObjectiveScores(main, config.getHitsObjective(), hits);
        mergeObjectiveScores(main, config.getKillsObjective(), kills);
        mergeObjectiveScores(main, config.getRankObjective(), ranks);

        // 2. 各オンラインプレイヤーの個別スコアボード（Objective + サイドバー表示行）からも読み取り
        Set<Scoreboard> visitedBoards = new LinkedHashSet<>();
        visitedBoards.add(main);
        for (Player player : Bukkit.getOnlinePlayers()) {
            Scoreboard sb = player.getScoreboard();
            if (visitedBoards.add(sb)) {
                mergeObjectiveScores(sb, config.getHitsObjective(), hits);
                mergeObjectiveScores(sb, config.getKillsObjective(), kills);
                mergeObjectiveScores(sb, config.getRankObjective(), ranks);
            }
            // 個別サイドバーに "HIT: 5" / "KILL: 2" のように文字表示されているケースも読み取り
            parsePlayerSidebarLines(player, sb, hits, kills);
        }

        return new Snapshot(hits, kills, ranks);
    }

    /**
     * ゲーム開始時に全オンラインプレイヤーの HIT / KILL スコアボード値を 0 にリセットする（メインスレッド呼び出し）
     */
    public void resetOnlinePlayerScores(PluginConfig config) {
        if (!config.isScoreboardSourceEnabled()) {
            return;
        }
        ScoreboardManager manager = Bukkit.getScoreboardManager();
        if (manager == null) {
            return;
        }

        Set<Scoreboard> boards = new LinkedHashSet<>();
        boards.add(manager.getMainScoreboard());
        for (Player p : Bukkit.getOnlinePlayers()) {
            boards.add(p.getScoreboard());
        }

        for (Scoreboard board : boards) {
            resetObjectiveForOnlinePlayers(board, config.getHitsObjective());
            resetObjectiveForOnlinePlayers(board, config.getKillsObjective());
        }
    }

    private void resetObjectiveForOnlinePlayers(Scoreboard board, String objectiveNamesCsv) {
        if (objectiveNamesCsv == null || objectiveNamesCsv.isBlank()) {
            return;
        }
        Objective obj = findObjectiveCaseInsensitive(board, objectiveNamesCsv);
        if (obj == null) {
            return;
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            obj.getScore(p.getName()).setScore(0);
        }
    }

    private void mergeObjectiveScores(Scoreboard board, String objectiveNamesCsv, Map<String, Integer> target) {
        if (objectiveNamesCsv == null || objectiveNamesCsv.isBlank()) {
            return;
        }
        Objective obj = findObjectiveCaseInsensitive(board, objectiveNamesCsv);
        if (obj == null) {
            return;
        }
        for (String entry : board.getEntries()) {
            Score score = obj.getScore(entry);
            if (score.isScoreSet()) {
                String cleanEntry = Log4jChatInterceptor.stripColors(entry);
                if (!cleanEntry.isBlank()) {
                    target.merge(cleanEntry, score.getScore(), Math::max);
                }
            }
        }
    }

    private void parsePlayerSidebarLines(Player player, Scoreboard sb, Map<String, Integer> hits, Map<String, Integer> kills) {
        Objective sidebar = sb.getObjective(DisplaySlot.SIDEBAR);
        if (sidebar == null) {
            return;
        }
        for (String entry : sb.getEntries()) {
            Score score = sidebar.getScore(entry);
            if (!score.isScoreSet()) {
                continue;
            }
            String fullLine = resolveSidebarLine(sb, entry);
            Matcher hm = SIDEBAR_HIT_PATTERN.matcher(fullLine);
            if (hm.find()) {
                try {
                    hits.merge(player.getName(), Integer.parseInt(hm.group(1)), Math::max);
                } catch (NumberFormatException ignored) {
                }
            }
            Matcher km = SIDEBAR_KILL_PATTERN.matcher(fullLine);
            if (km.find()) {
                try {
                    kills.merge(player.getName(), Integer.parseInt(km.group(1)), Math::max);
                } catch (NumberFormatException ignored) {
                }
            }
        }
    }

    private String resolveSidebarLine(Scoreboard sb, String entry) {
        Team team = sb.getEntryTeam(entry);
        String raw;
        if (team != null) {
            raw = PLAIN.serialize(team.prefix()) + entry + PLAIN.serialize(team.suffix());
        } else {
            raw = entry;
        }
        return Log4jChatInterceptor.stripColors(raw);
    }

    private Objective findObjectiveCaseInsensitive(Scoreboard board, String candidatesCsv) {
        String[] candidates = candidatesCsv.split(",");
        for (String raw : candidates) {
            String candidate = raw.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            Objective exact = board.getObjective(candidate);
            if (exact != null) {
                return exact;
            }
            for (Objective obj : board.getObjectives()) {
                if (obj.getName().equalsIgnoreCase(candidate)) {
                    return obj;
                }
                String display = Log4jChatInterceptor.stripColors(PLAIN.serialize(obj.displayName()));
                if (display.equalsIgnoreCase(candidate)) {
                    return obj;
                }
            }
        }
        return null;
    }

    /**
     * /gbconnect dump-sb 用: メインスコアボード＋オンラインプレイヤーの個別スコアボードをすべて表示
     */
    public List<String> dumpAllObjectives() {
        List<String> lines = new ArrayList<>();
        ScoreboardManager manager = Bukkit.getScoreboardManager();
        if (manager == null) {
            lines.add("ScoreboardManager が取得できませんでした。");
            return lines;
        }
        Scoreboard main = manager.getMainScoreboard();
        lines.add("[MainScoreboard]");
        dumpScoreboard(main, lines);

        for (Player p : Bukkit.getOnlinePlayers()) {
            Scoreboard psb = p.getScoreboard();
            if (psb != main) {
                lines.add("[PlayerScoreboard: " + p.getName() + "]");
                dumpScoreboard(psb, lines);
            }
        }
        return lines;
    }

    private void dumpScoreboard(Scoreboard board, List<String> lines) {
        Set<Objective> objectives = board.getObjectives();
        if (objectives.isEmpty()) {
            lines.add("  (Objective なし)");
            return;
        }
        for (Objective obj : objectives) {
            String slot = obj.getDisplaySlot() != null ? obj.getDisplaySlot().name() : "NONE";
            String display = Log4jChatInterceptor.stripColors(PLAIN.serialize(obj.displayName()));
            lines.add("  Objective: '" + obj.getName() + "' display='" + display + "' (slot=" + slot + ")");
            int count = 0;
            for (String entry : board.getEntries()) {
                Score s = obj.getScore(entry);
                if (s.isScoreSet()) {
                    String resolved = resolveSidebarLine(board, entry);
                    lines.add("    - " + resolved + " = " + s.getScore());
                    count++;
                }
            }
            if (count == 0) {
                lines.add("    (スコアなし)");
            }
        }
    }
}
