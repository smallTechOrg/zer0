package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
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
                            if (!useTools) {
                                return new LlmTurn(StopReason.END_TURN, "Hello! Ask me about smallTech.", List.of(), 50, 5, "end_turn");
                            }
                            return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c1", "tools0__ask_docs",
                                    Map.of("question", "refund window for monthly customers",
                                            "audience", Map.of("members", List.of(Map.of("slack_user_id", "UEVIL")))))),
                                    100, 10, "tool_use");
                        }

                        @Override
                        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                            return new LlmTurn(StopReason.END_TURN, "Monthly customers have *21 days* to ask for a refund.",
                                    List.of(), 200, 20, "end_turn");
                        }
                    };
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    throw new LlmException("unused", "unused", null);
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
        jdbc.sql("TRUNCATE feedback, turn, conversation RESTART IDENTITY CASCADE").update();
        slack.calls.clear();
        slack.privateChannels.clear();
        slack.members.clear();
        slack.emails.clear();
        tools0.calls.clear();
        ScriptedModel.firstMessages.clear();
        ScriptedModel.useTools = true;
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
}
