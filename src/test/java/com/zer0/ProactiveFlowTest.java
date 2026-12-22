package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.LlmClient;
import com.zer0.agent.ModelSettings;
import com.zer0.agent.RoutingLlmClient;
import com.zer0.slack.ChannelSettings;
import com.zer0.slack.SlackSignature;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.FakeSlackServer;
import com.zer0.support.IdentityData;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Proactive input (Phase 9) end to end through /slack/events with signed simulated events (spec/slack-teammate.md ›
 * "Proactive input"): a stored person's message Zer0 stays silent on is offered to ProactiveReplies; a concrete match
 * becomes exactly one thread reply with the link and a PROACTIVE turn (cost 0, spend in background_spend). Opinions,
 * quiet threads, quiet or Off channels, unlinked authors, addressed messages and a second candidate in the same thread
 * get nothing unasked. Small writes that return a Linear link are watched in their thread. The scripted model sits
 * behind the real RoutingLlmClient, so the runtime default model (/admin/models) is what the background calls use.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(ProactiveFlowTest.Scripted.class)
class ProactiveFlowTest {

    static final String SECRET = "test-signing-secret";
    static final String ISSUE_URL = "https://linear.app/smalltech/issue/ENG-42/login-fails-on-mobile-safari";
    static final String REPLY = "This looks like <" + ISSUE_URL + "|ENG-42 Login fails on mobile Safari> "
            + "(In Progress, Ravi).";
    static final String CREATED_URL = "https://linear.app/smalltech/issue/ENG-77/fix-login";
    static final String ASHA = "UASHA";
    static final String RAVI = "URAVI";
    static final FakeSlackServer slack;
    static final FakeMcpServer tools0;
    private static final AtomicInteger IDS = new AtomicInteger();

    static {
        try {
            slack = new FakeSlackServer();
            tools0 = new FakeMcpServer();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        slack.close();
        tools0.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.slack.signing-secret", () -> SECRET);
        registry.add("zer0.slack.bot-token", () -> "xoxb-test");
        registry.add("zer0.slack.api-base", slack::apiBase);
        registry.add("zer0.model.anthropic-api-key", () -> "unused-by-the-scripted-model");
        registry.add("zer0.mcp.servers", () -> "tools0=" + tools0.url());
        registry.add("ZER0_MCP_TOKEN_TOOLS0", () -> "t0-mcp-test");
    }

    /**
     * A scripted model behind the real {@link RoutingLlmClient} (so the model of each call comes from ModelSettings):
     * consider_message says look_up for the login bug and none otherwise; the read-only run searches tools0 and
     * answers with the issue's link; an answer to a "file a bug" request creates a Linear issue (a small write); any
     * other answer is one line. Every call's model is recorded.
     */
    @TestConfiguration
    static class Scripted {
        static final List<String> considered = new CopyOnWriteArrayList<>();
        static final List<String> considerModels = new CopyOnWriteArrayList<>();
        static final List<String> sessionModels = new CopyOnWriteArrayList<>();
        static final List<String> lookUps = new CopyOnWriteArrayList<>();

        static void reset() {
            considered.clear();
            considerModels.clear();
            sessionModels.clear();
            lookUps.clear();
        }

        @Bean
        @Primary
        LlmClient routedScriptedModel(ModelSettings settings) {
            LlmClient scripted = new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    AtomicInteger n = new AtomicInteger();
                    String[] first = {""};
                    return new LlmSession() {
                        @Override
                        public LlmTurn send(String userText) {
                            first[0] = userText;
                            n.incrementAndGet();
                            if (userText.contains("to teammates, not to you")) {
                                lookUps.add(userText);
                                return call("tools0__search_docs", Map.of("query", "login bug mobile"));
                            }
                            if (userText.contains("file a bug")) {
                                return call("tools0__linear_create_issue",
                                        Map.of("title", "Fix login", "team", "ENG"));
                            }
                            return text("Here is the short answer.");
                        }

                        @Override
                        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                            n.incrementAndGet();
                            return first[0].contains("to teammates, not to you") ? text(REPLY) : text("Filed it.");
                        }

                        @Override
                        public void useModel(String model) {
                            sessionModels.add(model);
                        }
                    };
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    return oneShot(null, systemPrompt, userText, tool);
                }

                @Override
                public LlmTurn oneShot(String model, String systemPrompt, String userText, ToolSpec tool) {
                    return switch (tool.name()) {
                        case "classify_message" -> tool(tool.name(), Map.of("action", "silent", "reason", "scripted"));
                        case "consider_message" -> {
                            considered.add(userText);
                            considerModels.add(String.valueOf(model));
                            String last = userText.substring(userText.lastIndexOf(":\n") + 2);
                            yield last.contains("login bug")
                                    ? tool(tool.name(), Map.of("action", "look_up", "kind", "existing_item", "query",
                                            "login bug mobile"))
                                    : tool(tool.name(), Map.of("action", "none", "kind", "existing_item", "query", ""));
                        }
                        default -> tool(tool.name(), Map.of("is_correction", false, "correction", ""));
                    };
                }
            };
            return new RoutingLlmClient(scripted, settings::current);
        }

        static LlmClient.LlmTurn call(String name, Map<String, Object> input) {
            return new LlmClient.LlmTurn(LlmClient.StopReason.TOOL_USE, "",
                    List.of(new LlmClient.ToolCall("c" + IDS.incrementAndGet(), name, input)), 40, 8, "tool_use");
        }

        static LlmClient.LlmTurn tool(String name, Map<String, Object> input) {
            return new LlmClient.LlmTurn(LlmClient.StopReason.TOOL_USE, "",
                    List.of(new LlmClient.ToolCall("k" + IDS.incrementAndGet(), name, input)), 30, 6, "tool_use");
        }

        static LlmClient.LlmTurn text(String text) {
            return new LlmClient.LlmTurn(LlmClient.StopReason.END_TURN, text, List.of(), 50, 12, "end_turn");
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ChannelSettings channels;

    @Autowired
    ModelSettings models;

    /** A fresh channel per test: the per-channel limits (3 a day, 2 h apart) never carry over between tests. */
    String channel;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE feedback, turn, conversation, channel_setting, quiet_thread, slack_message, channel_brief, "
                + "background_spend, tracked_item, app_setting RESTART IDENTITY CASCADE").update();
        models.refresh();
        IdentityData.reset(jdbc);
        slack.reset();
        slack.names.clear();
        slack.names.put(ASHA, "Asha");
        slack.names.put(RAVI, "Ravi");
        slack.emails.put(ASHA, "asha@smalltech.in");
        slack.emails.put(RAVI, "ravi@smalltech.in");
        tools0.calls.clear();
        tools0.results = ProactiveFlowTest::world;
        Scripted.reset();
        channel = "CPRO" + IDS.incrementAndGet();
        // Roles decide (smalltech has an owner); Asha is linked with editor on tools0. Ravi is not linked.
        String boss = IdentityData.user(jdbc, "boss@smalltech.in");
        IdentityData.member(jdbc, "smalltech", boss, "owner");
        jdbc.sql("UPDATE tenant SET had_owner = true WHERE slug = 'smalltech'").update();
        String asha = IdentityData.user(jdbc, "asha@smalltech.in");
        IdentityData.member(jdbc, "smalltech", asha, "member");
        IdentityData.role(jdbc, "smalltech", asha, "tools0", "editor");
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech') ON CONFLICT DO NOTHING")
                .update();
        jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES ('T1', ?, ?)").param(ASHA)
                .param(asha).update();
    }

    /** tools0: search finds the Linear issue about the login bug; a created issue gets a Linear link. */
    static JsonObject world(FakeMcpServer.Call call) {
        return switch (call.tool()) {
            case "search_docs" -> FakeMcpServer.result(JsonParser.parseString("""
                    {"hits":[{"document_id":42,"title":"ENG-42 Login fails on mobile Safari","source":"linear",
                     "url":"%s","snippet":"state: In Progress, assignee: Ravi"}],"total":1,"truncated":false}"""
                    .formatted(ISSUE_URL)).getAsJsonObject(), false);
            case "linear_create_issue" -> FakeMcpServer.result(JsonParser.parseString("""
                    {"created":true,"identifier":"ENG-77","url":"%s","team":"Engineering","title":"Fix login"}"""
                    .formatted(CREATED_URL)).getAsJsonObject(), false);
            default -> FakeMcpServer.docsAnswer(call);
        };
    }

    // ---------------------------------------------------------------- happy path

    @Test
    void theLoginBugInAThreadGetsExactlyOneReplyWithTheLinkAndAProactiveTurn() throws Exception {
        String root = ts();
        event(message(channel, RAVI, root, null, "anyone else seeing sign-in failures on iPhone?"));
        String msg = ts();
        event(message(channel, ASHA, msg, root, "the login bug is back on mobile, same as last week"));

        var posts = slack.calls("chat.postMessage");
        assertThat(posts).hasSize(1);
        JsonObject body = posts.get(0).body();
        assertThat(body.get("channel").getAsString()).isEqualTo(channel);
        assertThat(body.get("thread_ts").getAsString()).as("a thread reply, never top level").isEqualTo(root);
        assertThat(body.get("text").getAsString()).contains(ISSUE_URL).isEqualTo(REPLY);

        var turn = jdbc.sql("""
                SELECT t.outcome, t.slack_user_id, t.question, t.reply, t.reply_ts, t.cost_usd, t.input_tokens,
                       c.channel_id, c.thread_ts
                FROM turn t JOIN conversation c ON c.id = t.conversation_id""").query().singleRow();
        assertThat(turn.get("outcome")).isEqualTo("PROACTIVE");
        assertThat(turn.get("slack_user_id")).isEqualTo(ASHA);
        assertThat(turn.get("question")).isEqualTo("the login bug is back on mobile, same as last week");
        assertThat(turn.get("reply")).isEqualTo(REPLY);
        assertThat(turn.get("reply_ts")).as("where the reply was posted").isNotNull();
        assertThat(((java.math.BigDecimal) turn.get("cost_usd")).signum()).as("cost 0: spend is background").isZero();
        assertThat(turn.get("input_tokens")).isEqualTo(0L);
        assertThat(turn.get("channel_id")).isEqualTo(channel);
        assertThat(turn.get("thread_ts")).isEqualTo(root);

        // The model spend is in background_spend (consider + look-up), not in the answering budget.
        var spend = jdbc.sql("SELECT kind, channel_id, model FROM background_spend ORDER BY id").query().listOfRows();
        assertThat(spend).hasSize(2).allSatisfy(r -> {
            assertThat(r.get("kind")).isEqualTo("proactive");
            assertThat(r.get("channel_id")).isEqualTo(channel);
        });
        // The consider check saw the brief-less memory with the thread's earlier line, read as Asha.
        assertThat(Scripted.considered).hasSize(1);
        assertThat(Scripted.considered.get(0)).contains("sign-in failures on iPhone").contains("New message from Asha");
        assertThat(tools0.calls).anySatisfy(c -> {
            assertThat(c.tool()).isEqualTo("search_docs");
            assertThat(c.identity()).as("read as the linked author").isNotBlank();
        });
    }

    @Test
    void aTopLevelMessageGetsItsReplyInItsOwnThread() throws Exception {
        String msg = ts();
        event(message(channel, ASHA, msg, null, "the login bug is back on mobile since this morning"));

        var posts = slack.calls("chat.postMessage");
        assertThat(posts).hasSize(1);
        assertThat(posts.get(0).body().get("thread_ts").getAsString()).isEqualTo(msg);
        assertThat(outcomes()).containsExactly("PROACTIVE");
    }

    @Test
    void theBackgroundCallsUseTheRuntimeDefaultModel() throws Exception {
        models.update(Map.of(ModelSettings.KEY_DEFAULT, ModelSettings.SONNET), "test");

        event(message(channel, ASHA, ts(), null, "the login bug is back on mobile since this morning"));

        assertThat(Scripted.considerModels).containsExactly(ModelSettings.SONNET);
        assertThat(Scripted.sessionModels).containsExactly(ModelSettings.SONNET);
        assertThat(jdbc.sql("SELECT DISTINCT model FROM background_spend").query(String.class).list())
                .containsExactly(ModelSettings.SONNET);
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
    }

    // ---------------------------------------------------------------- nothing unasked

    @Test
    void anOpinionGetsNothing() throws Exception {
        String root = ts();
        // No concrete hook: the prefilter stops it before any model call.
        event(message(channel, ASHA, root, null, "I think we should redesign the homepage"));
        // A hook word, but the check finds nothing to look up.
        event(message(channel, ASHA, ts(), root, "I think we should redesign the homepage before the launch next week"));

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(Scripted.considered).hasSize(1);
        assertThat(Scripted.lookUps).isEmpty();
        assertThat(outcomes()).isEmpty();
    }

    @Test
    void aQuietThreadGetsNothing() throws Exception {
        String root = ts();
        event(message(channel, RAVI, root, null, "sign-in failures on iPhone again"));
        event(message(channel, RAVI, ts(), root, "Zer0, quiet here"));
        assertThat(slack.calls("chat.postMessage")).hasSize(1); // the acknowledgement
        slack.calls.clear();

        event(message(channel, ASHA, ts(), root, "the login bug is back on mobile, same as last week"));

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(Scripted.considered).isEmpty();
        assertThat(outcomes()).doesNotContain("PROACTIVE");
    }

    @Test
    void aQuietOrOffChannelGetsNothing() throws Exception {
        channels.setMode(channel, ChannelSettings.QUIET, "admin");
        event(message(channel, ASHA, ts(), null, "the login bug is back on mobile, same as last week"));
        String off = channel + "OFF";
        channels.setMode(off, ChannelSettings.OFF, "admin");
        event(message(off, ASHA, ts(), null, "the login bug is back on mobile, same as last week"));

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(Scripted.considered).isEmpty();
        assertThat(outcomes()).isEmpty();
    }

    @Test
    void anAddressedMessageGetsTheNormalReplyNotAnUnaskedOne() throws Exception {
        String root = ts();
        event(message(channel, ASHA, root, null, "Zer0, is the login bug back on mobile?"));

        assertThat(Scripted.considered).as("an addressed message is answered, not considered").isEmpty();
        assertThat(outcomes()).containsExactly("REPLIED");
        var updates = slack.calls("chat.update");
        assertThat(updates.get(updates.size() - 1).body().toString()).contains("Here is the short answer.");
    }

    @Test
    void anUnlinkedAuthorGetsNothing() throws Exception {
        event(message(channel, RAVI, ts(), null, "the login bug is back on mobile, same as last week"));

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(Scripted.considered).as("no model call without a person to read as").isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM background_spend").query(Long.class).single()).isZero();
        assertThat(outcomes()).isEmpty();
    }

    @Test
    void aSecondUnaskedCandidateInTheSameThreadGetsNothing() throws Exception {
        String root = ts();
        event(message(channel, ASHA, root, null, "the login bug is back on mobile since this morning"));
        assertThat(slack.calls("chat.postMessage")).hasSize(1);

        event(message(channel, ASHA, ts(), root, "also the login bug shows a blank screen on Android"));

        assertThat(slack.calls("chat.postMessage")).as("at most one unasked reply per thread").hasSize(1);
        assertThat(Scripted.considered).as("the limit stops it before the model").hasSize(1);
        // Zer0 posted in the thread, so it is in Zer0's reach (SMA-247): judged (silent here) and logged.
        assertThat(outcomes()).containsExactly("PROACTIVE", "SILENT");
    }

    @Test
    void botMessagesAndEditsAreNeverOffered() throws Exception {
        event("{\"type\":\"message\",\"channel\":\"" + channel + "\",\"bot_id\":\"BLINEAR\",\"ts\":\"" + ts()
                + "\",\"text\":\"ENG-42 the login bug is back on mobile was reopened\"}");
        String ts = ts();
        event("{\"type\":\"message\",\"subtype\":\"message_changed\",\"hidden\":true,\"channel\":\"" + channel
                + "\",\"ts\":\"" + ts() + "\",\"message\":{\"type\":\"message\",\"user\":\"" + ASHA + "\",\"ts\":\""
                + ts + "\",\"text\":\"the login bug is back on mobile, same as last week\"}}");

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(Scripted.considered).isEmpty();
    }

    @Test
    void aFailingLookUpNeverBreaksAnythingAndPostsNothing() throws Exception {
        tools0.results = call -> FakeMcpServer.result(JsonParser.parseString("{\"error\":\"down\"}").getAsJsonObject(),
                true);
        event(message(channel, ASHA, ts(), null, "the login bug is back on mobile since this morning"));

        assertThat(slack.calls("chat.postMessage")).as("no link from a tool: no reply").isEmpty();
        assertThat(outcomes()).isEmpty();

        // The next addressed message is answered as usual.
        event(message(channel, ASHA, ts(), null, "Zer0, what is the refund window?"));
        assertThat(outcomes()).containsExactly("REPLIED");
    }

    // ---------------------------------------------------------------- tracking what Zer0 creates

    @Test
    void aSmallWriteInAThreadIsTrackedWithTheThreadAndTheAsker() throws Exception {
        String root = ts();
        event(message(channel, ASHA, root, null, "Zer0, file a bug: login fails on mobile"));

        var item = jdbc.sql("SELECT kind, ref, channel_id, thread_ts, owner_slack_id, state->>'url' AS url "
                + "FROM tracked_item").query().singleRow();
        assertThat(item.get("kind")).isEqualTo("linear");
        assertThat(item.get("ref")).isEqualTo("ENG-77");
        assertThat(item.get("channel_id")).isEqualTo(channel);
        assertThat(item.get("thread_ts")).isEqualTo(root);
        assertThat(item.get("owner_slack_id")).isEqualTo(ASHA);
        assertThat(item.get("url")).isEqualTo(CREATED_URL);
        assertThat(outcomes()).containsExactly("REPLIED");
    }

    @Test
    void aSmallWriteInADmIsNotTracked() throws Exception {
        String dm = "D" + channel;
        event("{\"type\":\"message\",\"channel_type\":\"im\",\"channel\":\"" + dm + "\",\"user\":\"" + ASHA
                + "\",\"ts\":\"" + ts() + "\",\"text\":\"file a bug: login fails on mobile\"}");

        assertThat(outcomes()).containsExactly("REPLIED");
        assertThat(jdbc.sql("SELECT count(*) FROM tracked_item").query(Long.class).single()).isZero();
        assertThat(Scripted.considered).as("DMs are never considered").isEmpty();
    }

    // ---------------------------------------------------------------- helpers

    private List<String> outcomes() {
        return jdbc.sql("SELECT outcome FROM turn ORDER BY id").query(String.class).list();
    }

    private static String ts() {
        return Instant.now().getEpochSecond() + "." + String.format("%06d", IDS.incrementAndGet());
    }

    private void event(String event) throws Exception {
        String body = "{\"type\":\"event_callback\",\"team_id\":\"T1\",\"event_id\":\"EvPro" + IDS.incrementAndGet()
                + "\",\"event\":" + event + "}";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        mvc.perform(post("/slack/events").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header(SlackSignature.TIMESTAMP_HEADER, ts)
                        .header(SlackSignature.SIGNATURE_HEADER,
                                SlackSignature.sign(SECRET, ts, body.getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isOk());
    }

    private static String message(String channel, String user, String ts, String threadTs, String text) {
        return "{\"type\":\"message\",\"channel_type\":\"channel\",\"channel\":\"" + channel + "\",\"user\":\"" + user
                + "\",\"ts\":\"" + ts + "\"" + (threadTs == null ? "" : ",\"thread_ts\":\"" + threadTs + "\"")
                + ",\"text\":\"" + text + "\"}";
    }
}
