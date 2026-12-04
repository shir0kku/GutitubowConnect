package com.gutitubow.connect.tracker;

import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatchParsingTest {

    @Test
    void matchesGameSet() {
        Pattern end = Pattern.compile("(?i)(Game\\s*Set!?|試合終了|ゲーム終了|Game\\s*Over!?|Game\\s*End!?)");
        assertTrue(end.matcher("Game Set!").find());
        assertTrue(end.matcher("[Gutitubow] Game Set!").find());
        assertTrue(end.matcher("GAME SET").find());
    }

    @Test
    void matchesRealGutitubowResultLines() {
        String raw = """
                [System] [CHAT] 1st. wao0032 [風船] - 2Kill, 21Hit
                2nd. kinako_yukii [登攀] - 2Kill, 10Hit
                3rd. rai_teru_ [強靭] - 2Kill, 29Hit
                4th. Hachi00008 [魔眼] - 1Kill, 17Hit
                5th. BE_offsan1814 [抹消] - 0Kill, 3Hit
                6th. pokkydaooo [転移] - 0Kill, 6Hit
                7th. darumadamon [鉤縄] - 1Kill, 3Hit
                8th. Rei3154 [狙撃] - 1Kill, 13Hit
                9th. imomodazo [変化] - 0Kill, 1Hit
                10th. BE_SubduedBoot17 [大盾] - 0Kill, 3Hit
                11th. Shir0kku_ [探知] - 0Kill, 3Hit
                12th. _7ntsk [分身] - 0Kill, 0Hit
                """;

        String[] lines = raw.trim().split("\\r?\\n");
        assertEquals(12, lines.length);

        int[] expectedKills = {2, 2, 2, 1, 0, 0, 1, 1, 0, 0, 0, 0};
        int[] expectedHits = {21, 10, 29, 17, 3, 6, 3, 13, 1, 3, 3, 0};
        String[] expectedPlayers = {
                "wao0032", "kinako_yukii", "rai_teru_", "Hachi00008",
                "BE_offsan1814", "pokkydaooo", "darumadamon", "Rei3154",
                "imomodazo", "BE_SubduedBoot17", "Shir0kku_", "_7ntsk"
        };

        for (int i = 0; i < lines.length; i++) {
            Matcher m = MatchTracker.BUILTIN_GUTITUBOW_RESULT_PATTERN.matcher(lines[i]);
            assertTrue(m.find(), "Failed to match line: " + lines[i]);
            assertEquals(String.valueOf(i + 1), m.group("rank"));
            assertEquals(expectedPlayers[i], m.group("player"));
            assertEquals(String.valueOf(expectedKills[i]), m.group("kills"));
            assertEquals(String.valueOf(expectedHits[i]), m.group("hits"));
        }
    }
}
