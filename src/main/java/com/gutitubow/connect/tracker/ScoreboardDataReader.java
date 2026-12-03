package com.gutitubow.connect.tracker;

import com.gutitubow.connect.config.PluginConfig;
import org.bukkit.Bukkit;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Score;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.ScoreboardManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Gutitubowプラグインがメインスコアボードに書き込んでいるスコアを読み取るリーダー
 */
public class ScoreboardDataReader {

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
     * メインスレッドから呼び出し、設定されたObjectiveのスコアを一括読み取りする
     */
    public Snapshot readSnapshot(PluginConfig config) {
        if (!config.isScoreboardSourceEnabled()) {
            return Snapshot.empty();
        }
        ScoreboardManager manager = Bukkit.getScoreboardManager();
        if (manager == null) {
            return Snapshot.empty();
        }
        Scoreboard main = manager.getMainScoreboard();
        Map<String, Integer> hits = readObjectiveScores(main, config.getHitsObjective());
        Map<String, Integer> kills = readObjectiveScores(main, config.getKillsObjective());
        Map<String, Integer> ranks = readObjectiveScores(main, config.getRankObjective());
        return new Snapshot(hits, kills, ranks);
    }

    private Map<String, Integer> readObjectiveScores(Scoreboard board, String objectiveNamesCsv) {
        if (objectiveNamesCsv == null || objectiveNamesCsv.isBlank()) {
            return Collections.emptyMap();
        }
        Objective obj = findObjectiveCaseInsensitive(board, objectiveNamesCsv);
        if (obj == null) {
            return Collections.emptyMap();
        }
        Map<String, Integer> scores = new HashMap<>();
        for (String entry : board.getEntries()) {
            Score score = obj.getScore(entry);
            if (score.isScoreSet()) {
                scores.put(entry, score.getScore());
            }
        }
        return scores;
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
            }
        }
        return null;
    }

    /**
     * /gbconnect dump-sb 用: サーバー上の全Objectiveとエントリー一覧を文字列化
     */
    public List<String> dumpAllObjectives() {
        List<String> lines = new ArrayList<>();
        ScoreboardManager manager = Bukkit.getScoreboardManager();
        if (manager == null) {
            lines.add("ScoreboardManager が取得できませんでした。");
            return lines;
        }
        Scoreboard main = manager.getMainScoreboard();
        Set<Objective> objectives = main.getObjectives();
        if (objectives.isEmpty()) {
            lines.add("メインスコアボードに Objective は存在しません。");
            return lines;
        }
        for (Objective obj : objectives) {
            String slot = obj.getDisplaySlot() != null ? obj.getDisplaySlot().name() : "NONE";
            lines.add("Objective: '" + obj.getName() + "' (slot=" + slot + ")");
            int count = 0;
            for (String entry : main.getEntries()) {
                Score s = obj.getScore(entry);
                if (s.isScoreSet()) {
                    lines.add("  - " + entry + " = " + s.getScore());
                    count++;
                }
            }
            if (count == 0) {
                lines.add("  (スコアなし)");
            }
        }
        return lines;
    }
}
