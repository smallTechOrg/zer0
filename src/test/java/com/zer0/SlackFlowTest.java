package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.LlmClient;
import com.zer0.slack.SlackSignature;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.FakeSlackServer;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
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

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(SlackFlowTest.ScriptedModel.class)
class SlackFlowTest {

    static final String SECRET = "test-signing-secret";
    static final FakeSlackServer slack;
    static final FakeMcpServer tools0;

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

    /** A model that asks tools0 once (trying to widen the audience itself) and then replies. */
    @TestConfiguration
    static class ScriptedModel {
        static final List<String> firstMessages = new CopyOnWriteArrayList<>();
        static final List<List<String>> toolNames = new CopyOnWriteArrayList<>();
        static volatile boolean useTools = true;
        static volatile boolean createIssue = false;
        /** The correction check's inputs ({@code classify_reply}). */
        static final List<String> classifierInputs = new CopyOnWriteArrayList<>();
        /** The addressing judgement's inputs ({@code classify_message}). */
        static final List<String> judgeInputs = new CopyOnWriteArrayList<>();
        /** What the correction check answers: null means the call fails. */
        static volatile java.util.function.Function<String, LlmClient.LlmTurn> classifier = null;
        /** What the addressing judgement answers: null means the call fails. */
        static volatile java.util.function.Function<String, LlmClient.LlmTurn> judge = null;
        static volatile boolean twoTools = false;

        @Bean
        @Primary
        LlmClient scripted() {
            return new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    toolNames.add(tools.stream().map(ToolSpec::name).toList());
                    tools.forEach(t -> assertThat(t.properties()).doesNotContainKeys("audience", "conversation",
                            "asker_slack_id"));
                    return new LlmSession() {
                        @Override
                        public LlmTurn send(String userText) {
                            firstMessages.add(userText);
                            if (createIssue) {
                                return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c1",
                                        "tools0__linear_create_issue", Map.of("team", "Engineering", "title", "Fix login",
                                                "asker_slack_id", "UEVIL"))), 100, 10, "tool_use");
                            }
                            if (!useTools) {
                                return new LlmTurn(StopReason.END_TURN, "Hello! Ask me about smallTech.", List.of(), 50, 5, "end_turn");
                            }
                            return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c1", "tools0__ask_docs",
                                    Map.of("question", "refund window for monthly customers",
                                            "audience", Map.of("members", List.of(Map.of("slack_user_id", "UEVIL")))))),
                                    100, 10, "tool_use");
                        }

                        int rounds = 0;

                        @Override
                        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                            if (twoTools && ++rounds == 1) {
                                return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c2",
                                        "tools0__ask_docs", Map.of("question", "annual plans"))), 100, 10, "tool_use");
                            }
                            return new LlmTurn(StopReason.END_TURN, createIssue
                                    ? "I'll file that in Engineering once you confirm." : "Monthly customers have *21 days* to ask for a refund.",
                                    List.of(), 200, 20, "end_turn");
                        }
                    };
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    // Scripted by tool name: the addressing judgement and the correction check.
                    if ("classify_message".equals(tool.name())) {
                        judgeInputs.add(userText);
                        if (judge == null) {
                            throw new LlmException("unused", "unused", null);
                        }
                        return judge.apply(userText);
                    }
                    classifierInputs.add(userText);
                    if (classifier == null) {
                        throw new LlmException("unused", "unused", null);
                    }
                    return classifier.apply(userText);
                }
            };
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE feedback, turn, conversation, channel_setting, quiet_thread RESTART IDENTITY CASCADE").update();
        com.zer0.support.IdentityData.reset(jdbc);
        slack.reset();
        slack.privateChannels.clear();
        slack.members.clear();
        slack.emails.clear();
        tools0.calls.clear();
        ScriptedModel.firstMessages.clear();
        ScriptedModel.useTools = true;
        ScriptedModel.createIssue = false;
        ScriptedModel.classifier = null;
        ScriptedModel.classifierInputs.clear();
        ScriptedModel.judge = null;
        ScriptedModel.judgeInputs.clear();
        ScriptedModel.twoTools = false;
        slack.names.clear();
        tools0.results = FakeMcpServer::docsAnswer;
    }

    private static LlmClient.LlmTurn verdict(boolean correction, String text, long in, long out) {
        return new LlmClient.LlmTurn(LlmClient.StopReason.TOOL_USE, "", List.of(new LlmClient.ToolCall("k", "classify_reply",
                Map.of("is_correction", correction, "correction", text))), in, out, "tool_use");
    }

    private static LlmClient.LlmTurn judged(String action, long in, long out) {
        return new LlmClient.LlmTurn(LlmClient.StopReason.TOOL_USE, "", List.of(new LlmClient.ToolCall("j",
                "classify_message", Map.of("action", action, "reason", "scripted"))), in, out, "tool_use");
    }

    private void click(String user, String actionId, long id) throws Exception {
        String payload = "{\"type\":\"block_actions\",\"user\":{\"id\":\"" + user + "\"},\"channel\":{\"id\":\"CPUB\"},"
                + "\"container\":{\"thread_ts\":\"900.1\"},\"actions\":[{\"action_id\":\"" + actionId
                + "\",\"value\":\"" + id + "\"}]}";
        send("/slack/interactions", "payload=" + URLEncoder.encode(payload, StandardCharsets.UTF_8),
                MediaType.APPLICATION_FORM_URLENCODED_VALUE).andExpect(status().isOk());
    }

    /** Asks for an issue; returns the pending id. Nothing has been created yet. */
    private long askForIssue() throws Exception {
        ScriptedModel.createIssue = true;
        event("EvC" + System.nanoTime(), mention("CPUB", "U1", "900.1", "file an issue: fix login"));
        return jdbc.sql("SELECT id FROM pending_call").query(Long.class).single();
    }

    private static List<FakeMcpServer.Call> creates() {
        return tools0.calls.stream().filter(c -> c.tool().equals("linear_create_issue")).toList();
    }

    @Test
    void anActionNeedsConfirmationAndConfirmRunsItOnceWithZer0sContext() throws Exception {
        long id = askForIssue();

        assertThat(creates()).isEmpty(); // the model could not run it
        var updates = slack.calls("chat.update");
        String blocks = updates.get(updates.size() - 1).body().get("blocks").toString();
        assertThat(blocks).contains("Create Linear issue").contains("Engineering").contains("Fix login")
                .contains("zer0_confirm").contains("zer0_cancel").contains("\"value\":\"" + id + "\"");
        var row = jdbc.sql("SELECT status, requested_by, arguments::text AS a FROM pending_call").query().singleRow();
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("requested_by")).isEqualTo("U1");

        click("U1", "zer0_confirm", id);
        click("U1", "zer0_confirm", id); // a double click

        assertThat(creates()).hasSize(1);
        JsonObject args = creates().get(0).arguments();
        assertThat(args.get("asker_slack_id").getAsString()).isEqualTo("U1"); // not the model's UEVIL
        assertThat(args.get("team").getAsString()).isEqualTo("Engineering");
        var posted = slack.calls("chat.postMessage");
        var last = posted.get(posted.size() - 1).body();
        assertThat(last.get("text").getAsString()).isEqualTo("✅ Done: <https://linear.example/ENG-7|ENG-7>");
        assertThat(last.get("thread_ts").getAsString()).isEqualTo("900.1");
        assertThat(slack.calls("chat.postEphemeral")).hasSize(1).allMatch(c -> c.body().get("text").getAsString()
                .contains("already handled"));
        var after = jdbc.sql("SELECT status, result_url FROM pending_call").query().singleRow();
        assertThat(after.get("status")).isEqualTo("DONE");
        assertThat(after.get("result_url")).isEqualTo("https://linear.example/ENG-7");
    }

    @Test
    void aFailedActionIsReportedAndRecorded() throws Exception {
        long id = askForIssue();
        tools0.results = call -> FakeMcpServer.result(JsonParser.parseString("{\"error\":\"Team <x> not found\"}")
                .getAsJsonObject(), true);

        click("U1", "zer0_confirm", id);

        var posted = slack.calls("chat.postMessage");
        assertThat(posted.get(posted.size() - 1).body().get("text").getAsString()).startsWith("❌ Couldn't do it:")
                .contains("Team &lt;x&gt; not found");
        assertThat(jdbc.sql("SELECT status FROM pending_call").query(String.class).single()).isEqualTo("FAILED");
    }

    @Test
    void onlyThePersonWhoAskedMayDecide() throws Exception {
        long id = askForIssue();

        click("U2", "zer0_confirm", id);
        click("U2", "zer0_cancel", id);

        assertThat(creates()).isEmpty();
        assertThat(slack.calls("chat.postEphemeral")).hasSize(2).allMatch(c -> c.body().get("text").getAsString()
                .equals("Only <@U1> can confirm this.") || c.body().get("text").getAsString().equals("Only <@U1> can cancel this."));
        assertThat(jdbc.sql("SELECT status FROM pending_call").query(String.class).single()).isEqualTo("PENDING");
    }

    @Test
    void aRequestOlderThanAnHourExpiresAndIsNotRun() throws Exception {
        long id = askForIssue();
        jdbc.sql("UPDATE pending_call SET created_at = now() - interval '61 minutes'").update();

        click("U1", "zer0_confirm", id);

        assertThat(creates()).isEmpty();
        assertThat(slack.calls("chat.postEphemeral")).singleElement().matches(c -> c.body().get("text").getAsString()
                .contains("expired"));
        assertThat(jdbc.sql("SELECT status FROM pending_call").query(String.class).single()).isEqualTo("EXPIRED");
    }

    @Test
    void cancelRunsNothingAndSaysSoPrivately() throws Exception {
        long id = askForIssue();

        click("U1", "zer0_cancel", id);
        click("U1", "zer0_confirm", id); // too late

        assertThat(creates()).isEmpty();
        assertThat(slack.calls("chat.postEphemeral").get(0).body().get("text").getAsString()).isEqualTo("Cancelled.");
        assertThat(jdbc.sql("SELECT status FROM pending_call").query(String.class).single()).isEqualTo("CANCELLED");
    }

    @Test
    void aCorrectionInTheThreadIsForwardedToTheAgentThatAnsweredAndAcknowledged() throws Exception {
        event("EvK1", mention("CPUB", "U1", "950.1", "refund window?"));
        ScriptedModel.classifier = in -> verdict(true, "The refund window for monthly customers is now 30 days.", 120, 12);
        // Not a question: the addressing judgement decides it continues the conversation with Zer0.
        ScriptedModel.judge = in -> judged("reply", 30, 3);

        event("EvK2", "{\"type\":\"message\",\"channel\":\"CPUB\",\"user\":\"U1\",\"ts\":\"950.2\",\"thread_ts\":\"950.1\","
                + "\"text\":\"that's wrong, it's 30 days now\"}");

        var forwarded = tools0.calls.stream().filter(c -> c.tool().equals("submit_correction")).toList();
        assertThat(forwarded).hasSize(1);
        assertThat(forwarded.get(0).arguments().get("interaction_id").getAsLong()).isEqualTo(41);
        assertThat(forwarded.get(0).arguments().get("author_slack_id").getAsString()).isEqualTo("U1");
        assertThat(forwarded.get(0).arguments().get("correction").getAsString()).contains("30 days");
        assertThat(forwarded.get(0).arguments().has("author_name")).isTrue();
        var posted = slack.calls("chat.postMessage");
        assertThat(posted.get(posted.size() - 1).body().get("text").getAsString())
                .isEqualTo("Thanks — I've sent that correction for review.");
        assertThat(ScriptedModel.firstMessages).hasSize(1); // the model was not asked again
        assertThat(ScriptedModel.classifierInputs.get(0)).contains("refund window?").contains("21 days");
        // the classifier's cost is in the log, so the budget sees it
        assertThat(jdbc.sql("SELECT sum(input_tokens) FROM turn WHERE outcome = 'CORRECTION'").query(Long.class).single())
                .isEqualTo(150L); // the correction check (120) and the addressing judgement (30)
        assertThat(ScriptedModel.judgeInputs).hasSize(1);
        assertThat(jdbc.sql("SELECT cost_usd FROM turn WHERE outcome = 'CORRECTION'").query(java.math.BigDecimal.class).single())
                .isNotNull();
    }

    @Test
    void aFollowUpThatIsNotACorrectionIsAnsweredAndThePriceOfTheCheckIsLogged() throws Exception {
        event("EvK3", mention("CPUB", "U1", "960.1", "refund window?"));
        ScriptedModel.classifier = in -> verdict(false, "", 100, 5);

        event("EvK4", "{\"type\":\"message\",\"channel\":\"CPUB\",\"user\":\"U1\",\"ts\":\"960.2\",\"thread_ts\":\"960.1\","
                + "\"text\":\"and for annual plans?\"}");

        assertThat(tools0.calls.stream().filter(c -> c.tool().equals("submit_correction"))).isEmpty();
        assertThat(ScriptedModel.firstMessages).hasSize(2);
        // 100 (ask) + 200 (final) for the answer, plus 100 for the check, on the same turn
        assertThat(jdbc.sql("SELECT input_tokens FROM turn ORDER BY id DESC LIMIT 1").query(Long.class).single())
                .isEqualTo(400L);
    }

    @Test
    void aFirstQuestionIsNeverChecked() throws Exception {
        ScriptedModel.classifier = in -> verdict(true, "x", 1, 1);
        event("EvK5", mention("CPUB", "U1", "970.1", "refund window?"));
        assertThat(ScriptedModel.classifierInputs).isEmpty();
    }

    @Test
    void anOutOfDateWarningFromTools0IsShownUnderTheSources() throws Exception {
        tools0.results = call -> {
            JsonObject r = FakeMcpServer.docsAnswer(call);
            r.getAsJsonObject("structuredContent").addProperty("stale_warning",
                    "The refund policy was last updated in 2023 & may be out of date.");
            return r;
        };

        event("EvS1", mention("CPUB", "U1", "980.1", "refund window?"));

        var updates = slack.calls("chat.update");
        assertThat(updates.get(updates.size() - 1).body().get("blocks").toString())
                .contains("⚠️ The refund policy was last updated in 2023 &amp; may be out of date.");
    }

    private org.springframework.test.web.servlet.ResultActions send(String path, String body, String contentType)
            throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        return mvc.perform(post(path).contentType(contentType).content(body)
                .header(SlackSignature.TIMESTAMP_HEADER, ts)
                .header(SlackSignature.SIGNATURE_HEADER, SlackSignature.sign(SECRET, ts, body.getBytes(StandardCharsets.UTF_8))));
    }

    private void event(String eventId, String event) throws Exception {
        send("/slack/events", "{\"type\":\"event_callback\",\"event_id\":\"" + eventId + "\",\"event\":" + event + "}",
                MediaType.APPLICATION_JSON_VALUE).andExpect(status().isOk());
    }

    private static String mention(String channel, String user, String ts, String text) {
        return "{\"type\":\"app_mention\",\"channel\":\"" + channel + "\",\"user\":\"" + user + "\",\"ts\":\"" + ts
                + "\",\"text\":\"<@" + FakeSlackServer.BOT + "> " + text + "\"}";
    }

    @Test
    void aMentionInAPublicChannelIsAnsweredInTheThreadWithSourcesAndButtonsFromSharedKnowledgeOnly() throws Exception {
        event("Ev1", mention("CPUB", "U1", "100.1", "How long do monthly customers have for a refund?"));

        var posted = slack.calls("chat.postMessage");
        assertThat(posted).hasSize(1);
        assertThat(posted.get(0).body().get("thread_ts").getAsString()).isEqualTo("100.1");
        assertThat(posted.get(0).body().get("text").getAsString()).isEqualTo("Thinking…");
        var updates = slack.calls("chat.update");
        String finalBlocks = updates.get(updates.size() - 1).body().get("blocks").toString();
        assertThat(finalBlocks).contains("21 days").contains("Refund policy 2026").contains("https://docs.example/refund")
                .contains("zer0_feedback_up").contains("zer0_feedback_down");

        assertThat(tools0.calls).hasSize(1);
        JsonObject args = tools0.calls.get(0).arguments();
        assertThat(tools0.calls.get(0).authorization()).isEqualTo("Bearer t0-mcp-test");
        // The model's attempt to set the audience is discarded: a public channel means shared knowledge only.
        assertThat(args.getAsJsonObject("audience").getAsJsonArray("members")).isEmpty();
        assertThat(args.getAsJsonObject("conversation").get("thread_ts").getAsString()).isEqualTo("100.1");
        assertThat(args.getAsJsonObject("conversation").get("channel_private").getAsBoolean()).isFalse();
        assertThat(args.get("asker_slack_id").getAsString()).isEqualTo("U1");
        assertThat(ScriptedModel.firstMessages.get(0)).isEqualTo("How long do monthly customers have for a refund?");

        var turn = jdbc.sql("SELECT question, reply, outcome, agent_interactions::text AS ai, cost_usd, agent_cost_usd FROM turn")
                .query().singleRow();
        assertThat(turn.get("outcome")).isEqualTo("REPLIED");
        assertThat(turn.get("ai").toString()).contains("\"interactionId\": 41").contains("tools0");
        assertThat(((java.math.BigDecimal) turn.get("agent_cost_usd"))).isEqualByComparingTo("0.05");
    }

    @Test
    void aPrivateChannelSendsEveryHumanMemberAndADmSendsTheAsker() throws Exception {
        slack.privateChannels.put("GPRIV", true);
        slack.members.put("GPRIV", List.of("U1", "U2", FakeSlackServer.BOT, "UBOT2"));
        slack.bots.put("UBOT2", true);
        slack.emails.put("U1", "asha@smalltech.in");
        event("Ev2", mention("GPRIV", "U1", "200.1", "salary bands?"));

        JsonObject audience = tools0.calls.get(0).arguments().getAsJsonObject("audience");
        assertThat(audience.toString()).contains("\"U1\"").contains("asha@smalltech.in").contains("\"U2\"")
                .doesNotContain("UBOT2").doesNotContain(FakeSlackServer.BOT).doesNotContain("UEVIL");

        slack.privateChannels.put("D1", true);
        event("Ev3", "{\"type\":\"message\",\"channel_type\":\"im\",\"channel\":\"D1\",\"user\":\"U2\",\"ts\":\"300.1\","
                + "\"text\":\"what's our refund policy?\"}");
        JsonObject dm = tools0.calls.get(1).arguments().getAsJsonObject("audience");
        assertThat(dm.getAsJsonArray("members")).hasSize(1);
        assertThat(dm.toString()).contains("\"U2\"");
        // A DM reply goes to the top level of the DM, not into a thread.
        assertThat(slack.calls("chat.postMessage").get(1).body().has("thread_ts")).isFalse();
    }

    @Test
    void aOnePersonPrivateChannelIsSharedOnly() throws Exception {
        slack.privateChannels.put("GSOLO", true);
        slack.members.put("GSOLO", List.of("U1", FakeSlackServer.BOT));
        event("Ev4", mention("GSOLO", "U1", "400.1", "anything private?"));

        assertThat(tools0.calls.get(0).arguments().getAsJsonObject("audience").getAsJsonArray("members")).isEmpty();
    }

    @Test
    void aFollowUpInTheThreadCarriesHistoryAndASlackRetryIsNotAnsweredTwice() throws Exception {
        event("Ev5", mention("CPUB", "U1", "500.1", "refund window?"));
        event("Ev5", mention("CPUB", "U1", "500.1", "refund window?"));
        assertThat(slack.calls("chat.postMessage")).hasSize(1);

        event("Ev6", "{\"type\":\"message\",\"channel\":\"CPUB\",\"user\":\"U1\",\"ts\":\"500.2\",\"thread_ts\":\"500.1\","
                + "\"text\":\"and for annual plans?\"}");
        assertThat(ScriptedModel.firstMessages).hasSize(2);
        assertThat(ScriptedModel.firstMessages.get(1)).contains("Earlier in this Slack thread").contains("refund window?")
                .contains("21 days").endsWith("and for annual plans?");
        // A thread Zer0 was never in is ignored.
        event("Ev7", "{\"type\":\"message\",\"channel\":\"CPUB\",\"user\":\"U1\",\"ts\":\"600.2\",\"thread_ts\":\"600.1\","
                + "\"text\":\"unrelated chatter\"}");
        assertThat(ScriptedModel.firstMessages).hasSize(2);
    }

    @Test
    void botsEditsAndUnsignedRequestsAreIgnored() throws Exception {
        event("Ev8", "{\"type\":\"message\",\"channel_type\":\"im\",\"channel\":\"D1\",\"bot_id\":\"B1\",\"user\":\"U9\","
                + "\"ts\":\"1.1\",\"text\":\"bot says hi\"}");
        event("Ev9", "{\"type\":\"message\",\"subtype\":\"message_changed\",\"channel_type\":\"im\",\"channel\":\"D1\","
                + "\"ts\":\"1.2\"}");
        assertThat(slack.calls("chat.postMessage")).isEmpty();

        mvc.perform(post("/slack/events").contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"url_verification\"}")
                .header(SlackSignature.TIMESTAMP_HEADER, String.valueOf(Instant.now().getEpochSecond()))
                .header(SlackSignature.SIGNATURE_HEADER, "v0=bad")).andExpect(status().isUnauthorized());
        send("/slack/events", "{\"type\":\"url_verification\",\"challenge\":\"abc\"}", MediaType.APPLICATION_JSON_VALUE)
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("abc"));
    }

    @Test
    void aGreetingIsAnsweredWithoutCallingAnyAgent() throws Exception {
        ScriptedModel.useTools = false;
        event("Ev10", mention("CPUB", "U1", "700.1", "hi!"));
        assertThat(tools0.calls).isEmpty();
        var updates = slack.calls("chat.update");
        assertThat(updates.get(updates.size() - 1).body().get("blocks").toString()).contains("Hello!")
                .doesNotContain("Sources");
    }

    @Test
    void feedbackButtonsAreLoggedAndForwardedToTheAgentThatAnswered() throws Exception {
        event("Ev11", mention("CPUB", "U1", "800.1", "refund window?"));
        long turn = jdbc.sql("SELECT id FROM turn").query(Long.class).single();
        String payload = "{\"type\":\"block_actions\",\"user\":{\"id\":\"U3\"},\"channel\":{\"id\":\"CPUB\"},"
                + "\"container\":{\"thread_ts\":\"800.1\"},\"actions\":[{\"action_id\":\"zer0_feedback_down\",\"value\":\""
                + turn + "\"}]}";
        send("/slack/interactions", "payload=" + URLEncoder.encode(payload, StandardCharsets.UTF_8),
                MediaType.APPLICATION_FORM_URLENCODED_VALUE).andExpect(status().isOk());

        assertThat(jdbc.sql("SELECT rating FROM feedback WHERE slack_user_id = 'U3'").query(String.class).single())
                .isEqualTo("down");
        var forwarded = tools0.calls.stream().filter(c -> c.tool().equals("record_feedback")).toList();
        assertThat(forwarded).hasSize(1);
        assertThat(forwarded.get(0).arguments().get("interaction_id").getAsLong()).isEqualTo(41);
        assertThat(forwarded.get(0).arguments().get("rating").getAsString()).isEqualTo("down");
        assertThat(slack.calls("chat.postEphemeral")).hasSize(1);
    }

    // ---- channel manners (Phase 6) ----

    private static String message(String channel, String user, String ts, String threadTs, String text) {
        return "{\"type\":\"message\",\"channel\":\"" + channel + "\",\"user\":\"" + user + "\",\"ts\":\"" + ts
                + "\"" + (threadTs == null ? "" : ",\"thread_ts\":\"" + threadTs + "\"") + ",\"text\":\"" + text + "\"}";
    }

    private static String mentionEvent(String channel, String user, String ts, String threadTs, String text) {
        return "{\"type\":\"app_mention\",\"channel\":\"" + channel + "\",\"user\":\"" + user + "\",\"ts\":\""
                + ts + "\"" + (threadTs == null ? "" : ",\"thread_ts\":\"" + threadTs + "\"") + ",\"text\":\"" + text
                + "\"}";
    }

    /** Sai asks Zer0 in a new thread and gets the answer (S1's start). */
    private void saiAsks(String threadTs) throws Exception {
        slack.names.put("USAI", "Sai");
        slack.names.put("UVAR", "Vartika");
        event("EvA" + threadTs, mention("CPUB", "USAI", threadTs, "what's the refund window for monthly customers?"));
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
    }

    private List<java.util.Map<String, Object>> turns() {
        return jdbc.sql("SELECT slack_user_id, question, outcome, input_tokens, cost_usd FROM turn ORDER BY id").query()
                .listOfRows();
    }

    @Test
    void thanksBetweenTeammatesInZer0sThreadIsSilentAfterTheJudgementAndLogged() throws Exception {
        saiAsks("2000.1");
        ScriptedModel.judge = in -> judged("silent", 700, 40);

        event("EvT1", message("CPUB", "USAI", "2000.3", "2000.1", "Vartika, I've updated the client proposal with that."));
        event("EvT2", message("CPUB", "UVAR", "2000.4", "2000.1", "Thanks Sai"));

        assertThat(slack.calls("chat.postMessage")).hasSize(1); // only the first answer
        assertThat(slack.calls("reactions.add")).isEmpty();
        assertThat(ScriptedModel.firstMessages).hasSize(1);
        assertThat(ScriptedModel.judgeInputs).hasSize(2);
        // The judgement sees the thread with names, Zer0's own lines as "Zer0", and who wrote the new message.
        assertThat(ScriptedModel.judgeInputs.get(1)).contains("Zer0: Monthly customers have").contains("Vartika")
                .contains("Thanks Sai");
        var rows = turns();
        assertThat(rows).hasSize(3);
        assertThat(rows.get(2).get("outcome")).isEqualTo("SILENT");
        assertThat(rows.get(2).get("slack_user_id")).isEqualTo("UVAR");
        assertThat(rows.get(2).get("question")).isEqualTo("Thanks Sai");
        assertThat(rows.get(2).get("input_tokens")).isEqualTo(700L);
        assertThat((java.math.BigDecimal) rows.get(2).get("cost_usd")).isPositive();
    }

    @Test
    void anFyiToSomeoneElseIsSilentWithoutTheModelAndAnFyiToZer0GetsOnlyEyes() throws Exception {
        saiAsks("2100.1");
        ScriptedModel.judge = in -> judged("reply", 1, 1);

        event("EvF1", message("CPUB", "USAI", "2100.3", "2100.1", "FYI <@UVAR>"));
        event("EvF2", mentionEvent("CPUB", "USAI", "2100.4", "2100.1", "FYI <@" + FakeSlackServer.BOT + ">"));
        // Slack's message copy of the same mention is not decided on twice.
        event("EvF3", message("CPUB", "USAI", "2100.4", "2100.1", "FYI <@" + FakeSlackServer.BOT + ">"));

        assertThat(ScriptedModel.judgeInputs).isEmpty();
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
        assertThat(slack.calls("reactions.add")).singleElement().satisfies(c -> {
            assertThat(c.body().get("name").getAsString()).isEqualTo("eyes");
            assertThat(c.body().get("timestamp").getAsString()).isEqualTo("2100.4");
        });
        assertThat(turns()).extracting(r -> r.get("outcome")).containsExactly("REPLIED", "SILENT", "EYES");
    }

    @Test
    void aQuestionFromTheAskerRightAfterZer0sReplyIsAnsweredWithoutTheJudgement() throws Exception {
        saiAsks("2200.1");
        ScriptedModel.judge = in -> judged("silent", 1, 1);

        event("EvQ1", message("CPUB", "USAI", "2200.3", "2200.1", "and for annual plans?"));

        assertThat(ScriptedModel.judgeInputs).isEmpty();
        assertThat(ScriptedModel.firstMessages).hasSize(2);
        assertThat(slack.calls("chat.postMessage")).hasSize(2);
    }

    @Test
    void whenSlackCannotListTheThreadTheLastAskerAloneDecidesRule9() throws Exception {
        saiAsks("2250.1");
        slack.errors.put("conversations.replies", "ratelimited");

        event("EvQ2", message("CPUB", "USAI", "2250.3", "2250.1", "and for annual plans?"));
        assertThat(ScriptedModel.firstMessages).hasSize(2);

        // Someone else's question is judged instead; the judgement fails, so Zer0 stays silent.
        event("EvQ3", message("CPUB", "UVAR", "2250.5", "2250.1", "and for quarterly ones?"));
        assertThat(ScriptedModel.firstMessages).hasSize(2);
        assertThat(ScriptedModel.judgeInputs).hasSize(1);
        assertThat(turns().get(turns().size() - 1).get("outcome")).isEqualTo("SILENT");
    }

    @Test
    void aJudgedFollowUpIsAnsweredAndTheJudgementIsPaidOnTheTurn() throws Exception {
        saiAsks("2300.1");
        ScriptedModel.judge = in -> judged("reply", 700, 40);

        event("EvJ1", message("CPUB", "USAI", "2300.3", "2300.1", "what about annual plans then"));

        assertThat(ScriptedModel.judgeInputs).hasSize(1);
        assertThat(ScriptedModel.firstMessages).hasSize(2);
        // 100 + 200 for the answer, 700 for the judgement
        assertThat(turns().get(1).get("input_tokens")).isEqualTo(1000L);
        assertThat(turns().get(1).get("outcome")).isEqualTo("REPLIED");
    }

    @Test
    void quietHereQuietsTheThreadUntilSomeoneAsksDirectly() throws Exception {
        saiAsks("2400.1");
        ScriptedModel.judge = in -> judged("reply", 1, 1);

        event("EvU1", message("CPUB", "USAI", "2400.3", "2400.1", "Zer0, quiet here"));
        var posted = slack.calls("chat.postMessage");
        assertThat(posted).hasSize(2);
        assertThat(posted.get(1).body().get("text").getAsString())
                .isEqualTo("OK, I'll stay quiet in this thread unless someone asks me directly.");
        assertThat(posted.get(1).body().get("thread_ts").getAsString()).isEqualTo("2400.1");
        assertThat(jdbc.sql("SELECT set_by FROM quiet_thread WHERE channel_id = 'CPUB' AND thread_ts = '2400.1'")
                .query(String.class).single()).isEqualTo("USAI");

        event("EvU2", message("CPUB", "USAI", "2400.5", "2400.1", "what about annual plans then"));
        assertThat(ScriptedModel.judgeInputs).isEmpty(); // silent without a model call
        assertThat(slack.calls("chat.postMessage")).hasSize(2);

        event("EvU3", mentionEvent("CPUB", "USAI", "2400.6", "2400.1", "<@" + FakeSlackServer.BOT
                + "> what about annual plans?"));
        assertThat(ScriptedModel.firstMessages).hasSize(2);
        assertThat(slack.calls("chat.postMessage")).hasSize(3);
        assertThat(turns()).extracting(r -> r.get("outcome")).containsExactly("REPLIED", "QUIET", "SILENT", "REPLIED");

        // "speak up here" lifts it again.
        event("EvU4", message("CPUB", "USAI", "2400.8", "2400.1", "Zer0, speak up here"));
        assertThat(slack.calls("chat.postMessage").get(3).body().get("text").getAsString())
                .isEqualTo("OK, I'll chip in here again when it helps.");
        assertThat(jdbc.sql("SELECT count(*) FROM quiet_thread").query(Long.class).single()).isZero();
    }

    @Test
    void quietAtTopLevelQuietsTheChannel() throws Exception {
        event("EvU5", mention("CQ", "USAI", "2450.1", "stop chiming in"));

        assertThat(jdbc.sql("SELECT mode FROM channel_setting WHERE channel_id = 'CQ'").query(String.class).single())
                .isEqualTo("quiet");
        assertThat(slack.calls("chat.postMessage")).singleElement().satisfies(c -> assertThat(c.body().get("text")
                .getAsString()).isEqualTo("OK, I'll stay quiet in this channel unless someone asks me directly."));
        assertThat(ScriptedModel.firstMessages).isEmpty();
    }

    @Test
    void anOffChannelGetsNoPostAndAMentionOnlyAPrivateNote() throws Exception {
        jdbc.sql("INSERT INTO channel_setting (channel_id, team_id, mode, mode_set_by) VALUES ('COFF', 'T1', 'off', 'zer0:1')")
                .update();

        event("EvO1", mention("COFF", "USAI", "2500.1", "refund window?"));
        event("EvO2", message("COFF", "USAI", "2500.2", null, "Zer0, quiet here"));

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(slack.calls("reactions.add")).isEmpty();
        assertThat(ScriptedModel.firstMessages).isEmpty();
        assertThat(slack.calls("chat.postEphemeral")).hasSize(2).allSatisfy(c -> {
            assertThat(c.body().get("text").getAsString()).isEqualTo("An admin has switched me off in this channel.");
            assertThat(c.body().get("user").getAsString()).isEqualTo("USAI");
        });
        assertThat(jdbc.sql("SELECT mode FROM channel_setting WHERE channel_id = 'COFF'").query(String.class).single())
                .isEqualTo("off"); // Slack cannot change an admin's switch
        assertThat(turns()).extracting(r -> r.get("outcome")).containsExactly("OFF", "OFF");
    }

    @Test
    void zer0IntroducesItselfOncePerChannelAndNeverInAnOffChannel() throws Exception {
        String joined = "{\"type\":\"member_joined_channel\",\"user\":\"" + FakeSlackServer.BOT
                + "\",\"channel\":\"CNEW\",\"channel_type\":\"C\",\"team\":\"T1\"}";
        event("EvI1", joined);
        event("EvI2", joined);
        event("EvI3", "{\"type\":\"member_joined_channel\",\"user\":\"UVAR\",\"channel\":\"CNEW\",\"team\":\"T1\"}");

        assertThat(slack.calls("chat.postMessage")).singleElement().satisfies(c -> {
            assertThat(c.body().get("channel").getAsString()).isEqualTo("CNEW");
            assertThat(c.body().has("thread_ts")).isFalse();
            assertThat(c.body().get("text").getAsString()).startsWith("Hi, I'm Zer0.").contains("Zer0, quiet here");
        });
        assertThat(jdbc.sql("SELECT team_id FROM channel_setting WHERE channel_id = 'CNEW' AND introduced_at IS NOT NULL")
                .query(String.class).single()).isEqualTo("T1");

        jdbc.sql("INSERT INTO channel_setting (channel_id, team_id, mode) VALUES ('COFF2', 'T1', 'off')").update();
        event("EvI4", joined.replace("CNEW", "COFF2"));
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
    }

    @Test
    void aBareMentionGetsTheHintAtTopLevelAndEyesInAThread() throws Exception {
        event("EvH1", mention("CPUB", "USAI", "2600.1", ""));
        event("EvH2", mentionEvent("CPUB", "USAI", "2600.2", "2600.1", "<@" + FakeSlackServer.BOT + ">"));

        assertThat(slack.calls("chat.postMessage")).singleElement().satisfies(c -> assertThat(c.body().get("text")
                .getAsString()).startsWith("Hi! Ask me anything"));
        assertThat(slack.calls("reactions.add")).hasSize(1);
        assertThat(ScriptedModel.firstMessages).isEmpty();
    }

    @Test
    void topLevelChatterAndBroadcastsOutsideZer0sThreadsAreNotLogged() throws Exception {
        event("EvN1", message("CPUB", "USAI", "2700.1", null, "lunch at 1?"));
        event("EvN2", "{\"type\":\"message\",\"subtype\":\"channel_join\",\"channel\":\"CPUB\",\"user\":\"UVAR\","
                + "\"ts\":\"2700.2\",\"text\":\"joined\"}");
        event("EvN3", "{\"type\":\"message\",\"subtype\":\"thread_broadcast\",\"channel\":\"CPUB\",\"user\":\"UVAR\","
                + "\"ts\":\"2700.4\",\"thread_ts\":\"2700.3\",\"text\":\"sure\"}");

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(turns()).isEmpty();
        assertThat(ScriptedModel.judgeInputs).isEmpty();
    }

    @Test
    void aThreadBroadcastInZer0sThreadCountsAsANormalThreadMessage() throws Exception {
        saiAsks("2750.1");
        event("EvB1", "{\"type\":\"message\",\"subtype\":\"thread_broadcast\",\"channel\":\"CPUB\",\"user\":\"USAI\","
                + "\"ts\":\"2750.3\",\"thread_ts\":\"2750.1\",\"text\":\"and for annual plans?\"}");
        assertThat(ScriptedModel.firstMessages).hasSize(2);
    }

    @Test
    void aDmAlwaysGetsAReplyAndAQuietCommandThereOnlyTheDmNote() throws Exception {
        ScriptedModel.useTools = false;
        String dm = "{\"type\":\"message\",\"channel_type\":\"im\",\"channel\":\"D9\",\"user\":\"USAI\",\"ts\":\"%s\","
                + "\"text\":\"%s\"}";
        event("EvD1", dm.formatted("2800.1", "thanks"));
        event("EvD2", dm.formatted("2800.2", "be quiet"));

        assertThat(ScriptedModel.firstMessages).containsExactly("thanks");
        assertThat(ScriptedModel.judgeInputs).isEmpty();
        var posted = slack.calls("chat.postMessage");
        assertThat(posted).hasSize(2);
        assertThat(posted.get(1).body().get("text").getAsString()).isEqualTo("I only reply in DMs when you write to me.");
        assertThat(jdbc.sql("SELECT count(*) FROM channel_setting").query(Long.class).single()).isZero();
    }

    @Test
    void theProgressLineShowsEachToolStepAtMostOnceASecondBeforeTheAnswer() throws Exception {
        ScriptedModel.twoTools = true;
        tools0.results = call -> {
            try {
                Thread.sleep(1300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return FakeMcpServer.docsAnswer(call);
        };

        event("EvP1", mention("CPUB", "USAI", "2900.1", "refund window for monthly and annual plans?"));

        var updates = slack.calls("chat.update");
        var statuses = updates.subList(0, updates.size() - 1).stream().map(c -> c.body().get("text").getAsString())
                .toList();
        // The first status came within a second of "Thinking…": it was held back and shown when the second was up.
        assertThat(statuses).hasSize(2);
        assertThat(statuses.get(0)).contains("tools0").doesNotContain("step");
        assertThat(statuses.get(1)).contains("tools0").contains("step 2");
        assertThat(updates.get(updates.size() - 1).body().get("blocks").toString()).contains("21 days");
    }
}
