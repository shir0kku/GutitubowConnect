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
    void matchesPostGameRankingLines() {
        Pattern withStats = Pattern.compile("(?i)(?<rank>\\d+)(?:位|st|nd|rd|th)?[.:：\\s]+(?<player>[A-Za-z0-9_\\.]+).*?(?:KILL|キル|Kills?)[:：\\s]*(?<kills>\\d+).*?(?:HIT|ヒット|Hits?)[:：\\s]*(?<hits>\\d+)");
        Pattern rankOnly = Pattern.compile("(?i)^\\s*(?:\\[[^\\]]+\\]\\s*)?(?:#)?(?<rank>\\d+)(?:位|st|nd|rd|th|\\.)[:：\\s]+(?<player>[A-Za-z0-9_\\.]+)");

        Matcher m1 = withStats.matcher("1st: Steve (KILL: 4, HIT: 12)");
        assertTrue(m1.find());
        assertEquals("1", m1.group("rank"));
        assertEquals("Steve", m1.group("player"));
        assertEquals("4", m1.group("kills"));
        assertEquals("12", m1.group("hits"));

        Matcher m2 = rankOnly.matcher("2nd Alex");
        assertTrue(m2.find());
        assertEquals("2", m2.group("rank"));
        assertEquals("Alex", m2.group("player"));

        Matcher m3 = rankOnly.matcher("1位: Player_01");
        assertTrue(m3.find());
        assertEquals("1", m3.group("rank"));
        assertEquals("Player_01", m3.group("player"));
    }
}
