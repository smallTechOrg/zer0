package com.zer0.memory;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.config.Zer0Properties;
import com.zer0.slack.SlackApi;
import com.zer0.support.FakeSlackServer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * The read-back at a join (SMA-191 Phase 8 `slack-read` slice): the last 30 days of a channel from
 * conversations.history (paged) and the replies of its threads, stored with noise marked; a rejoin stores nothing
 * twice; DMs are never read; a Slack failure stops it without an error. Fake Slack over HTTP, real Postgres.
 */
@SpringBootTest
@ActiveProfiles("test")
class BackfillTest {

    static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    static FakeSlackServer slack;

    @Autowired
    JdbcClient jdbc;

    ChannelMessages messages;
    Backfill backfill;

    @BeforeAll
    static void start() throws Exception {
        slack = new FakeSlackServer();
    }

    @AfterAll
    static void stop() {
        slack.close();
    }

    @BeforeEach
    void reset() {
        slack.reset();
        jdbc.sql("TRUNCATE slack_message").update();
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        messages = new ChannelMessages(jdbc, clock);
        SlackApi api = new SlackApi(new Zer0Properties(null, null,
                new Zer0Properties.Slack("xoxb-test", "secret", 20, slack.apiBase()), null, null, null));
        backfill = new Backfill(api, messages, clock);
    }

    static String daysAgo(double days, int n) {
        return NOW.minus(Duration.ofMinutes((long) (days * 24 * 60))).getEpochSecond() + "." + String.format("%06d", n);
    }

    @Test
    void readsBackTheLast30DaysWithThreadsAndMarksBotNotificationsAsNoise() {
        String parent = daysAgo(3, 1);
        slack.history.put("C1", List.of(
                new SlackApi.HistoryMessage(daysAgo(45, 1), null, "USAI", null, null, "too old", 0),
                new SlackApi.HistoryMessage(daysAgo(20, 1), null, "USAI", null, null, "We own the pricing page", 0),
                new SlackApi.HistoryMessage(daysAgo(10, 1), null, null, "BTRELLO", "bot_message",
                        "Trello: card \"Logo\" moved to Done", 0),
                new SlackApi.HistoryMessage(parent, parent, "UVAR", null, null, "Ravi, can you send the logs?", 2),
                new SlackApi.HistoryMessage(daysAgo(1, 1), null, "URAVI", null, null, "Deploy is green", 0)));
        slack.thread(parent,
                new SlackApi.Message(parent, "UVAR", null, "Ravi, can you send the logs?"),
                new SlackApi.Message(daysAgo(2.5, 1), "URAVI", null, "on it, by Friday"),
                new SlackApi.Message(daysAgo(2.4, 1), null, "BGITHUB", "GitHub: PR #12 merged"));
        slack.historyPageSize = 2;

        Backfill.Result r = backfill.run("C1", "T1");

        assertThat(r.error()).isNull();
        assertThat(r.threads()).isEqualTo(1);
        assertThat(r.stored()).isEqualTo(6);
        // Paged with the cursor, from 30 days back.
        var calls = slack.calls("conversations.history");
        assertThat(calls).hasSize(2);
        assertThat(calls.getFirst().body().get("oldest").getAsString())
                .isEqualTo(NOW.minus(Duration.ofDays(30)).getEpochSecond() + ".000000");
        assertThat(calls.get(1).body().get("cursor").getAsString()).isEqualTo("2");

        assertThat(messages.get("C1", daysAgo(45, 1))).isEmpty();
        assertThat(messages.get("C1", daysAgo(10, 1)).orElseThrow().noise()).isTrue();
        assertThat(messages.get("C1", daysAgo(2.4, 1)).orElseThrow().noise()).isTrue();
        assertThat(messages.get("C1", daysAgo(2.5, 1)).orElseThrow().threadTs()).isEqualTo(parent);
        assertThat(messages.get("C1", parent).orElseThrow().threadTs()).isNull();
        assertThat(messages.recentChannelLines("C1", 50)).extracting(l -> l.substring(l.indexOf(">: ") + 3))
                .containsExactly("We own the pricing page", "Ravi, can you send the logs?", "on it, by Friday",
                        "Deploy is green");
        assertThat(messages.recentThreadLines("C1", parent, null, 20)).hasSize(2);
    }

    @Test
    void aRejoinStoresNothingTwiceAndKeepsEdits() {
        String t = daysAgo(2, 1);
        slack.history.put("C1", List.of(new SlackApi.HistoryMessage(t, null, "USAI", null, null, "draft", 0)));
        assertThat(backfill.run("C1", "T1").stored()).isEqualTo(1);
        messages.edit("C1", t, "final");

        Backfill.Result again = backfill.run("C1", "T1");
        assertThat(again.read()).isEqualTo(1);
        assertThat(again.stored()).isZero();
        assertThat(messages.get("C1", t).orElseThrow().text()).isEqualTo("final");
    }

    @Test
    void aDmIsNeverReadBackAndAnEmptyChannelStoresNothing() {
        assertThat(backfill.run("D42", "T1")).isEqualTo(new Backfill.Result(0, 0, 0, null));
        assertThat(slack.calls).isEmpty();

        assertThat(backfill.run("CEMPTY", "T1")).isEqualTo(new Backfill.Result(0, 0, 0, null));
        assertThat(jdbc.sql("SELECT count(*) FROM slack_message").query(Long.class).single()).isZero();
    }

    @Test
    void aSlackFailureStopsTheReadBackWithoutAnError() {
        slack.errors.put("conversations.history", "not_in_channel");
        Backfill.Result r = backfill.run("C1", "T1");
        assertThat(r.error()).isEqualTo("not_in_channel");
        assertThat(r.stored()).isZero();

        // A failing thread read keeps what was stored before it.
        slack.errors.clear();
        String parent = daysAgo(1, 1);
        slack.history.put("C1", List.of(new SlackApi.HistoryMessage(parent, parent, "USAI", null, null, "parent", 3)));
        slack.errors.put("conversations.replies", "ratelimited");
        Backfill.Result partial = backfill.run("C1", "T1");
        assertThat(partial.error()).isEqualTo("ratelimited");
        assertThat(partial.stored()).isEqualTo(1);
        assertThat(messages.get("C1", parent)).isPresent();
    }
}
