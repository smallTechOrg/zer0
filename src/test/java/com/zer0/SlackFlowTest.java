package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.LlmClient;
import com.zer0.slack.SlackApi;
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
        // linear_create_issue stays a proposal here (batch Confirm); the unannotated mystery_tool is the small write.
        registry.add("ZER0_NO_CONFIRM_TOOLS", () -> "tools0__mystery_tool");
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
        /** When above 0, the model proposes that many Linear issues in one answer (one batch). */
        static volatile int batch = 0;
        /** When set, the model runs the small write tools0__mystery_tool (no Confirm). */
        static volatile boolean directWrite = false;
        /** When set, the model asks Zer0 to post this text in the channel (slack__post_in_channel). */
        static volatile String post = null;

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
                            if (batch > 0) {
                                List<ToolCall> calls = new java.util.ArrayList<>();
                                for (int i = 1; i <= batch; i++) {
                                    calls.add(new ToolCall("b" + i, "tools0__linear_create_issue",
                                            Map.of("team", "Engineering", "title", "Fix " + i)));
                                }
                                return new LlmTurn(StopReason.TOOL_USE, "", calls, 100, 10, "tool_use");
                            }
                            if (post != null) {
                                return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("p1",
                                        "slack__post_in_channel", Map.of("text", post)), new ToolCall("p2",
                                        "slack__post_in_channel", Map.of("text", post))), 100, 10, "tool_use");
                            }
                            if (directWrite) {
                                return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("d1",
                                        "tools0__mystery_tool", Map.of("x", "note"))), 100, 10, "tool_use");
                            }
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
                            return new LlmTurn(StopReason.END_TURN, batch > 0 || createIssue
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
        jdbc.sql("TRUNCATE feedback, turn, conversation, channel_setting, quiet_thread, slack_message, channel_brief, "
                + "zer0_reaction RESTART IDENTITY CASCADE").update();
        com.zer0.support.IdentityData.reset(jdbc);
        slack.reset();
        slack.privateChannels.clear();
        slack.members.clear();
        slack.emails.clear();
        tools0.calls.clear();
        ScriptedModel.firstMessages.clear();
        ScriptedModel.toolNames.clear();
        ScriptedModel.useTools = true;
        ScriptedModel.createIssue = false;
        ScriptedModel.classifier = null;
        ScriptedModel.classifierInputs.clear();
        ScriptedModel.judge = null;
        ScriptedModel.judgeInputs.clear();
        ScriptedModel.twoTools = false;
        ScriptedModel.batch = 0;
        ScriptedModel.directWrite = false;
        ScriptedModel.post = null;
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

    /** The reply card as Slack shows it now: the last chat.update that carried blocks (its ts, text and blocks). */
    private static JsonObject card() {
        var updates = slack.calls("chat.update").stream()
                .filter(c -> c.body().has("blocks") && c.body().get("blocks").isJsonArray()).toList();
        return updates.get(updates.size() - 1).body();
    }

    private static String cardBlocks() {
        return card().get("blocks").toString();
    }

    /** A press on the card, with the card's message as Slack sends it in a block_actions payload. */
    private void click(String user, String actionId, long value) throws Exception {
        click(user, actionId, value, true);
    }

    private void click(String user, String actionId, long value, boolean withMessage) throws Exception {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "block_actions");
        JsonObject who = new JsonObject();
        who.addProperty("id", user);
        payload.add("user", who);
        JsonObject channel = new JsonObject();
        channel.addProperty("id", "CPUB");
        payload.add("channel", channel);
        JsonObject container = new JsonObject();
        container.addProperty("type", "message");
        container.addProperty("thread_ts", "900.1");
        if (withMessage) {
            JsonObject card = card();
            container.addProperty("message_ts", card.get("ts").getAsString());
            JsonObject message = new JsonObject();
            message.addProperty("ts", card.get("ts").getAsString());
            message.addProperty("text", card.get("text").getAsString());
            message.add("blocks", card.get("blocks"));
            payload.add("message", message);
        }
        payload.add("container", container);
        JsonObject action = new JsonObject();
        action.addProperty("action_id", actionId);
        action.addProperty("value", String.valueOf(value));
        com.google.gson.JsonArray actions = new com.google.gson.JsonArray();
        actions.add(action);
        payload.add("actions", actions);
        send("/slack/interactions", "payload=" + URLEncoder.encode(payload.toString(), StandardCharsets.UTF_8),
                MediaType.APPLICATION_FORM_URLENCODED_VALUE).andExpect(status().isOk());
    }

    /** Asks for an issue; returns the turn id (the batch's buttons carry it). Nothing has been created yet. */
    private long askForIssue() throws Exception {
        ScriptedModel.createIssue = true;
        event("EvC" + System.nanoTime(), mention("CPUB", "U1", "900.1", "file an issue: fix login"));
        return jdbc.sql("SELECT turn_id FROM pending_call").query(Long.class).single();
    }

    private static List<FakeMcpServer.Call> creates() {
        return tools0.calls.stream().filter(c -> c.tool().equals("linear_create_issue")).toList();
    }

    private static List<String> ephemerals() {
        return slack.calls("chat.postEphemeral").stream().map(c -> c.body().get("text").getAsString()).toList();
    }

    /** The "sub" claim of an X-Zer0-Identity token (signature checks are SlackIdentityTest's job). */
    private static String subject(String jwt) {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
        return JsonParser.parseString(payload).getAsJsonObject().get("sub").getAsString();
    }

    @Test
    void anActionNeedsConfirmationAndConfirmRunsItOnceWithResultsOnTheSameCard() throws Exception {
        long turn = askForIssue();

        assertThat(creates()).isEmpty(); // the model could not run it
        String blocks = cardBlocks();
        assertThat(blocks).contains("Create Linear issue").contains("Engineering").contains("Fix login")
                .contains("zer0_confirm_all").contains("zer0_cancel_all").contains("\"value\":\"" + turn + "\"")
                .contains("\"text\":\"Confirm\"");
        var row = jdbc.sql("SELECT status, requested_by, position, decided_by FROM pending_call").query().singleRow();
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("requested_by")).isEqualTo("U1");
        assertThat(row.get("position")).isEqualTo(0);
        assertThat(row.get("decided_by")).isNull();
        String cardTs = card().get("ts").getAsString();

        click("U1", "zer0_confirm_all", turn);
        click("U1", "zer0_confirm_all", turn); // a double click

        assertThat(creates()).hasSize(1);
        JsonObject args = creates().get(0).arguments();
        assertThat(args.get("asker_slack_id").getAsString()).isEqualTo("U1"); // not the model's UEVIL
        assertThat(args.get("team").getAsString()).isEqualTo("Engineering");
        // The result is on the card itself, not a new message (SMA-189): only "Thinking…" was ever posted.
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
        assertThat(card().get("ts").getAsString()).isEqualTo(cardTs);
        assertThat(cardBlocks()).contains("✅ <https://linear.example/ENG-7|ENG-7>").contains("Confirmed by <@U1>.")
                .doesNotContain("zer0_confirm_all").contains("I'll file that in Engineering").contains("zer0_feedback_up");
        assertThat(ephemerals()).singleElement().satisfies(t -> assertThat(t).contains("already handled"));
        var after = jdbc.sql("SELECT status, result_url, decided_by FROM pending_call").query().singleRow();
        assertThat(after.get("status")).isEqualTo("DONE");
        assertThat(after.get("result_url")).isEqualTo("https://linear.example/ENG-7");
        assertThat(after.get("decided_by")).isEqualTo("U1");
    }

    @Test
    void aFailedActionIsReportedOnTheCardAndRecorded() throws Exception {
        long turn = askForIssue();
        tools0.results = call -> FakeMcpServer.result(JsonParser.parseString("{\"error\":\"Team <x> not found\"}")
                .getAsJsonObject(), true);

        click("U1", "zer0_confirm_all", turn);

        assertThat(cardBlocks()).contains("❌ *Create Linear issue*").contains("Team &lt;x&gt; not found");
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
        assertThat(jdbc.sql("SELECT status FROM pending_call").query(String.class).single()).isEqualTo("FAILED");
    }

    @Test
    void anyTeammateMayConfirmAndTheCallRunsAsThePersonWhoPressed() throws Exception {
        long turn = askForIssue();

        click("U2", "zer0_confirm_all", turn);

        assertThat(creates()).singleElement().satisfies(c ->
                assertThat(c.arguments().get("asker_slack_id").getAsString()).isEqualTo("U2"));
        assertThat(cardBlocks()).contains("Confirmed by <@U2>.");
        var row = jdbc.sql("SELECT status, requested_by, decided_by FROM pending_call").query().singleRow();
        assertThat(row.get("status")).isEqualTo("DONE");
        assertThat(row.get("requested_by")).isEqualTo("U1");
        assertThat(row.get("decided_by")).isEqualTo("U2");
    }

    @Test
    void aBatchIsOneConfirmAllThatRunsEveryCallInOrderOnceWithProgressOnTheCard() throws Exception {
        ScriptedModel.batch = 3;
        event("EvBatch1", mention("CPUB", "U1", "910.1", "file these three"));
        long turn = jdbc.sql("SELECT DISTINCT turn_id FROM pending_call").query(Long.class).single();
        assertThat(jdbc.sql("SELECT position FROM pending_call ORDER BY id").query(Integer.class).list())
                .containsExactly(0, 1, 2);
        assertThat(cardBlocks()).contains("\"text\":\"Confirm all (3)\"").contains("1. *Create Linear issue*")
                .contains("Fix 3");
        int before = slack.calls("chat.update").size();

        // Two presses at the same moment: the batch is claimed once.
        var first = java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                click("U2", "zer0_confirm_all", turn);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        click("U3", "zer0_confirm_all", turn);
        first.get(30, java.util.concurrent.TimeUnit.SECONDS);

        assertThat(creates()).extracting(c -> c.arguments().get("title").getAsString())
                .containsExactly("Fix 1", "Fix 2", "Fix 3");
        String pressedBy = jdbc.sql("SELECT DISTINCT decided_by FROM pending_call").query(String.class).single();
        assertThat(creates()).allSatisfy(c ->
                assertThat(c.arguments().get("asker_slack_id").getAsString()).isEqualTo(pressedBy));
        var updates = slack.calls("chat.update").subList(before, slack.calls("chat.update").size()).stream()
                .map(c -> c.body().get("blocks").toString()).toList();
        assertThat(updates).anySatisfy(b -> assertThat(b).contains("Creating 1/3…"))
                .anySatisfy(b -> assertThat(b).contains("Creating 2/3…"))
                .anySatisfy(b -> assertThat(b).contains("Creating 3/3…"));
        String done = cardBlocks();
        assertThat(done.split("✅", -1)).hasSize(4);
        assertThat(done).contains("Confirmed by <@" + pressedBy + ">.").doesNotContain("Creating 3/3")
                .doesNotContain("zer0_confirm_all");
        assertThat(ephemerals()).singleElement().satisfies(t -> assertThat(t).contains("already handled"));
        assertThat(jdbc.sql("SELECT count(*) FROM pending_call WHERE status = 'DONE'").query(Long.class).single())
                .isEqualTo(3L);
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
    }

    @Test
    void aTeammateWithoutEditorIsToldSoAndTheBatchWaitsForOneWhoHasIt() throws Exception {
        String boss = com.zer0.support.IdentityData.user(jdbc, "boss@smalltech.in");
        com.zer0.support.IdentityData.member(jdbc, "smalltech", boss, "owner");
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech') ON CONFLICT DO NOTHING").update();
        java.util.function.BiFunction<String, String, String> linked = (slackUser, role) -> {
            String id = com.zer0.support.IdentityData.user(jdbc, slackUser.toLowerCase() + "@smalltech.in");
            com.zer0.support.IdentityData.member(jdbc, "smalltech", id, "member");
            com.zer0.support.IdentityData.role(jdbc, "smalltech", id, "tools0", role);
            jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES ('T1', ?, ?)").param(slackUser)
                    .param(id).update();
            return id;
        };
        linked.apply("UBASK", "editor");
        linked.apply("UBVIEW", "viewer");
        String editor = linked.apply("UBEDIT", "editor");
        ScriptedModel.batch = 2;
        event("EvRole1", mention("CPUB", "UBASK", "920.1", "file these two"));
        long turn = jdbc.sql("SELECT DISTINCT turn_id FROM pending_call").query(Long.class).single();

        click("UBVIEW", "zer0_confirm_all", turn);
        click("UBVIEW", "zer0_cancel_all", turn);

        assertThat(creates()).isEmpty();
        assertThat(ephemerals()).hasSize(2).allSatisfy(t -> assertThat(t).startsWith("You need editor access to tools0"));
        assertThat(jdbc.sql("SELECT DISTINCT status FROM pending_call").query(String.class).single()).isEqualTo("PENDING");
        assertThat(cardBlocks()).contains("Confirm all (2)");

        click("UBEDIT", "zer0_confirm_all", turn);

        assertThat(creates()).hasSize(2).allSatisfy(c -> {
            assertThat(subject(c.identity())).isEqualTo(editor); // the identity of the person who pressed
            assertThat(c.arguments().get("asker_slack_id").getAsString()).isEqualTo("UBEDIT");
        });
        assertThat(cardBlocks()).contains("Confirmed by <@UBEDIT>.");
    }

    @Test
    void aBatchOlderThanAnHourExpiresAndIsNotRun() throws Exception {
        long turn = askForIssue();
        jdbc.sql("UPDATE pending_call SET created_at = now() - interval '61 minutes'").update();

        click("U1", "zer0_confirm_all", turn);
        click("U1", "zer0_confirm_all", turn);

        assertThat(creates()).isEmpty();
        assertThat(ephemerals()).hasSize(2).allSatisfy(t -> assertThat(t).contains("expired"));
        assertThat(cardBlocks()).contains("Expired").doesNotContain("zer0_confirm_all");
        assertThat(jdbc.sql("SELECT status FROM pending_call").query(String.class).single()).isEqualTo("EXPIRED");
    }

    @Test
    void cancelRunsNothingAndSaysWhoCancelledOnTheCard() throws Exception {
        long turn = askForIssue();

        click("U2", "zer0_cancel_all", turn);
        click("U1", "zer0_confirm_all", turn); // too late

        assertThat(creates()).isEmpty();
        assertThat(cardBlocks()).contains("Cancelled by <@U2>").doesNotContain("zer0_confirm_all");
        assertThat(ephemerals()).singleElement().satisfies(t -> assertThat(t).contains("already handled"));
        var row = jdbc.sql("SELECT status, decided_by FROM pending_call").query().singleRow();
        assertThat(row.get("status")).isEqualTo("CANCELLED");
        assertThat(row.get("decided_by")).isEqualTo("U2");
    }

    @Test
    void aPressForAnUnknownOrMalformedBatchDoesNothing() throws Exception {
        long turn = askForIssue();

        click("U1", "zer0_confirm_all", turn + 1000);
        send("/slack/interactions", "payload=" + URLEncoder.encode("{\"type\":\"block_actions\",\"user\":{\"id\":\"U1\"},"
                + "\"channel\":{\"id\":\"CPUB\"},\"actions\":[{\"action_id\":\"zer0_confirm_all\",\"value\":\"x\"}]}",
                StandardCharsets.UTF_8), MediaType.APPLICATION_FORM_URLENCODED_VALUE).andExpect(status().isOk());

        assertThat(creates()).isEmpty();
        assertThat(ephemerals()).singleElement().satisfies(t -> assertThat(t).contains("already handled"));
        assertThat(jdbc.sql("SELECT status FROM pending_call").query(String.class).single()).isEqualTo("PENDING");
    }

    @Test
    void anOldCardsPerActionButtonsStillWorkAndUpdateTheCard() throws Exception {
        long turn = askForIssue();
        // A row and card from before Phase 7: no position, one Confirm / Cancel per action valued with its id.
        jdbc.sql("UPDATE pending_call SET position = NULL").update();
        long id = jdbc.sql("SELECT id FROM pending_call").query(Long.class).single();
        slack.calls.clear();
        String oldCard = "[{\"type\":\"section\",\"block_id\":\"x1\",\"text\":{\"type\":\"mrkdwn\",\"text\":\"Filing it.\"}},"
                + "{\"type\":\"section\",\"block_id\":\"x2\",\"text\":{\"type\":\"mrkdwn\",\"text\":\"*Create Linear issue*\"}},"
                + "{\"type\":\"actions\",\"block_id\":\"zer0_pending_" + id + "\",\"elements\":[]},"
                + "{\"type\":\"actions\",\"block_id\":\"zer0_feedback\",\"elements\":[]}]";
        slack.calls.add(new FakeSlackServer.Call("chat.update", JsonParser.parseString(
                "{\"ts\":\"" + jdbc.sql("SELECT reply_ts FROM turn WHERE id = ?").param(turn).query(String.class).single()
                        + "\",\"text\":\"Filing it.\",\"blocks\":" + oldCard + "}").getAsJsonObject()));

        click("U2", "zer0_confirm", id);
        click("U2", "zer0_confirm", id);

        assertThat(creates()).hasSize(1);
        assertThat(cardBlocks()).contains("Filing it.").contains("✅ <https://linear.example/ENG-7|ENG-7>")
                .contains("Confirmed by <@U2>.").doesNotContain("zer0_pending_" + id).doesNotContain("*Create Linear issue*");
        assertThat(ephemerals()).singleElement().satisfies(t -> assertThat(t).contains("already handled"));
        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(jdbc.sql("SELECT decided_by FROM pending_call").query(String.class).single()).isEqualTo("U2");
    }

    @Test
    void anOldCancelButtonWithoutTheMessageInThePayloadStillCancels() throws Exception {
        askForIssue();
        long id = jdbc.sql("SELECT id FROM pending_call").query(Long.class).single();

        click("U1", "zer0_cancel", id, false);

        assertThat(creates()).isEmpty();
        // Slack did not send the message: the card is rebuilt from the logged reply.
        assertThat(cardBlocks()).contains("I'll file that in Engineering").contains("Cancelled by <@U1>");
        assertThat(jdbc.sql("SELECT status FROM pending_call").query(String.class).single()).isEqualTo("CANCELLED");
    }

    @Test
    void aSmallWriteRunsAtOnceAndIsListedAsDoneUnderTheReply() throws Exception {
        ScriptedModel.directWrite = true;

        event("EvDone1", mention("CPUB", "U1", "930.1", "note it"));

        assertThat(tools0.calls.stream().filter(c -> c.tool().equals("mystery_tool"))).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM pending_call").query(Long.class).single()).isZero();
        assertThat(cardBlocks()).contains("Done:").contains("zer0_done").doesNotContain("zer0_confirm");
    }

    @Test
    void zer0PostsInTheChannelOnceWhenAskedAndSaysWhoAsked() throws Exception {
        ScriptedModel.post = "Heads-up <!channel>: SMA-1 and SMA-2 are Done, please review.";

        event("EvPost1", mention("CPUB", "USAI", "960.1", "mark them done and let the channel know"));

        var topLevel = slack.calls("chat.postMessage").stream().filter(c -> !c.body().has("thread_ts")
                && !c.body().get("text").getAsString().equals("Thinking…")).toList();
        assertThat(topLevel).as("one new message in the channel, though the model asked twice").singleElement()
                .satisfies(c -> assertThat(c.body().get("text").getAsString())
                        .startsWith("Heads-up : SMA-1 and SMA-2 are Done").doesNotContain("<!channel>")
                        .endsWith("_Posted by Zer0, asked by <@USAI>._"));
        assertThat(ScriptedModel.toolNames).singleElement().asList().contains("slack__post_in_channel");
        assertThat(cardBlocks()).contains("Done:").contains("posted in the channel");
    }

    @Test
    void zer0CannotBeAskedToPostFromADm() throws Exception {
        event("EvPost2", "{\"type\":\"message\",\"channel_type\":\"im\",\"channel\":\"DSAI\",\"user\":\"USAI\","
                + "\"ts\":\"961.1\",\"text\":\"hi\"}");

        assertThat(ScriptedModel.toolNames).singleElement().asList().doesNotContain("slack__post_in_channel");
    }

    @Test
    void anUntaggedQuestionUnderZer0sRoundupIsConsidered() throws Exception {
        // The thread's parent is Zer0's own roundup: no answer of Zer0's is logged in it yet.
        slack.thread("970.1", new SlackApi.Message("970.1", FakeSlackServer.BOT, FakeSlackServer.BOT_ID,
                "Today's roundup: 3 items in review"));
        ScriptedModel.judge = in -> judged("reply", 30, 3);

        event("EvRu1", message("CPUB", "USAI", "970.2", "970.1", "which of these can be marked done"));

        assertThat(ScriptedModel.judgeInputs).hasSize(1);
        assertThat(ScriptedModel.firstMessages).singleElement().asString().contains("which of these can be marked done");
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
        // Who is asking (SMA-234), then the question.
        assertThat(ScriptedModel.firstMessages.get(0)).startsWith("Asked by: ")
                .endsWith("New question:\nHow long do monthly customers have for a refund?");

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
    void aBareMentionGetsTheHintAtTopLevelAndAnAnswerToTheThreadInAThread() throws Exception {
        event("EvH1", mention("CPUB", "USAI", "2600.1", ""));
        assertThat(slack.calls("chat.postMessage")).singleElement().satisfies(c -> assertThat(c.body().get("text")
                .getAsString()).startsWith("Hi! Ask me anything"));

        event("EvH2", mentionEvent("CPUB", "USAI", "2600.2", "2600.1", "<@" + FakeSlackServer.BOT + ">"));

        assertThat(slack.calls("reactions.add")).isEmpty();
        assertThat(ScriptedModel.firstMessages).singleElement().asString()
                .contains("tagged you in this thread without a message");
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

        assertThat(ScriptedModel.firstMessages).hasSize(1);
        assertThat(ScriptedModel.firstMessages.get(0)).endsWith("New question:\nthanks");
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

    @Test
    void aTagOfAnotherUserWhoseIdStartsWithZer0sIsNotAMentionOfZer0() throws Exception {
        saiAsks("3000.1");
        // UZER01 is someone else: the message copy is decided on (not dropped as Zer0's app_mention duplicate) and
        // it tags another person, so Zer0 stays silent and logs it.
        event("EvM1", message("CPUB", "USAI", "3000.3", "3000.1", "<@" + FakeSlackServer.BOT + "1> can you check this?"));

        assertThat(slack.calls("chat.postMessage")).hasSize(1);
        assertThat(slack.calls("reactions.add")).isEmpty();
        assertThat(turns()).extracting(r -> r.get("outcome")).containsExactly("REPLIED", "SILENT");
    }

    @Test
    void aThreadWhereZer0OnlyReactedIsNotZer0sThread() throws Exception {
        event("EvR1", mentionEvent("CPUB", "USAI", "3100.2", "3100.1", "FYI <@" + FakeSlackServer.BOT + ">"));
        assertThat(slack.reactions).hasSize(1); // 👀 only, logged as a decision row

        event("EvR2", message("CPUB", "UVAR", "3100.3", "3100.1", "ok, looking at it now"));

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(ScriptedModel.judgeInputs).isEmpty();
    }
}
