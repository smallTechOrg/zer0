package com.zer0.proactive;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import com.zer0.memory.ChannelBriefs;
import com.zer0.memory.ChannelMessages;
import com.zer0.slack.AskerAccess;
import com.zer0.slack.ChannelSettings;
import com.zer0.slack.SlackApi;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.FakeSlackServer;
import com.zer0.support.IdentityData;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The Phase 9 world shared by {@link TrackedItemsTest}, {@link NudgesTest} and {@link RoundupsTest} (one Spring
 * context): the real Postgres test database, a fake Slack workspace T1 (tenant smalltech, with an owner so roles
 * decide) and fake tools0 and sales0 MCP servers. Sai (USAI) is linked to a Zer0 account with viewer roles on both
 * agents; Vartika (UVAR) and Ana (UANA) are not linked. Channel C1 is On. The clock is fixed on Wednesday 9 Dec 2026,
 * 15:00 Asia/Kolkata (working hours). Each test builds its own {@link AgentRegistry} so the tool lists it sees are
 * fresh.
 */
@SpringBootTest
@ActiveProfiles("test")
abstract class ProactiveTestBase {

    static final Gson GSON = new Gson();
    static final FakeSlackServer slack;
    static final FakeMcpServer tools0;
    static final FakeMcpServer sales0;

    /** Wednesday 9 Dec 2026, 15:00 in Asia/Kolkata. */
    static final Instant NOW = Instant.parse("2026-12-09T09:30:00Z");

    static {
        try {
            slack = new FakeSlackServer();
            tools0 = new FakeMcpServer();
            sales0 = new FakeMcpServer();
            // Shared by every subclass (one cached Spring context): stopped with the test JVM.
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                slack.close();
                tools0.close();
                sales0.close();
            }));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.slack.signing-secret", () -> "test-signing-secret");
        registry.add("zer0.slack.bot-token", () -> "xoxb-test");
        registry.add("zer0.slack.api-base", slack::apiBase);
        registry.add("zer0.mcp.servers", () -> "tools0=" + tools0.url() + ",sales0=" + sales0.url());
        registry.add("ZER0_MCP_TOKEN_TOOLS0", () -> "t0-mcp");
        registry.add("ZER0_MCP_TOKEN_SALES0", () -> "s0-mcp");
    }

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ChannelMessages messages;

    @Autowired
    ChannelBriefs briefs;

    @Autowired
    ChannelSettings settings;

    @Autowired
    AskerAccess access;

    @Autowired
    SlackApi slackApi;

    String sai;
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    @BeforeEach
    void resetWorld() {
        jdbc.sql("TRUNCATE nudge_post, tracked_item, channel_roundup, tracked_scan, slack_message, channel_brief, "
                + "channel_setting, quiet_thread RESTART IDENTITY CASCADE").update();
        IdentityData.reset(jdbc);
        slack.reset();
        slack.emails.clear();
        slack.names.clear();
        for (FakeMcpServer f : List.of(tools0, sales0)) {
            f.calls.clear();
            f.omitted.clear();
            f.readTools = false;
            f.salesTools = false;
            f.actionTools = false;
            f.linearIssues.clear();
            f.trelloCards.clear();
            f.companies.clear();
            f.dueFollowUps = null;
        }
        tools0.readTools = true;
        sales0.salesTools = true;

        String boss = IdentityData.user(jdbc, "boss@smalltech.in");
        IdentityData.member(jdbc, "smalltech", boss, "owner");
        sai = IdentityData.user(jdbc, "sai@smalltech.in");
        IdentityData.member(jdbc, "smalltech", sai, "member");
        IdentityData.role(jdbc, "smalltech", sai, "tools0", "viewer");
        IdentityData.role(jdbc, "smalltech", sai, "sales0", "viewer");
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech')").update();
        jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES ('T1', 'USAI', ?)").param(sai)
                .update();
        slack.emails.put("USAI", "sai@smalltech.in");
        slack.emails.put("UVAR", "vartika@smalltech.in");
        slack.emails.put("UANA", "ana@smalltech.in");
        slack.names.put("USAI", "Sai");
        slack.names.put("UVAR", "Vartika");
        slack.names.put("UANA", "Ana");
        settings.touch("C1", "T1", "general");
        settings.touch("C2", "T1", "sales");
        clock = Clock.fixed(NOW, ZoneOffset.UTC);
    }

    /** A Slack ts {@code ago} before NOW (n keeps them unique). */
    static String ts(Duration ago, int n) {
        Instant at = NOW.minus(ago);
        return at.getEpochSecond() + "." + String.format("%06d", n);
    }

    /** Stores a person's message (threadTs null = top level). */
    void say(String channel, String ts, String threadTs, String user, String text) {
        messages.store(new ChannelMessages.Message(channel, ts, threadTs, user, null, null, text));
    }

    /** Stores one of Zer0's own replies (a bot message: noise, but its references count). */
    void zer0Says(String channel, String ts, String threadTs, String text) {
        messages.store(new ChannelMessages.Message(channel, ts, threadTs, FakeSlackServer.BOT, FakeSlackServer.BOT_ID,
                null, text));
    }

    /** Writes a channel brief with these open asks, refreshed at {@code updatedAt}. */
    void brief(String channel, List<Map<String, Object>> openAsks, Instant updatedAt) {
        String json = GSON.toJson(Map.of("purpose", "p", "people", List.of(), "topics", List.of(), "open_asks",
                openAsks, "answer_style", "", "text", "Purpose: p"));
        jdbc.sql("""
                INSERT INTO channel_brief (channel_id, kind, brief, text, updated_at)
                VALUES (?, 'channel', CAST(? AS jsonb), 'Purpose: p', ?)
                ON CONFLICT (channel_id) DO UPDATE SET brief = EXCLUDED.brief, updated_at = EXCLUDED.updated_at""")
                .param(channel).param(json).param(updatedAt.atOffset(ZoneOffset.UTC)).update();
    }

    AgentRegistry agents() {
        return new AgentRegistry(List.of(new McpClient("tools0", tools0.url(), "t0-mcp"),
                new McpClient("sales0", sales0.url(), "s0-mcp")), Clock.systemUTC());
    }

    TrackedItems items() {
        return new TrackedItems(jdbc, briefs, slackApi, clock);
    }

    Nudges nudges(TrackedItems items, AgentRegistry agents) {
        return new Nudges(jdbc, items, agents, access, slackApi, settings, clock);
    }

    Roundups roundups(TrackedItems items, Nudges nudges) {
        return new Roundups(jdbc, items, nudges, slackApi, clock);
    }

    /** Moves the fixed clock. */
    void at(Instant now) {
        clock = Clock.fixed(now, ZoneOffset.UTC);
    }

    static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    /** chat.postMessage calls: (channel, thread_ts or null, text). */
    record Post(String channel, String threadTs, String text) {}

    static List<Post> posts() {
        return slack.calls("chat.postMessage").stream().map(c -> new Post(c.body().get("channel").getAsString(),
                c.body().has("thread_ts") ? c.body().get("thread_ts").getAsString() : null,
                c.body().get("text").getAsString())).toList();
    }

    /** A Linear issue as tools0's linear_get_issue returns it. */
    static JsonObject issue(String id, String title, String state, String stateType, Instant updated, String due,
            String assigneeEmail) {
        JsonObject o = new JsonObject();
        o.addProperty("identifier", id);
        o.addProperty("title", title);
        o.addProperty("url", "https://linear.app/smalltech/issue/" + id);
        o.addProperty("state", state);
        o.addProperty("state_type", stateType);
        o.addProperty("updated_at", updated.toString());
        if (due != null) {
            o.addProperty("due_date", due);
        }
        if (assigneeEmail != null) {
            o.addProperty("assignee_email", assigneeEmail);
        }
        return o;
    }
}
