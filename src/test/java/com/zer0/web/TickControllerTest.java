package com.zer0.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.LlmClient;
import com.zer0.config.Zer0Properties;
import com.zer0.memory.BackgroundBudget;
import com.zer0.memory.ChannelBriefs;
import com.zer0.memory.ChannelMessages;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@code POST /internal/tick} (SMA-191 Phase 8): the bearer is ZER0_TICK_TOKEN (wrong or missing → 401; empty setting
 * → 404); a tick purges messages older than the retention and refreshes the due briefs within the background budget,
 * and answers with counts; once the background budget is spent no brief is written and the model is not called.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
@Import(TickControllerTest.Model.class)
@TestPropertySource(properties = {"zer0.memory.tick-token=test-tick-token", "zer0.memory.message-retention-days=7",
        "zer0.memory.background-budget-usd=1"})
class TickControllerTest {

    static final String TOKEN = "test-tick-token";

    @TestConfiguration
    static class Model {
        static final AtomicInteger calls = new AtomicInteger();

        @Bean
        @Primary
        LlmClient scriptedBriefModel() {
            return new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    return new LlmSession() {
                        @Override
                        public LlmTurn send(String userText) {
                            return brief();
                        }

                        @Override
                        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                            throw new UnsupportedOperationException();
                        }
                    };
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    throw new UnsupportedOperationException();
                }

                LlmTurn brief() {
                    calls.incrementAndGet();
                    return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("b", "write_brief", Map.of(
                            "purpose", "Ship the launch", "people", List.of(), "topics", List.of(), "open_asks",
                            List.of(), "answer_style", "short", "text", "Purpose: ship the launch."))), 9000, 600,
                            "tool_use", new BigDecimal("0.012"));
                }
            };
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ChannelMessages messages;

    @Autowired
    ChannelBriefs briefs;

    @Autowired
    BackgroundBudget budget;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE slack_message, channel_brief, zer0_reaction, background_spend, nudge_post, tracked_item, "
                + "tracked_scan, channel_roundup RESTART IDENTITY CASCADE").update();
        Model.calls.set(0);
    }

    void store(String channel, Instant at, int n, String text) {
        messages.store(new ChannelMessages.Message(channel, at.getEpochSecond() + "." + String.format("%06d", n), null,
                "USAI", null, null, text));
    }

    JsonObject tick() throws Exception {
        String body = mvc.perform(post("/internal/tick").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonParser.parseString(body).getAsJsonObject();
    }

    @Test
    void aMissingOrWrongBearerIs401AndNothingRuns(CapturedOutput output) throws Exception {
        store("C1", Instant.now().minus(Duration.ofDays(30)), 1, "old");
        mvc.perform(post("/internal/tick")).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/tick").header("Authorization", "Bearer wrong")).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/tick").header("Authorization", TOKEN)).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/tick").header("Authorization", "Basic " + TOKEN))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.sql("SELECT count(*) FROM slack_message").query(Long.class).single()).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain(TOKEN);
    }

    @Test
    void aTickPurgesOldMessagesAndWritesTheDueBriefs() throws Exception {
        Instant now = Instant.now();
        store("C1", now.minus(Duration.ofDays(10)), 1, "ten days old");
        for (int i = 0; i < 30; i++) {
            store("C2", now.minusSeconds(600 - i), i, "launch step " + i);
        }
        store("C3", now.minusSeconds(60), 1, "just one message");

        JsonObject r = tick();
        assertThat(r.get("purged").getAsInt()).isEqualTo(1);
        assertThat(r.get("channelBriefs").getAsInt()).isEqualTo(1);
        assertThat(r.get("dmBriefs").getAsInt()).isZero();
        assertThat(r.get("backgroundBudgetReached").getAsBoolean()).isFalse();
        assertThat(new BigDecimal(r.get("backgroundSpentUsd").getAsString())).isEqualByComparingTo("0.012");
        assertThat(messages.recentChannel("C1", 10)).isEmpty();
        assertThat(briefs.brief("C2").orElseThrow().text()).isEqualTo("Purpose: ship the launch.");
        assertThat(briefs.brief("C3")).isEmpty();
        assertThat(Model.calls.get()).isEqualTo(1);

        // Nothing due: the next tick does nothing.
        JsonObject again = tick();
        assertThat(again.get("purged").getAsInt()).isZero();
        assertThat(again.get("channelBriefs").getAsInt()).isZero();
        assertThat(Model.calls.get()).isEqualTo(1);
    }

    @Test
    void onceTheBackgroundBudgetIsSpentNoBriefIsWritten() throws Exception {
        budget.record(BackgroundBudget.BRIEF, "C0", "claude-haiku-5-5", 1, 1, new BigDecimal("1.00"));
        for (int i = 0; i < 40; i++) {
            store("C2", Instant.now().minusSeconds(600 - i), i, "launch step " + i);
        }
        store("C2", Instant.now().minusSeconds(60), 99, "https://linear.app/smalltech/issue/SMA-12");
        JsonObject r = tick();
        assertThat(r.get("channelBriefs").getAsInt()).isZero();
        assertThat(r.get("backgroundBudgetReached").getAsBoolean()).isTrue();
        assertThat(briefs.brief("C2")).isEmpty();
        assertThat(Model.calls.get()).isZero();
        // Phase 9 steps stop too (background work), so nothing is tracked or nudged.
        assertThat(r.get("proactive").getAsString()).isEqualTo("budget");
        assertThat(jdbc.sql("SELECT count(*) FROM tracked_item").query(Long.class).single()).isZero();
    }

    /** Phase 9: after the purge and briefs, the tick tracks references and asks and reports the proactive steps. */
    @Test
    void aTickTracksReferencesAndReportsTheProactiveSteps() throws Exception {
        store("C5", Instant.now().minusSeconds(60), 1, "bug: https://linear.app/smalltech/issue/SMA-12 and "
                + "https://trello.com/c/Card1234");
        JsonObject r = tick();
        assertThat(r.get("trackedRefs").getAsInt()).isEqualTo(2);
        assertThat(r.get("trackedAsks").getAsInt()).isZero();
        assertThat(r.get("proactive").getAsString()).isIn("done", "outside working hours");
        assertThat(jdbc.sql("SELECT kind || ' ' || ref || ' ' || owner_slack_id FROM tracked_item ORDER BY id")
                .query(String.class).list()).containsExactly("linear SMA-12 USAI", "trello https://trello.com/c/Card1234 USAI");
        // Seen once: the next tick finds nothing new.
        assertThat(tick().get("trackedRefs").getAsInt()).isZero();
    }

    @Autowired
    com.zer0.mcp.AgentRegistry agents;

    @Autowired
    com.zer0.slack.AskerAccess access;

    @Autowired
    com.zer0.slack.SlackApi slackApi;

    @Autowired
    com.zer0.slack.ChannelSettings channelSettings;

    TickController at(Instant now) {
        java.time.Clock clock = java.time.Clock.fixed(now, java.time.ZoneOffset.UTC);
        var items = new com.zer0.proactive.TrackedItems(jdbc, briefs, slackApi, clock);
        var nudges = new com.zer0.proactive.Nudges(jdbc, items, agents, access, slackApi, channelSettings, clock);
        var roundups = new com.zer0.proactive.Roundups(jdbc, items, nudges, slackApi, clock);
        return new TickController(new Zer0Properties(null, null, null, null, null, null, null,
                new Zer0Properties.Memory(0, new BigDecimal("1"), TOKEN)), messages, briefs, budget, items, nudges,
                roundups);
    }

    @Test
    void checksNudgesAndRoundupsRunOnlyInWorkingHoursAndSurviveSlackBeingDown() {
        // A watched item whose last check says it is overdue; Slack is not reachable in this context.
        jdbc.sql("""
                INSERT INTO tracked_item (kind, ref, channel_id, thread_ts, owner_slack_id, state, last_checked)
                VALUES ('linear', 'SMA-13', 'C7', '1765200000.000001', 'USAI',
                        '{"urgent":true,"stale":true,"mention":"USAI","line":"SMA-13 was due 8 Dec"}', now())""")
                .update();
        // Saturday afternoon in Kolkata: tracking only.
        Map<String, Object> weekend = at(Instant.parse("2026-12-12T09:30:00Z")).tick("Bearer " + TOKEN).getBody();
        assertThat(weekend).containsEntry("proactive", "outside working hours").doesNotContainKey("nudges");
        // Wednesday 15:00 in Kolkata: checks, urgent nudges and roundups run; the failed posts are skipped, not errors.
        Map<String, Object> wednesday = at(Instant.parse("2026-12-09T09:30:00Z")).tick("Bearer " + TOKEN).getBody();
        assertThat(wednesday).containsEntry("proactive", "done").containsEntry("nudges", 0)
                .containsEntry("roundups", 0).containsKeys("itemsChecked", "itemsSkipped", "trackedRefs");
        assertThat(jdbc.sql("SELECT count(*) FROM nudge_post").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT nudges FROM tracked_item").query(Integer.class).single()).isZero();
        // The Phase 8 constructor has no watched items.
        assertThat(new TickController(new Zer0Properties(null, null, null, null, null, null, null,
                new Zer0Properties.Memory(0, new BigDecimal("1"), TOKEN)), messages, briefs, budget)
                .tick("Bearer " + TOKEN).getBody()).containsEntry("proactive", "off");
    }

    @Test
    void aTickThatArrivesWhileAnotherRunsIsSkippedAsBusy() throws Exception {
        java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        ChannelBriefs slow = new ChannelBriefs(jdbc, null, messages, budget, null, null, java.time.Clock.systemUTC()) {
            @Override
            public RefreshResult refreshDue() {
                inside.countDown();
                try {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new RefreshResult(0, 0, 0, false);
            }
        };
        TickController controller = new TickController(new Zer0Properties(null, null, null, null, null, null, null,
                new Zer0Properties.Memory(7, new BigDecimal("1"), TOKEN)), messages, slow, budget);
        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> controller.tick("Bearer " + TOKEN));
        try {
            assertThat(inside.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            ResponseEntity<Map<String, Object>> busy = controller.tick("Bearer " + TOKEN);
            assertThat(busy.getStatusCode().value()).isEqualTo(200);
            assertThat(busy.getBody()).isEqualTo(Map.of("skipped", "busy"));
        } finally {
            release.countDown();
        }
        ResponseEntity<Map<String, Object>> done = first.get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(done.getBody()).containsEntry("channelBriefs", 0).doesNotContainKey("skipped");
        // Once the first tick is over the next one runs.
        assertThat(controller.tick("Bearer " + TOKEN).getBody()).doesNotContainKey("skipped");
    }

    @Test
    void anEmptyTickTokenDisablesTheEndpoint() {
        Zer0Properties props = new Zer0Properties(null, null, null, null, null, null, null,
                new Zer0Properties.Memory(0, new BigDecimal("50"), ""));
        TickController controller = new TickController(props, messages, briefs, budget);
        ResponseEntity<Map<String, Object>> any = controller.tick("Bearer ");
        assertThat(any.getStatusCode().value()).isEqualTo(404);
        assertThat(controller.tick(null).getStatusCode().value()).isEqualTo(404);
        // Whitespace only is empty too.
        TickController blank = new TickController(new Zer0Properties(null, null, null, null, null, null, null,
                new Zer0Properties.Memory(0, null, "   ")), messages, briefs, budget);
        assertThat(blank.tick("Bearer    ").getStatusCode().value()).isEqualTo(404);
        // Unset settings take the defaults: forever, $50, disabled.
        Zer0Properties.Memory d = new Zer0Properties(null, null, null, null, null, null, null).memory();
        assertThat(d.retentionDays()).isZero();
        assertThat(d.backgroundBudget()).isEqualByComparingTo("50");
        assertThat(d.tickEnabled()).isFalse();
    }
}
