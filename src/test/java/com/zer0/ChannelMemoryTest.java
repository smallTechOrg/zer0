package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.agent.LlmClient;
import com.zer0.memory.ChannelMessages;
import com.zer0.slack.SlackApi;
import com.zer0.slack.SlackSignature;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.FakeSlackServer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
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
 * Channel memory (Phase 8) end to end through /slack/events with signed simulated events: every channel message is
 * stored (edits and deletes applied, bot notifications as noise), DMs are not stored but answered with the DM brief,
 * Zer0's join reads the channel back, reactions on Zer0's replies are kept as feedback, and the brief and the thread's
 * stored messages reach the model's first message. A failing store never stops the reply.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(ChannelMemoryTest.Scripted.class)
class ChannelMemoryTest {

    static final String SECRET = "test-signing-secret";
    static final FakeSlackServer slack;
    static final FakeMcpServer tools0;
    private static final AtomicInteger EVENT = new AtomicInteger();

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
     * A model that answers at once in one line and records the first message of each answer; the addressing judgement
     * says "silent". The message store fails while {@link #failStore} is set.
     */
    @TestConfiguration
    static class Scripted {
        static final List<String> firstMessages = new CopyOnWriteArrayList<>();
        static volatile boolean failStore;

        @Bean
        @Primary
        LlmClient scriptedModel() {
            return new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    return new LlmSession() {
                        @Override
                        public LlmTurn send(String userText) {
                            firstMessages.add(userText);
                            return new LlmTurn(StopReason.END_TURN, "Here is the short answer.", List.of(), 50, 5,
                                    "end_turn");
                        }

                        @Override
                        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                            return new LlmTurn(StopReason.END_TURN, "Done.", List.of(), 50, 5, "end_turn");
                        }
                    };
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    if ("classify_message".equals(tool.name())) {
                        return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("j", "classify_message",
                                java.util.Map.of("action", "silent", "reason", "scripted"))), 10, 2, "tool_use");
                    }
                    return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("k", tool.name(),
                            java.util.Map.of("is_correction", false, "correction", ""))), 10, 2, "tool_use");
                }
            };
        }

        @Bean
        @Primary
        ChannelMessages failingWhenAsked(JdbcClient jdbc) {
            return new ChannelMessages(jdbc) {
                @Override
                public boolean store(Message m) {
                    if (failStore) {
                        throw new IllegalStateException("database is down");
                    }
                    return super.store(m);
                }

                @Override
                public List<String> recentThreadLines(String channelId, String threadTs, String excludeTs, int limit) {
                    if (failStore) {
                        throw new IllegalStateException("database is down");
                    }
                    return super.recentThreadLines(channelId, threadTs, excludeTs, limit);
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
        slack.names.clear();
        tools0.calls.clear();
        tools0.results = FakeMcpServer::docsAnswer;
        Scripted.firstMessages.clear();
        Scripted.failStore = false;
    }

    // ---------------------------------------------------------------- storing

    @Test
    void everyChannelMessageIsStoredAndEditsAndDeletesAreApplied() throws Exception {
        event(message("CMEM", "U1", "1765300000.000100", null, "Shipping the pricing page on Friday"));
        event(message("CMEM", "U2", "1765300001.000100", "1765300000.000100", "I'll review the copy"));

        assertThat(texts("CMEM")).containsExactly("Shipping the pricing page on Friday", "I'll review the copy");
        assertThat(jdbc.sql("SELECT thread_ts FROM slack_message WHERE ts = '1765300001.000100'").query(String.class)
                .single()).isEqualTo("1765300000.000100");
        // Chatter that is not for Zer0 is stored but never answered.
        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(Scripted.firstMessages).isEmpty();

        event("{\"type\":\"message\",\"subtype\":\"message_changed\",\"hidden\":true,\"channel\":\"CMEM\","
                + "\"ts\":\"1765300009.000100\",\"message\":{\"type\":\"message\",\"user\":\"U1\","
                + "\"ts\":\"1765300000.000100\",\"text\":\"Shipping the pricing page on Monday\"}}");
        assertThat(texts("CMEM")).containsExactly("Shipping the pricing page on Monday", "I'll review the copy");
        assertThat(jdbc.sql("SELECT edited_at IS NOT NULL FROM slack_message WHERE ts = '1765300000.000100'")
                .query(Boolean.class).single()).isTrue();

        event("{\"type\":\"message\",\"subtype\":\"message_deleted\",\"hidden\":true,\"channel\":\"CMEM\","
                + "\"ts\":\"1765300010.000100\",\"deleted_ts\":\"1765300001.000100\"}");
        assertThat(texts("CMEM")).containsExactly("Shipping the pricing page on Monday");
    }

    @Test
    void aMentionAndItsDuplicateMessageCopyAreStoredOnceAndAnsweredOnce() throws Exception {
        String text = "<@" + FakeSlackServer.BOT + "> what is the refund window?";
        event(mention("CMEM", "U1", "1765300100.000100", null, text));
        event(message("CMEM", "U1", "1765300100.000100", null, text));

        assertThat(jdbc.sql("SELECT count(*) FROM slack_message WHERE channel_id = 'CMEM' AND NOT noise")
                .query(Long.class).single()).isEqualTo(1);
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
        assertThat(Scripted.firstMessages).hasSize(1);
    }

    @Test
    void malformedAndHiddenEventsStoreNothing() throws Exception {
        event("{\"type\":\"message\",\"channel\":\"CMEM\",\"user\":\"U1\",\"text\":\"no ts\"}");
        event("{\"type\":\"message\",\"channel\":\"CMEM\",\"user\":\"U1\",\"ts\":\"not-a-ts\",\"text\":\"bad ts\"}");
        event("{\"type\":\"message\",\"subtype\":\"message_replied\",\"hidden\":true,\"channel\":\"CMEM\","
                + "\"ts\":\"1765300200.000100\",\"message\":{\"ts\":\"1765300100.000100\",\"text\":\"x\"}}");
        event("{\"type\":\"message\",\"subtype\":\"message_deleted\",\"channel\":\"CMEM\",\"ts\":\"1765300201.0001\"}");

        assertThat(jdbc.sql("SELECT count(*) FROM slack_message").query(Long.class).single()).isZero();
    }

    @Test
    void trelloNotificationsAreStoredAsNoiseAndLeftOutOfTheModelsContext() throws Exception {
        String thread = "1765300300.000100";
        event(message("CMEM", "U1", thread, null, "Launch checklist for the new site"));
        event("{\"type\":\"message\",\"subtype\":\"bot_message\",\"bot_id\":\"BTRELLO\",\"username\":\"Trello\","
                + "\"channel\":\"CMEM\",\"ts\":\"1765300301.000100\",\"thread_ts\":\"" + thread + "\","
                + "\"text\":\"Card moved: Update footer links to Doing\"}");
        event(message("CMEM", "U2", "1765300302.000100", thread, "Footer copy is ready for review"));

        assertThat(jdbc.sql("SELECT noise FROM slack_message WHERE bot_id = 'BTRELLO'").query(Boolean.class).single())
                .isTrue();

        event(mention("CMEM", "U1", "1765300303.000100", thread, "<@" + FakeSlackServer.BOT + "> what is left here?"));

        assertThat(Scripted.firstMessages).hasSize(1);
        String first = Scripted.firstMessages.get(0);
        assertThat(first).contains("Messages in this thread from others")
                .contains("<@U1>: Launch checklist for the new site")
                .contains("<@U2>: Footer copy is ready for review")
                .doesNotContain("Card moved").doesNotContain("Trello")
                // the question itself is the new question, not a thread line
                .endsWith("what is left here?");
        assertThat(first.indexOf("what is left here?")).isEqualTo(first.lastIndexOf("what is left here?"));
    }

    // ---------------------------------------------------------------- DMs

    @Test
    void aDmWithZer0IsNeverStoredButIsAnsweredWithTheDmBrief() throws Exception {
        jdbc.sql("INSERT INTO channel_brief (channel_id, kind, text, last_ts) VALUES ('DSAI', 'dm', "
                + "'Last week Sai asked for the Q3 hiring plan; Zer0 shared the Hiring 2026 doc.', '5')").update();
        jdbc.sql("INSERT INTO channel_brief (channel_id, kind, text) VALUES ('CMEM', 'channel', "
                + "'Purpose: marketing site launches.')").update();
        slack.privateChannels.put("DSAI", true);

        event("{\"type\":\"message\",\"channel_type\":\"im\",\"channel\":\"DSAI\",\"user\":\"USAI\","
                + "\"ts\":\"1765300400.000100\",\"text\":\"what was that hiring doc from last week?\"}");

        assertThat(jdbc.sql("SELECT count(*) FROM slack_message").query(Long.class).single()).isZero();
        assertThat(Scripted.firstMessages).hasSize(1);
        assertThat(Scripted.firstMessages.get(0)).contains("Hiring 2026 doc")
                .doesNotContain("marketing site launches")
                .endsWith("what was that hiring doc from last week?");
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
    }

    // ---------------------------------------------------------------- join

    @Test
    void zer0JoiningAChannelReadsBackItsLast30Days() throws Exception {
        long now = Instant.now().getEpochSecond();
        String parent = (now - 3600) + ".000100";
        slack.history.put("CNEW", List.of(
                new SlackApi.HistoryMessage((now - 40L * 86400) + ".000100", null, "U1", null, null, "too old", 0),
                new SlackApi.HistoryMessage(parent, null, "U1", null, null, "Who owns the pricing page?", 1),
                new SlackApi.HistoryMessage((now - 1800) + ".000100", null, null, "BTRELLO", "bot_message",
                        "Card added: Pricing FAQ", 0)));
        slack.thread(parent, new SlackApi.Message(parent, "U1", null, "Who owns the pricing page?"),
                new SlackApi.Message((now - 3000) + ".000100", "U2", null, "I do"));

        event("{\"type\":\"member_joined_channel\",\"channel\":\"CNEW\",\"user\":\"" + FakeSlackServer.BOT + "\"}");

        assertThat(texts("CNEW")).containsExactly("Who owns the pricing page?", "I do");
        assertThat(jdbc.sql("SELECT count(*) FROM slack_message WHERE channel_id = 'CNEW' AND noise").query(Long.class)
                .single()).isEqualTo(1);
        assertThat(slack.calls("chat.postMessage")).hasSize(1); // the intro, once
        assertThat(slack.calls("chat.postMessage").get(0).body().get("text").getAsString()).startsWith("Hi, I'm Zer0");
    }

    @Test
    void someoneElseJoiningReadsNothingBack() throws Exception {
        slack.history.put("CNEW", List.of(new SlackApi.HistoryMessage(
                (Instant.now().getEpochSecond() - 60) + ".000100", null, "U1", null, null, "hello", 0)));
        event("{\"type\":\"member_joined_channel\",\"channel\":\"CNEW\",\"user\":\"U7\"}");

        assertThat(slack.calls("conversations.history")).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM slack_message").query(Long.class).single()).isZero();
    }

    // ---------------------------------------------------------------- reactions

    @Test
    void aReactionOnZer0sReplyIsRecordedForTheBriefAndItsRemovalForgetsIt() throws Exception {
        event(mention("CMEM", "U1", "1765300500.000100", null, "<@" + FakeSlackServer.BOT + "> refund window?"));
        var turn = jdbc.sql("SELECT id, reply_ts FROM turn").query().singleRow();
        String replyTs = (String) turn.get("reply_ts");

        event(reaction("reaction_added", "U2", "-1", "CMEM", replyTs, FakeSlackServer.BOT));
        event(reaction("reaction_added", "U2", "eyes", "CMEM", "1765300500.000100", "U1")); // not on Zer0's message

        var rows = jdbc.sql("SELECT user_id, reaction, turn_id FROM zer0_reaction").query().listOfRows();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("reaction")).isEqualTo("-1");
        assertThat(rows.get(0).get("user_id")).isEqualTo("U2");
        assertThat(((Number) rows.get(0).get("turn_id")).longValue()).isEqualTo(((Number) turn.get("id")).longValue());

        event(reaction("reaction_removed", "U2", "-1", "CMEM", replyTs, FakeSlackServer.BOT));
        assertThat(jdbc.sql("SELECT count(*) FROM zer0_reaction").query(Long.class).single()).isZero();
        // A reaction is feedback, never a reason to post.
        assertThat(slack.calls("chat.postMessage")).hasSize(1);
    }

    // ---------------------------------------------------------------- context

    @Test
    void theChannelsBriefAndTheThreadsMessagesReachTheModelOnlyInThatChannel() throws Exception {
        jdbc.sql("INSERT INTO channel_brief (channel_id, kind, text) VALUES ('CMEM', 'channel', "
                + "'Purpose: launches of the marketing site. Answer style: short, bullets.')").update();
        jdbc.sql("INSERT INTO channel_brief (channel_id, kind, text) VALUES ('COTHER', 'channel', "
                + "'Purpose: payroll questions.')").update();
        String thread = "1765300600.000100";
        event(message("CMEM", "U1", thread, null, "Do we have the Q3 numbers?"));
        event(message("CMEM", "U2", "1765300601.000100", thread, "Finance sends them on the 5th"));

        event(mention("CMEM", "U1", "1765300602.000100", thread, "<@" + FakeSlackServer.BOT + "> can you check?"));

        String first = Scripted.firstMessages.get(0);
        assertThat(first).contains("Channel brief:").contains("launches of the marketing site")
                .contains("Answer style: short, bullets.").doesNotContain("payroll")
                .contains("<@U1>: Do we have the Q3 numbers?").contains("<@U2>: Finance sends them on the 5th")
                .endsWith("can you check?");
        assertThat(first.indexOf("Channel brief:")).isLessThan(first.indexOf("Do we have the Q3 numbers?"));

        // In another channel only that channel's brief is used.
        event(mention("COTHER", "U1", "1765300700.000100", null, "<@" + FakeSlackServer.BOT + "> salary date?"));
        assertThat(Scripted.firstMessages.get(1)).contains("payroll questions").doesNotContain("marketing site")
                .doesNotContain("Q3 numbers");
    }

    @Test
    void aFailingStoreDoesNotStopTheReply() throws Exception {
        Scripted.failStore = true;
        event(mention("CMEM", "U1", "1765300800.000100", null, "<@" + FakeSlackServer.BOT + "> refund window?"));

        // No memory: only who is asking (SMA-234), then the question.
        assertThat(Scripted.firstMessages).hasSize(1);
        assertThat(Scripted.firstMessages.get(0)).startsWith("Asked by: ").doesNotContain("<background>")
                .endsWith("New question:\nrefund window?");
        var updates = slack.calls("chat.update");
        assertThat(updates.get(updates.size() - 1).body().toString()).contains("Here is the short answer.");
        assertThat(jdbc.sql("SELECT outcome FROM turn").query(String.class).single()).isEqualTo("REPLIED");
        assertThat(jdbc.sql("SELECT count(*) FROM slack_message").query(Long.class).single()).isZero();
    }

    // ---------------------------------------------------------------- helpers

    private List<String> texts(String channel) {
        return jdbc.sql("SELECT text FROM slack_message WHERE channel_id = ? AND NOT noise ORDER BY ts::numeric")
                .param(channel).query(String.class).list();
    }

    private void event(String event) throws Exception {
        String body = "{\"type\":\"event_callback\",\"team_id\":\"T1\",\"event_id\":\"EvMem" + EVENT.incrementAndGet()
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

    private static String mention(String channel, String user, String ts, String threadTs, String text) {
        return "{\"type\":\"app_mention\",\"channel\":\"" + channel + "\",\"user\":\"" + user + "\",\"ts\":\"" + ts
                + "\"" + (threadTs == null ? "" : ",\"thread_ts\":\"" + threadTs + "\"") + ",\"text\":\"" + text
                + "\"}";
    }

    private static String reaction(String type, String user, String name, String channel, String ts, String itemUser) {
        return "{\"type\":\"" + type + "\",\"user\":\"" + user + "\",\"reaction\":\"" + name + "\",\"item_user\":\""
                + itemUser + "\",\"item\":{\"type\":\"message\",\"channel\":\"" + channel + "\",\"ts\":\"" + ts
                + "\"},\"event_ts\":\"" + Instant.now().getEpochSecond() + ".000200\"}";
    }
}
