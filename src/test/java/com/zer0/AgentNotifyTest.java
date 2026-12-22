package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.identity.OidcClients;
import com.zer0.slack.AgentNotifier;
import com.zer0.support.FakeSlackServer;
import com.zer0.support.IdentityData;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * POST /api/agents/notify: client authentication as at the token endpoint, agent and tenant scope, recipient checks,
 * the Slack DM (plain text, no injected markup, link buttons, deadline in local time), dedupe and body validation.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AgentNotifyTest {

    static final String PATH = "/api/agents/notify";
    /** Characters that must be form-url-encoded in the Basic header (as code0 does with quote(safe='')). */
    static final String CODE0_SECRET = "c0:secret%with+special/chars-0123456789abcdef";
    static final String SALES0_SECRET = "s0-oidc-secret-1234567890-abcdefghijkl";
    static final FakeSlackServer slack;
    static final com.zer0.support.FakeMcpServer code0Mcp;

    static {
        try {
            slack = new FakeSlackServer();
            code0Mcp = new com.zer0.support.FakeMcpServer();
            code0Mcp.code0Tools = true;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        slack.close();
        code0Mcp.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.mcp.servers", () -> "code0=" + code0Mcp.url());
        registry.add("ZER0_MCP_TOKEN_CODE0", () -> "c0-mcp-test");
        registry.add("zer0.slack.bot-token", () -> "xoxb-test");
        registry.add("zer0.slack.api-base", slack::apiBase);
        registry.add("zer0.identity.oidc-clients", () -> "code0=https://code0.smalltech.in/auth/zer0/callback;"
                + "sales0=https://sales0.smalltech.in/auth/zer0/callback");
        registry.add("ZER0_OIDC_SECRET_CODE0", () -> CODE0_SECRET);
        registry.add("ZER0_OIDC_SECRET_SALES0", () -> SALES0_SECRET);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    com.zer0.log.ConversationLog conversations;

    @Autowired
    OidcClients clients;

    @Autowired
    com.zer0.slack.SlackHandler handler;

    @Autowired
    com.zer0.slack.AgentOrigins origins;

    String ana;
    String owner;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        slack.calls.clear();
        slack.emails.clear();
        slack.flags.clear();
        slack.teams.clear();
        slack.failingChannels.clear();
        jdbc.sql("DELETE FROM conversation WHERE channel_id LIKE 'D%' OR channel_id LIKE 'C%'").update();
        jdbc.sql("DELETE FROM agent_origin").update();
        jdbc.sql("DELETE FROM agent_notify_action").update();
        code0Mcp.calls.clear();
        code0Mcp.results = call -> com.zer0.support.FakeMcpServer.result(JsonParser.parseString(
                "{\"change_id\":\"b_77\",\"plan_version\":2}").getAsJsonObject(), false);
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech')").update();
        owner = IdentityData.user(jdbc, "owner@smalltech.in");
        IdentityData.member(jdbc, "smalltech", owner, "owner");
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "code0", "viewer");
        link("T1", "UANA", ana);
    }

    void link(String team, String slackUser, String userId) {
        jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES (?, ?, ?)").param(team)
                .param(slackUser).param(userId).update();
    }

    static String basic(String id, String secret) {
        String raw = URLEncoder.encode(id, StandardCharsets.UTF_8) + ":" + URLEncoder.encode(secret, StandardCharsets.UTF_8);
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    JsonObject body(String recipient) {
        JsonObject b = new JsonObject();
        b.addProperty("v", 1);
        b.addProperty("agent", "code0");
        b.addProperty("tenant", "smalltech");
        b.addProperty("recipient_sub", recipient);
        b.addProperty("kind", "succeeded");
        b.addProperty("title", "Your build is ready");
        b.addProperty("text", "The habit tracker passed its checks.\nOpen the demo to try it.");
        b.addProperty("url", "https://code0.smalltech.in/b/b_123");
        b.addProperty("demo_url", "https://code0.smalltech.in/apps/b_123/");
        b.add("deadline_at", JsonNull.INSTANCE);
        b.addProperty("dedupe_key", "code0:b_123:" + System.nanoTime());
        return b;
    }

    JsonObject body(String recipient, Consumer<JsonObject> change) {
        JsonObject b = body(recipient);
        change.accept(b);
        return b;
    }

    MockHttpServletResponse send(String auth, String json) throws Exception {
        var b = post(PATH).contentType(MediaType.APPLICATION_JSON).content(json);
        if (auth != null) {
            b.header("Authorization", auth);
        }
        return mvc.perform(b).andReturn().getResponse();
    }

    MockHttpServletResponse send(JsonObject body) throws Exception {
        return send(basic("code0", CODE0_SECRET), body.toString());
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    static void assertNotDelivered(MockHttpServletResponse r, String reason) throws Exception {
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(json(r).get("delivered").getAsBoolean()).isFalse();
        assertThat(json(r).get("reason").getAsString()).isEqualTo(reason);
    }

    static void assertDelivered(MockHttpServletResponse r) throws Exception {
        assertThat(r.getStatus()).isEqualTo(202);
        assertThat(json(r).get("delivered").getAsBoolean()).isTrue();
    }

    List<FakeSlackServer.Call> posts() {
        return slack.calls("chat.postMessage");
    }

    // ---- authentication and scope ----

    @Test
    void clientAuthenticationFailsWithInvalidClient() throws Exception {
        String json = body(ana).toString();
        for (String auth : new String[] {null, basic("code0", "wrong"), basic("code0", CODE0_SECRET + "x"),
                basic("nobody", CODE0_SECRET), basic("sales0", CODE0_SECRET), "Bearer " + CODE0_SECRET, "Basic !!!",
                "Basic " + Base64.getEncoder().encodeToString(("code0:" + CODE0_SECRET).getBytes(StandardCharsets.UTF_8))}) {
            MockHttpServletResponse r = send(auth, json);
            assertThat(r.getStatus()).as(String.valueOf(auth)).isEqualTo(401);
            assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_client");
            assertThat(r.getHeader("WWW-Authenticate")).startsWith("Basic");
        }
        assertThat(slack.calls).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM agent_notification").query(Long.class).single()).isZero();
    }

    @Test
    void anAuthenticatedClientIsDeliveredToTheLinkedSlackAccount() throws Exception {
        MockHttpServletResponse r = send(body(ana));
        assertDelivered(r);
        assertThat(r.getHeader("Cache-Control")).contains("no-store");
        assertThat(slack.calls("conversations.open")).hasSize(1);
        assertThat(slack.calls("conversations.open").get(0).body().get("users").getAsString()).isEqualTo("UANA");
        assertThat(posts()).hasSize(1);
        JsonObject message = posts().get(0).body();
        assertThat(message.get("channel").getAsString()).isEqualTo("DUANA");
        assertThat(message.get("text").getAsString()).isEqualTo("✅ Done: Your build is ready");
        JsonArray blocks = message.getAsJsonArray("blocks");
        JsonObject header = blocks.get(0).getAsJsonObject();
        assertThat(header.get("type").getAsString()).isEqualTo("header");
        assertThat(header.getAsJsonObject("text").get("type").getAsString()).isEqualTo("plain_text");
        assertThat(header.getAsJsonObject("text").get("text").getAsString()).isEqualTo("Your build is ready");
        JsonObject text = blocks.get(1).getAsJsonObject().getAsJsonObject("text");
        assertThat(text.get("type").getAsString()).isEqualTo("plain_text");
        assertThat(text.get("text").getAsString()).isEqualTo("The habit tracker passed its checks.\nOpen the demo to try it.");
        JsonArray buttons = blocks.get(3).getAsJsonObject().getAsJsonArray("elements");
        assertThat(buttons).hasSize(2);
        assertThat(buttons.get(0).getAsJsonObject().get("url").getAsString()).isEqualTo("https://code0.smalltech.in/b/b_123");
        assertThat(buttons.get(1).getAsJsonObject().get("url").getAsString())
                .isEqualTo("https://code0.smalltech.in/apps/b_123/");
        assertThat(jdbc.sql("SELECT outcome FROM agent_notification").query(String.class).single()).isEqualTo("delivered");
    }

    @Test
    void everyLinkedSlackAccountInTheTenantsWorkspaceGetsTheDm() throws Exception {
        link("T1", "UANA2", ana);
        IdentityData.tenant(jdbc, "acme", "Acme");
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T9', 'acme')").update();
        link("T9", "UANAACME", ana);
        assertDelivered(send(body(ana)));
        assertThat(posts()).extracting(c -> c.body().get("channel").getAsString())
                .containsExactlyInAnyOrder("DUANA", "DUANA2");
    }

    @Test
    void theAgentMustBeTheAuthenticatedClient() throws Exception {
        MockHttpServletResponse r = send(body(ana, b -> b.addProperty("agent", "sales0")));
        assertThat(r.getStatus()).isEqualTo(403);
        assertThat(json(r).get("error").getAsString()).isEqualTo("forbidden");
        // sales0's own credentials cannot speak for code0 either.
        assertThat(send(basic("sales0", SALES0_SECRET), body(ana).toString()).getStatus()).isEqualTo(403);
        assertThat(slack.calls).isEmpty();
    }

    @Test
    void theTenantMustBeInTheClientsScope() throws Exception {
        IdentityData.tenant(jdbc, "acme", "Acme");
        jdbc.sql("UPDATE oidc_client SET tenant = 'smalltech' WHERE client_id = 'code0'").update();
        assertThat(send(body(ana, b -> b.addProperty("tenant", "acme"))).getStatus()).isEqualTo(403);
        assertThat(send(body(ana, b -> b.addProperty("tenant", "nowhere"))).getStatus()).isEqualTo(403);
        assertThat(send(body(ana, b -> b.addProperty("tenant", "Not A Slug"))).getStatus()).isEqualTo(403);
        assertDelivered(send(body(ana)));
        // A client without a tenant scope may notify in any existing tenant (as it may sign people in to any).
        jdbc.sql("UPDATE oidc_client SET tenant = NULL WHERE client_id = 'code0'").update();
        assertNotDelivered(send(body(ana, b -> b.addProperty("tenant", "acme"))), "unknown_recipient");
        assertThat(send(body(ana, b -> b.addProperty("tenant", "nowhere"))).getStatus()).isEqualTo(403);
    }

    // ---- recipients ----

    @Test
    void anUnknownRecipientIsNotDelivered() throws Exception {
        assertNotDelivered(send(body("u_nobodyatall0000000000")), "unknown_recipient");
        String stranger = IdentityData.user(jdbc, "stranger@elsewhere.com");
        link("T1", "USTRANGER", stranger);
        assertNotDelivered(send(body(stranger)), "unknown_recipient");
        // A Slack user of a workspace that is not the tenant's, or a guest of the tenant's workspace.
        assertNotDelivered(send(body("slack:T9:UANA")), "unknown_recipient");
        slack.flags.put("UGUEST", "is_restricted");
        slack.emails.put("UGUEST", "guest@smalltech.in");
        assertNotDelivered(send(body("slack:T1:UGUEST")), "unknown_recipient");
        assertThat(posts()).isEmpty();
    }

    @Test
    void aMemberWithoutViewerOnTheAgentHasNoAccess() throws Exception {
        String bo = IdentityData.user(jdbc, "bo@smalltech.in");
        IdentityData.member(jdbc, "smalltech", bo, "admin");
        IdentityData.role(jdbc, "smalltech", bo, "sales0", "admin");
        link("T1", "UBO", bo);
        assertNotDelivered(send(body(bo)), "no_access");
        // A linked Slack sub follows the linked account's roles.
        slack.emails.put("UBO", "bo@smalltech.in");
        assertNotDelivered(send(body("slack:T1:UBO")), "no_access");
        // An unlinked Slack user outside the tenant's domain gets no roles.
        slack.emails.put("UGMAIL", "someone@gmail.com");
        assertNotDelivered(send(body("slack:T1:UGMAIL")), "no_access");
        assertThat(posts()).isEmpty();
    }

    @Test
    void aRecipientWithoutASlackLinkInTheTenantIsNotDelivered() throws Exception {
        String cy = IdentityData.user(jdbc, "cy@smalltech.in");
        IdentityData.member(jdbc, "smalltech", cy, "member");
        IdentityData.role(jdbc, "smalltech", cy, "code0", "editor");
        assertNotDelivered(send(body(cy)), "no_slack_link");
        // A link in another tenant's workspace does not count.
        IdentityData.tenant(jdbc, "acme", "Acme");
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T9', 'acme')").update();
        link("T9", "UCY", cy);
        assertNotDelivered(send(body(cy)), "no_slack_link");
        assertThat(posts()).isEmpty();
    }

    @Test
    void aSlackSubIsDeliveredToThatSlackUser() throws Exception {
        link("T1", "UANA2", ana);
        slack.emails.put("UANA2", "ana@smalltech.in");
        assertDelivered(send(body("slack:T1:UANA2")));
        assertThat(posts()).extracting(c -> c.body().get("channel").getAsString()).containsExactly("DUANA2");
        // An unlinked member of the tenant's domain gets the default roles; with code0 among them, a DM.
        jdbc.sql("INSERT INTO tenant_default_role (tenant, agent, role) VALUES ('smalltech', 'code0', 'viewer')").update();
        slack.emails.put("UNEW", "new@smalltech.in");
        assertDelivered(send(body("slack:T1:UNEW")));
        assertThat(posts()).extracting(c -> c.body().get("channel").getAsString()).containsExactly("DUANA2", "DUNEW");
    }

    // ---- dedupe ----

    @Test
    void aDedupeKeySeenInTheLast24HoursIsAnsweredAsTheFirstAndNotSentAgain() throws Exception {
        JsonObject first = body(ana, b -> b.addProperty("dedupe_key", "code0:b_1:7"));
        assertDelivered(send(first));
        assertDelivered(send(first));
        assertDelivered(send(body(ana, b -> {
            b.addProperty("dedupe_key", "code0:b_1:7");
            b.addProperty("title", "Something else");
        })));
        assertThat(posts()).hasSize(1);

        // A first answer "not delivered" is repeated too.
        JsonObject unknown = body("u_nobodyatall0000000000", b -> b.addProperty("dedupe_key", "code0:b_2:1"));
        assertNotDelivered(send(unknown), "unknown_recipient");
        assertNotDelivered(send(unknown), "unknown_recipient");

        // The same key from another agent is another notification.
        IdentityData.role(jdbc, "smalltech", ana, "sales0", "viewer");
        assertDelivered(send(basic("sales0", SALES0_SECRET), body(ana, b -> {
            b.addProperty("agent", "sales0");
            b.addProperty("dedupe_key", "code0:b_1:7");
        }).toString()));
        assertThat(posts()).hasSize(2);

        // After 24 hours the key is new again.
        jdbc.sql("UPDATE agent_notification SET created_at = now() - interval '25 hours' WHERE agent = 'code0'").update();
        assertDelivered(send(first));
        assertThat(posts()).hasSize(3);
    }

    @Test
    void aFailedSlackDeliveryIsRetryableAndNotRemembered() throws Exception {
        slack.failingChannels.add("DUANA");
        JsonObject b = body(ana, x -> x.addProperty("dedupe_key", "code0:b_9:3"));
        MockHttpServletResponse r = send(b);
        assertThat(r.getStatus()).isEqualTo(503);
        assertThat(json(r).get("delivered").getAsBoolean()).isFalse();
        assertThat(jdbc.sql("SELECT count(*) FROM agent_notification").query(Long.class).single()).isZero();
        slack.failingChannels.clear();
        assertDelivered(send(b));
        assertThat(slack.calls("chat.postMessage")).hasSize(2);
    }

    // ---- rendering ----

    @Test
    void theAgentCannotInjectSlackMarkupOrMentions() throws Exception {
        String title = "<!channel> *urgent* <@U999> <https://evil.example|click> & more";
        String text = "Hi <!here>, see <https://evil.example|this> _now_ `x` ‮gnp.exe\u0007\nline two";
        assertDelivered(send(body(ana, b -> {
            b.addProperty("title", title);
            b.addProperty("text", text);
        })));
        JsonObject message = posts().get(0).body();
        assertThat(message.get("text").getAsString())
                .isEqualTo("✅ Done: &lt;!channel&gt; *urgent* &lt;@U999&gt; &lt;https://evil.example|click&gt; &amp; more");
        JsonArray blocks = message.getAsJsonArray("blocks");
        // The agent's words are only ever plain_text, which Slack never parses for mentions, links or formatting.
        assertThat(blocks.get(0).getAsJsonObject().getAsJsonObject("text").get("type").getAsString())
                .isEqualTo("plain_text");
        assertThat(blocks.get(0).getAsJsonObject().getAsJsonObject("text").get("text").getAsString()).isEqualTo(title);
        JsonObject section = blocks.get(1).getAsJsonObject().getAsJsonObject("text");
        assertThat(section.get("type").getAsString()).isEqualTo("plain_text");
        assertThat(section.get("text").getAsString())
                .isEqualTo("Hi <!here>, see <https://evil.example|this> _now_ `x`  gnp.exe \nline two");
        for (String mrkdwn : mrkdwnTexts(blocks)) {
            assertThat(mrkdwn).doesNotContain("<!channel>", "<!here>", "<@U999>", "evil.example");
        }
        // Newlines cannot break the title out of its header.
        assertDelivered(send(body(ana, b -> b.addProperty("title", "one\ntwo\r\nthree"))));
        assertThat(posts().get(1).body().getAsJsonArray("blocks").get(0).getAsJsonObject().getAsJsonObject("text")
                .get("text").getAsString()).isEqualTo("one two three");
    }

    static List<String> mrkdwnTexts(JsonElement e) {
        List<String> out = new ArrayList<>();
        if (e instanceof JsonObject o) {
            if (o.has("type") && "mrkdwn".equals(o.get("type").getAsString())) {
                out.add(o.get("text").getAsString());
            }
            o.entrySet().forEach(x -> out.addAll(mrkdwnTexts(x.getValue())));
        } else if (e instanceof JsonArray a) {
            a.forEach(x -> out.addAll(mrkdwnTexts(x)));
        }
        return out;
    }

    @Test
    void aNeedsYouDeadlineIsShownInTheReadersLocalTime() throws Exception {
        assertDelivered(send(body(ana, b -> {
            b.addProperty("kind", "needs_you");
            b.addProperty("deadline_at", "2026-12-04T15:10:00Z");
            b.add("demo_url", JsonNull.INSTANCE);
        })));
        JsonArray blocks = posts().get(0).body().getAsJsonArray("blocks");
        long epoch = Instant.parse("2026-12-04T15:10:00Z").getEpochSecond();
        assertThat(mrkdwnTexts(blocks)).containsExactly("✋ Needs you · from code0 · answer by <!date^" + epoch
                + "^{date_short_pretty} at {time}|2026-12-04 15:10 UTC>");
        JsonArray buttons = blocks.get(3).getAsJsonObject().getAsJsonArray("elements");
        assertThat(buttons).hasSize(1);
        assertThat(buttons.get(0).getAsJsonObject().getAsJsonObject("text").get("text").getAsString())
                .isEqualTo("Answer in code0");
    }

    // ---- validation ----

    @Test
    void aBadBodyIs400() throws Exception {
        List<Consumer<JsonObject>> bad = List.of(
                b -> b.addProperty("v", 2),
                b -> b.remove("v"),
                b -> b.addProperty("kind", "other"),
                b -> b.remove("kind"),
                b -> b.addProperty("title", "x".repeat(151)),
                b -> b.addProperty("title", "  "),
                b -> b.addProperty("title", 5),
                b -> b.addProperty("text", "x".repeat(1001)),
                b -> b.remove("text"),
                b -> b.addProperty("url", "http://code0.smalltech.in/b/1"),
                b -> b.addProperty("url", "javascript:alert(1)"),
                b -> b.addProperty("url", "https://user:pw@code0.smalltech.in/b/1"),
                b -> b.addProperty("demo_url", "ftp://x.example/"),
                b -> b.addProperty("demo_url", 3),
                b -> b.addProperty("deadline_at", "2026-12-04T15:10:00Z"),
                b -> {
                    b.addProperty("kind", "needs_you");
                    b.addProperty("deadline_at", "tomorrow");
                },
                b -> b.addProperty("recipient_sub", "ana@smalltech.in"),
                b -> b.addProperty("recipient_sub", "slack:T1"),
                b -> b.remove("dedupe_key"),
                b -> b.addProperty("dedupe_key", "has spaces"),
                b -> b.addProperty("dedupe_key", "k".repeat(201)),
                b -> b.remove("tenant"),
                b -> b.addProperty("ref", "has space"),
                b -> b.addProperty("ref", "r".repeat(101)),
                b -> b.addProperty("ref", 5),
                b -> b.addProperty("ref", ""));
        for (Consumer<JsonObject> change : bad) {
            JsonObject b = body(ana, change);
            MockHttpServletResponse r = send(b);
            assertThat(r.getStatus()).as(b.toString()).isEqualTo(400);
            assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_request");
        }
        for (String raw : new String[] {"", "not json", "[1,2]", "{\"v\":1", "x".repeat(20_000)}) {
            assertThat(send(basic("code0", CODE0_SECRET), raw).getStatus()).as(raw).isEqualTo(400);
        }
        assertThat(slack.calls).isEmpty();
        // The limits themselves are fine (counted in characters, so emoji count once).
        assertDelivered(send(body(ana, b -> {
            b.addProperty("title", "🚀".repeat(150));
            b.addProperty("text", "y".repeat(1000));
        })));
    }

    // ---- the DM conversation (a reply to the notification) ----

    long dmTurns() {
        return jdbc.sql("SELECT count(*) FROM turn t JOIN conversation c ON c.id = t.conversation_id "
                + "WHERE c.channel_id = 'DUANA'").query(Long.class).single();
    }

    @Test
    void aDeliveredNotificationIsContextForTheReplyInThatDm() throws Exception {
        assertDelivered(send(body(ana, b -> {
            b.addProperty("kind", "needs_you");
            b.addProperty("title", "Approve the plan for b_77");
            b.addProperty("text", "code0 wants to change the habit tracker.");
            b.add("demo_url", JsonNull.INSTANCE);
        })));
        // What Slack DM handling reads for a reply: the DM's conversation (empty thread key) and its history.
        long conversation = conversations.conversation("DUANA", "", true, null);
        var history = conversations.history(conversation, 10);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).reply()).contains("Needs you: Approve the plan for b_77")
                .contains("code0 wants to change the habit tracker.").contains("https://code0.smalltech.in/b/b_123");
        assertThat(history.get(0).question()).contains("Zer0 sent you this notification").contains("no question was asked");
        assertThat(jdbc.sql("SELECT slack_user_id FROM turn").query(String.class).optional()).isEmpty();
        assertThat(jdbc.sql("SELECT cost_usd FROM turn").query(java.math.BigDecimal.class).single().signum()).isZero();
    }

    @Test
    void aFailedPostRecordsNothingAndADedupeRepeatRecordsOnce() throws Exception {
        slack.failingChannels.add("DUANA");
        JsonObject b = body(ana, x -> x.addProperty("dedupe_key", "code0:b_5:1"));
        assertThat(send(b).getStatus()).isEqualTo(503);
        assertThat(dmTurns()).isZero();
        slack.failingChannels.clear();
        assertDelivered(send(b));
        assertDelivered(send(b));
        assertThat(dmTurns()).isEqualTo(1);
    }

    @Test
    void theRememberedTextIsCappedAndAFailureToKeepItDoesNotUndeliver() throws Exception {
        assertThat(AgentNotifier.memo(new AgentNotifier.Notification("code0", "smalltech", ana, "failed", "t",
                "x".repeat(1000), "https://code0.smalltech.in/b/1", null, null, "k")).length()).isLessThanOrEqualTo(1200);
        jdbc.sql("ALTER TABLE turn RENAME TO turn_tmp").update();
        try {
            assertDelivered(send(body(ana)));
        } finally {
            jdbc.sql("ALTER TABLE turn_tmp RENAME TO turn").update();
        }
        assertThat(posts()).hasSize(1);
    }

    // ---- delivery in the thread where the work was asked ----

    void origin(String ref, String channel, String thread, String slackUser) {
        origins.record(new com.zer0.slack.AgentOrigins.Origin("code0", ref, "smalltech", "T1", channel, thread,
                slackUser));
    }

    JsonObject withRef(String recipient, String ref) {
        return body(recipient, b -> b.addProperty("ref", ref));
    }

    long turnsIn(String channel, String thread) {
        return jdbc.sql("SELECT count(*) FROM turn t JOIN conversation c ON c.id = t.conversation_id "
                + "WHERE c.channel_id = ? AND c.thread_ts = ?").param(channel).param(thread).query(Long.class).single();
    }

    @Test
    void aNotificationWithTheRefOfWorkAskedInAChannelThreadIsPostedInThatThreadAndPingsTheAsker() throws Exception {
        origin("b_5h4auxu2uz", "CPUB", "1700.100", "UANA");
        assertDelivered(send(withRef(ana, "b_5h4auxu2uz")));

        assertThat(slack.calls("conversations.open")).isEmpty();
        assertThat(posts()).hasSize(1);
        JsonObject message = posts().get(0).body();
        assertThat(message.get("channel").getAsString()).isEqualTo("CPUB");
        assertThat(message.get("thread_ts").getAsString()).isEqualTo("1700.100");
        assertThat(message.get("text").getAsString()).isEqualTo("<@UANA> ✅ Done: Your build is ready");
        JsonArray blocks = message.getAsJsonArray("blocks");
        JsonObject ping = blocks.get(0).getAsJsonObject();
        assertThat(ping.get("type").getAsString()).isEqualTo("context");
        assertThat(ping.getAsJsonArray("elements").get(0).getAsJsonObject().get("text").getAsString()).isEqualTo("<@UANA>");
        // The agent's own text stays plain_text.
        assertThat(blocks.get(1).getAsJsonObject().get("type").getAsString()).isEqualTo("header");
        assertThat(blocks.get(2).getAsJsonObject().getAsJsonObject("text").get("type").getAsString()).isEqualTo("plain_text");
        // "approve it" in that thread reaches the agent with the notification as context.
        var history = conversations.history(conversations.conversation("CPUB", "1700.100", false, null), 10);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).reply()).contains("Done: Your build is ready");
        assertThat(turnsIn("DUANA", "")).isZero();
    }

    @Test
    void workAskedInADmIsPostedInThatDmAtTopLevelOrInItsThread() throws Exception {
        origin("b_dm1", "DUANA", "", "UANA");
        origin("b_dm2", "DUANA", "1800.200", "UANA");
        assertDelivered(send(withRef(ana, "b_dm1")));
        assertDelivered(send(withRef(ana, "b_dm2")));

        assertThat(slack.calls("conversations.open")).isEmpty();
        assertThat(posts()).hasSize(2);
        assertThat(posts().get(0).body().has("thread_ts")).isFalse();
        assertThat(posts().get(0).body().get("channel").getAsString()).isEqualTo("DUANA");
        assertThat(posts().get(1).body().get("thread_ts").getAsString()).isEqualTo("1800.200");
        assertThat(turnsIn("DUANA", "")).isEqualTo(1);
        assertThat(turnsIn("DUANA", "1800.200")).isEqualTo(1);
    }

    @Test
    void aSlackSubRecipientMatchesTheOriginAskerDirectly() throws Exception {
        origin("b_s1", "CPUB", "1700.100", "UANA");
        assertDelivered(send(withRef("slack:T1:UANA", "b_s1")));
        assertThat(posts().get(0).body().get("channel").getAsString()).isEqualTo("CPUB");
    }

    @Test
    void withoutARefAnUnknownRefOrAnotherRecipientTheDmIsUsedAsBefore() throws Exception {
        origin("b_x", "CPUB", "1700.100", "UANA");
        assertDelivered(send(body(ana)));                                  // no ref
        assertDelivered(send(withRef(ana, "b_unknown")));                  // no origin for that ref
        String bob = IdentityData.user(jdbc, "bob@smalltech.in");
        IdentityData.member(jdbc, "smalltech", bob, "member");
        IdentityData.role(jdbc, "smalltech", bob, "code0", "viewer");
        link("T1", "UBOB", bob);
        assertDelivered(send(withRef(bob, "b_x")));                        // bob is not who asked
        origin("b_other", "CPUB", "1700.100", "UANA");
        jdbc.sql("UPDATE agent_origin SET slack_team = 'T2' WHERE ref = 'b_other'").update();
        assertDelivered(send(withRef(ana, "b_other")));                    // same user id, other workspace
        assertThat(posts()).hasSize(4);
        assertThat(posts().stream().map(c -> c.body().get("channel").getAsString()))
                .containsExactly("DUANA", "DUANA", "DUBOB", "DUANA");
        assertThat(turnsIn("CPUB", "1700.100")).isZero();
    }

    @Test
    void anOriginOfAnotherTenantOrAgentIsNeverUsed() throws Exception {
        origins.record(new com.zer0.slack.AgentOrigins.Origin("code0", "b_t", "othertenant", "T1", "CPUB", "1.1", "UANA"));
        origins.record(new com.zer0.slack.AgentOrigins.Origin("sales0", "b_a", "smalltech", "T1", "CPUB", "1.1", "UANA"));
        assertDelivered(send(withRef(ana, "b_t")));
        assertDelivered(send(withRef(ana, "b_a")));
        assertThat(posts().stream().map(c -> c.body().get("channel").getAsString())).containsExactly("DUANA", "DUANA");
    }

    @Test
    void ifThePostInTheThreadFailsTheDmIsSentAndTheAnswerIsStill202() throws Exception {
        origin("b_f", "CGONE", "1700.100", "UANA");
        slack.failingChannels.add("CGONE");
        assertDelivered(send(withRef(ana, "b_f")));
        assertThat(posts()).hasSize(2); // the failed attempt (recorded by the fake) and the DM
        assertThat(posts().get(1).body().get("channel").getAsString()).isEqualTo("DUANA");
        assertThat(turnsIn("CGONE", "1700.100")).isZero();
        assertThat(dmTurns()).isEqualTo(1);
    }

    @Test
    void aDedupeRepeatDoesNotPostInTheThreadTwice() throws Exception {
        origin("b_d", "CPUB", "1700.100", "UANA");
        JsonObject b = withRef(ana, "b_d");
        assertDelivered(send(b));
        assertDelivered(send(b));
        assertThat(posts()).hasSize(1);
        assertThat(turnsIn("CPUB", "1700.100")).isEqualTo(1);
    }

    @Test
    void theOriginIsReadFromTheStartToolsResultAndOldOnesArePruned() {
        var change = JsonParser.parseString("{\"change_id\":\"b_5h4auxu2uz\",\"repo\":\"acme/app\"}").getAsJsonObject();
        var build = JsonParser.parseString("{\"build_id\":\"b_123\"}").getAsJsonObject();
        assertThat(com.zer0.slack.AgentOrigins.startedRef("code0", "start_repo_change", change)).isEqualTo("b_5h4auxu2uz");
        assertThat(com.zer0.slack.AgentOrigins.startedRef("code0", "start_build", build)).isEqualTo("b_123");
        // Other tools, other agents, a missing or odd id: no origin.
        assertThat(com.zer0.slack.AgentOrigins.startedRef("code0", "get_status", build)).isNull();
        assertThat(com.zer0.slack.AgentOrigins.startedRef("code0", "start_build", change)).isNull();
        assertThat(com.zer0.slack.AgentOrigins.startedRef("tools0", "start_build", build)).isNull();
        assertThat(com.zer0.slack.AgentOrigins.startedRef("code0", "start_build", null)).isNull();
        assertThat(com.zer0.slack.AgentOrigins.startedRef("code0", "start_build",
                JsonParser.parseString("{\"build_id\":\"a b\"}").getAsJsonObject())).isNull();

        origin("b_old", "CPUB", "1.1", "UANA");
        jdbc.sql("UPDATE agent_origin SET created_at = now() - interval '31 days'").update();
        assertThat(origins.find("code0", "b_old", "smalltech")).isEmpty();
        origin("b_new", "CPUB", "1.1", "UANA");
        assertThat(origins.find("code0", "b_new", "smalltech")).isPresent();
        assertThat(jdbc.sql("SELECT count(*) FROM agent_origin").query(Long.class).single()).isEqualTo(1); // pruned
    }

    // ---- the action button (approve right in Slack) ----

    JsonObject needsYouWithAction(String recipient, Consumer<JsonObject> change) {
        return body(recipient, b -> {
            b.addProperty("kind", "needs_you");
            b.add("demo_url", JsonNull.INSTANCE);
            JsonObject action = new JsonObject();
            action.addProperty("tool", "approve_repo_change");
            action.addProperty("label", "Approve plan");
            JsonObject args = new JsonObject();
            args.addProperty("change_id", "b_77");
            args.addProperty("plan_version", 2);
            action.add("args", args);
            b.add("action", action);
            change.accept(b);
        });
    }

    void editor(String userId) {
        jdbc.sql("DELETE FROM agent_role WHERE user_id = ? AND agent = 'code0'").param(userId).update();
        IdentityData.role(jdbc, "smalltech", userId, "code0", "editor");
    }

    JsonObject actionButton() {
        for (var block : posts().get(0).body().getAsJsonArray("blocks")) {
            JsonObject o = block.getAsJsonObject();
            if ("actions".equals(o.get("type").getAsString())) {
                for (var e : o.getAsJsonArray("elements")) {
                    if (e.getAsJsonObject().has("value")) {
                        return e.getAsJsonObject();
                    }
                }
            }
        }
        return null;
    }

    /** A press as Slack sends it, carrying the message it was on. */
    void press(String user, JsonObject button, JsonObject message) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "block_actions");
        JsonObject u = new JsonObject();
        u.addProperty("id", user);
        payload.add("user", u);
        JsonObject team = new JsonObject();
        team.addProperty("id", "T1");
        payload.add("team", team);
        JsonObject ch = new JsonObject();
        ch.addProperty("id", message.get("channel").getAsString());
        payload.add("channel", ch);
        JsonObject container = new JsonObject();
        container.addProperty("message_ts", "1999.001");
        payload.add("container", container);
        JsonObject m = new JsonObject();
        m.addProperty("ts", "1999.001");
        m.addProperty("text", message.get("text").getAsString());
        m.add("blocks", message.get("blocks"));
        payload.add("message", m);
        JsonObject a = new JsonObject();
        a.addProperty("action_id", button.get("action_id").getAsString());
        a.addProperty("value", button.get("value").getAsString());
        JsonArray as = new JsonArray();
        as.add(a);
        payload.add("actions", as);
        handler.interaction(payload);
    }

    @Test
    void anActionRendersAPrimaryButtonAndIsRememberedForTheReply() throws Exception {
        assertDelivered(send(needsYouWithAction(ana, b -> {})));
        JsonObject button = actionButton();
        assertThat(button.get("action_id").getAsString()).isEqualTo(AgentNotifier.ACT_ACTION);
        assertThat(button.getAsJsonObject("text").get("text").getAsString()).isEqualTo("Approve plan");
        assertThat(button.get("style").getAsString()).isEqualTo("primary");
        assertThat(jdbc.sql("SELECT count(*) FROM agent_notify_action WHERE status = 'PENDING'").query(Long.class)
                .single()).isEqualTo(1);
        var history = conversations.history(conversations.conversation("DUANA", "", true, null), 10);
        assertThat(history.get(0).reply()).contains("code0__approve_repo_change").contains("b_77")
                .contains("plan_version\":2");
    }

    @Test
    void aBadOrForeignActionIs400() throws Exception {
        List<Consumer<JsonObject>> bad = List.of(
                b -> b.getAsJsonObject("action").addProperty("tool", "publish_repo_change"), // not allowlisted
                b -> b.getAsJsonObject("action").addProperty("tool", "drop_everything"),
                b -> b.getAsJsonObject("action").addProperty("label", "x".repeat(31)),
                b -> b.getAsJsonObject("action").addProperty("label", ""),
                b -> b.getAsJsonObject("action").add("args", new JsonArray()),
                b -> b.getAsJsonObject("action").getAsJsonObject("args").add("n", new JsonArray()),
                b -> b.getAsJsonObject("action").getAsJsonObject("args").addProperty("n", 1.5),
                b -> {
                    for (int i = 0; i < 4; i++) {
                        b.getAsJsonObject("action").getAsJsonObject("args").addProperty("k" + i, "v");
                    }
                },
                b -> b.getAsJsonObject("action").addProperty("extra", "x"),
                b -> b.addProperty("action", "approve"),
                b -> b.addProperty("kind", "succeeded")); // an action is for needs_you only
        for (Consumer<JsonObject> change : bad) {
            JsonObject b = needsYouWithAction(ana, change);
            MockHttpServletResponse r = send(b);
            assertThat(r.getStatus()).as(b.toString()).isEqualTo(400);
        }
        // Another agent's tool: sales0 is a client too, but approve_repo_change is code0's and not in sales0's registry.
        JsonObject b = needsYouWithAction(ana, x -> x.addProperty("agent", "sales0"));
        assertThat(send(basic("sales0", SALES0_SECRET), b.toString()).getStatus()).isEqualTo(400);
        assertThat(slack.calls).isEmpty();
    }

    @Test
    void theRecipientsClickRunsTheToolOnceAsThemAndTheMessageShowsWhoApproved() throws Exception {
        editor(ana);
        assertDelivered(send(needsYouWithAction(ana, b -> {})));
        JsonObject message = posts().get(0).body();
        JsonObject button = actionButton();
        press("UANA", button, message);
        press("UANA", button, message); // a double click

        assertThat(code0Mcp.calls.stream().filter(c -> c.tool().equals("approve_repo_change"))).singleElement()
                .satisfies(c -> {
                    assertThat(c.arguments().get("change_id").getAsString()).isEqualTo("b_77");
                    assertThat(c.arguments().get("plan_version").getAsInt()).isEqualTo(2);
                    assertThat(c.identity()).isNotBlank(); // as the person who clicked
                });
        var updates = slack.calls("chat.update");
        assertThat(updates).hasSize(1);
        String blocks = updates.get(0).body().get("blocks").toString();
        assertThat(blocks).contains("Approved by <@UANA> — code0 is making the change")
                .doesNotContain(AgentNotifier.ACT_ACTION).contains("Answer in code0");
        assertThat(jdbc.sql("SELECT status FROM agent_notify_action").query(String.class).single()).isEqualTo("DONE");
    }

    @Test
    void anotherUserCannotUseTheButtonAndAnUnauthorisedRecipientKeepsIt() throws Exception {
        editor(ana);
        String bob = IdentityData.user(jdbc, "bob@smalltech.in");
        IdentityData.member(jdbc, "smalltech", bob, "member");
        IdentityData.role(jdbc, "smalltech", bob, "code0", "editor");
        link("T1", "UBOB", bob);
        assertDelivered(send(needsYouWithAction(ana, b -> {})));
        press("UBOB", actionButton(), posts().get(0).body());
        assertThat(code0Mcp.calls.stream().filter(c -> c.tool().equals("approve_repo_change"))).isEmpty();
        assertThat(slack.calls("chat.postEphemeral").get(0).body().get("text").getAsString())
                .isEqualTo("Only <@UANA> can use this button.");
        assertThat(slack.calls("chat.update")).isEmpty();
        // The tool refuses (e.g. the plan changed): the reason is shown to the person alone and the button stays.
        code0Mcp.results = call -> com.zer0.support.FakeMcpServer.result(JsonParser.parseString(
                "{\"error\":\"The plan changed; ask for the new one.\"}").getAsJsonObject(), true);
        press("UANA", actionButton(), posts().get(0).body());
        assertThat(slack.calls("chat.postEphemeral").get(1).body().get("text").getAsString())
                .contains("The plan changed");
        assertThat(slack.calls("chat.update")).isEmpty();
        assertThat(jdbc.sql("SELECT status FROM agent_notify_action").query(String.class).single()).isEqualTo("PENDING");
    }
}
