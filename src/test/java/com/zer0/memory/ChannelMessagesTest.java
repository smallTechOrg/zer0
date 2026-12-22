package com.zer0.memory;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.memory.ChannelMessages.Message;
import com.zer0.memory.ChannelMessages.Stored;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * Stored channel messages (SMA-191 Phase 8 `store` slice): every human and bot message of a channel is stored, bot
 * and system messages are marked noise, edits are applied, deletes remove, DMs are never stored, reads skip noise,
 * the retention purge deletes only old messages. Real Postgres (zer0_test).
 */
@SpringBootTest
@ActiveProfiles("test")
class ChannelMessagesTest {

    /** 2026-12-10 12:00 UTC. */
    static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");

    @Autowired
    JdbcClient jdbc;

    ChannelMessages messages;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE slack_message").update();
        messages = new ChannelMessages(jdbc, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    static String ts(Instant at, int n) {
        return at.getEpochSecond() + "." + String.format("%06d", n);
    }

    static Message human(String channel, String ts, String threadTs, String user, String text) {
        return new Message(channel, ts, threadTs, user, null, null, text);
    }

    @Test
    void storesHumanAndBotMessagesAndMarksBotAndSystemMessagesAsNoise() {
        String t1 = ts(NOW.minusSeconds(300), 1);
        assertThat(messages.store(human("C1", t1, null, "USAI", "Can we ship the pricing page Friday?"))).isTrue();
        assertThat(messages.store(new Message("C1", ts(NOW.minusSeconds(200), 2), null, null, "BTRELLO", "bot_message",
                "Trello: card \"Logo\" moved to Done"))).isTrue();
        assertThat(messages.store(new Message("C1", ts(NOW.minusSeconds(100), 3), null, "UVAR", null, "channel_join",
                "<@UVAR> has joined the channel"))).isTrue();
        assertThat(messages.store(new Message("C1", ts(NOW.minusSeconds(50), 4), t1, "UVAR", null, "thread_broadcast",
                "yes, Friday works"))).isTrue();

        Stored first = messages.get("C1", t1).orElseThrow();
        assertThat(first.noise()).isFalse();
        assertThat(first.threadTs()).isNull();
        assertThat(first.createdAt().toInstant()).isEqualTo(Instant.ofEpochSecond(NOW.minusSeconds(300).getEpochSecond(), 1000));
        assertThat(messages.get("C1", ts(NOW.minusSeconds(200), 2)).orElseThrow().noise()).isTrue();
        assertThat(messages.get("C1", ts(NOW.minusSeconds(100), 3)).orElseThrow().noise()).isTrue();
        assertThat(messages.get("C1", ts(NOW.minusSeconds(50), 4)).orElseThrow().noise()).isFalse();
        assertThat(jdbc.sql("SELECT count(*) FROM slack_message").query(Long.class).single()).isEqualTo(4);

        // Only the non-noise messages are read for context.
        assertThat(messages.recentChannelLines("C1", 10)).hasSize(2)
                .noneMatch(l -> l.contains("Trello")).noneMatch(l -> l.contains("joined"));
        assertThat(messages.recentChannelLines("C1", 10).getFirst())
                .isEqualTo("[2026-12-10 11:55 UTC] <@USAI>: Can we ship the pricing page Friday?");
    }

    @Test
    void theFirstCopyWinsAndDmsOrBadTimestampsAreRefused() {
        String t = ts(NOW, 7);
        assertThat(messages.store(human("C1", t, null, "USAI", "first"))).isTrue();
        // Slack's second copy of an @mention, or a re-read at a rejoin, changes nothing.
        assertThat(messages.store(human("C1", t, null, "USAI", "second"))).isFalse();
        assertThat(messages.get("C1", t).orElseThrow().text()).isEqualTo("first");

        // Never DMs: neither a DM with Zer0 nor (never seen) one between people.
        assertThat(messages.store(human("D123", t, null, "USAI", "private"))).isFalse();
        assertThat(messages.store(human("C1", "not-a-ts", null, "USAI", "x"))).isFalse();
        assertThat(messages.store(human("C1", "-5.0", null, "USAI", "x"))).isFalse();
        assertThat(messages.store(human(null, t, null, "USAI", "x"))).isFalse();
        assertThat(messages.store(null)).isFalse();
        assertThat(messages.edit("D123", t, "x")).isFalse();
        assertThat(jdbc.sql("SELECT count(*) FROM slack_message").query(Long.class).single()).isEqualTo(1);

        // A thread_ts equal to the ts (a thread parent) is stored as a top-level message; huge texts are cut.
        String parent = ts(NOW, 8);
        messages.store(human("C1", parent, parent, "USAI", "x".repeat(10_000)));
        Stored p = messages.get("C1", parent).orElseThrow();
        assertThat(p.threadTs()).isNull();
        assertThat(p.text()).hasSize(ChannelMessages.MAX_TEXT + 1);
    }

    @Test
    void editsAreAppliedAndDeletesRemoveTheMessage() {
        String t = ts(NOW.minusSeconds(60), 1);
        messages.store(human("C1", t, null, "USAI", "launch on Fridya"));
        assertThat(messages.edit("C1", t, "launch on Friday")).isTrue();
        Stored edited = messages.get("C1", t).orElseThrow();
        assertThat(edited.text()).isEqualTo("launch on Friday");
        assertThat(edited.editedAt().toInstant()).isEqualTo(NOW);
        assertThat(messages.edit("C1", "1.000001", "unknown")).isFalse();

        assertThat(messages.delete("C1", t)).isTrue();
        assertThat(messages.get("C1", t)).isEmpty();
        assertThat(messages.delete("C1", t)).isFalse();
        assertThat(messages.delete(null, t)).isFalse();
    }

    @Test
    void threadLinesAreTheNewestNonNoiseMessagesOfThatThreadOldestFirst() {
        String parent = ts(NOW.minusSeconds(1000), 0);
        messages.store(human("C1", parent, null, "USAI", "Plan for the launch?"));
        for (int i = 1; i <= 25; i++) {
            messages.store(human("C1", ts(NOW.minusSeconds(1000 - i * 10L), i), parent, i % 2 == 0 ? "UVAR" : "URAVI",
                    "reply " + i));
        }
        messages.store(new Message("C1", ts(NOW.minusSeconds(500), 99), parent, null, "BGITHUB", "bot_message",
                "GitHub: PR #12 merged"));
        messages.store(human("C1", ts(NOW.minusSeconds(400), 1), null, "USAI", "another top-level message"));
        messages.store(human("C2", ts(NOW.minusSeconds(400), 2), parent, "USAI", "same ts in another channel"));

        String current = ts(NOW.minusSeconds(1000 - 250), 25);
        List<String> lines = messages.recentThreadLines("C1", parent, current, 20);
        assertThat(lines).hasSize(20);
        assertThat(lines.getFirst()).endsWith("reply 5");
        assertThat(lines.getLast()).endsWith("reply 24");
        assertThat(lines).noneMatch(l -> l.contains("GitHub") || l.contains("another") || l.contains("same ts"));

        // A short thread: the parent is included.
        assertThat(messages.recentThreadLines("C1", parent, null, 100)).hasSize(26)
                .first().asString().endsWith("Plan for the launch?");
        assertThat(messages.recentThreadLines("C1", "1.000000", null, 20)).isEmpty();
        assertThat(messages.recentThreadLines("C1", null, null, 20)).isEmpty();
        assertThat(messages.recentThreadLines("C1", parent, null, 0)).isEmpty();

        // since(): strictly after the ts, newest kept when there are more.
        assertThat(messages.since("C1", ts(NOW.minusSeconds(1000 - 240), 24), 100)).extracting(Stored::text)
                .containsExactly("reply 25", "another top-level message");
        assertThat(messages.since("C1", null, 3)).extracting(Stored::text)
                .containsExactly("reply 24", "reply 25", "another top-level message");
    }

    @Test
    void purgeDeletesOnlyMessagesOlderThanTheRetentionAndZeroKeepsEverything() {
        messages.store(human("C1", ts(NOW.minus(java.time.Duration.ofDays(40)), 1), null, "USAI", "old"));
        messages.store(human("C1", ts(NOW.minus(java.time.Duration.ofDays(8)), 1), null, "USAI", "last week"));
        messages.store(human("C1", ts(NOW.minus(java.time.Duration.ofDays(1)), 1), null, "USAI", "yesterday"));

        assertThat(messages.purgeOlderThan(0)).isZero();
        assertThat(messages.purgeOlderThan(-3)).isZero();
        assertThat(messages.recentChannel("C1", 10)).hasSize(3);

        assertThat(messages.purgeOlderThan(7)).isEqualTo(2);
        assertThat(messages.recentChannel("C1", 10)).extracting(Stored::text).containsExactly("yesterday");
        assertThat(messages.purgeOlderThan(7)).isZero();
    }

    @Test
    void storedMessagesSurviveARestart() {
        String t = ts(NOW, 1);
        messages.store(human("C1", t, null, "USAI", "remember me"));
        messages.edit("C1", t, "remember me (edited)");
        ChannelMessages afterRestart = new ChannelMessages(jdbc);
        assertThat(afterRestart.recentChannelLines("C1", 5)).singleElement().asString().endsWith("remember me (edited)");
    }

    @Test
    void noiseFilterRules() {
        assertThat(NoiseFilter.isNoise("U1", null, null)).isFalse();
        assertThat(NoiseFilter.isNoise("U1", null, "thread_broadcast")).isFalse();
        assertThat(NoiseFilter.isNoise("U1", null, "file_share")).isFalse();
        assertThat(NoiseFilter.isNoise("U1", "B1", null)).isTrue();
        assertThat(NoiseFilter.isNoise(null, "B1", "bot_message")).isTrue();
        assertThat(NoiseFilter.isNoise("USLACKBOT", null, null)).isTrue();
        assertThat(NoiseFilter.isNoise("U1", null, "channel_topic")).isTrue();
        assertThat(NoiseFilter.isNoise(null, null, null)).isTrue();
        assertThat(ChannelMessages.instantOf("1733822400.500000")).isEqualTo(Instant.ofEpochSecond(1733822400, 500_000_000));
        assertThat(ChannelMessages.instantOf("")).isNull();
    }
}
