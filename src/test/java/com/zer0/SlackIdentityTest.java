package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.zer0.agent.LlmClient;
import com.zer0.identity.SigningKeys;
import com.zer0.slack.SlackSignature;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.FakeSlackServer;
import com.zer0.support.IdentityData;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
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
 * Identity on MCP calls (contract section A) and role-based agent offering for Slack questions: the asker is linked
 * by Slack email, only agents they have a role for are offered, each call carries an X-Zer0-Identity token for
 * that agent, and people without a linked account get a sign-in hint.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(SlackIdentityTest.AskEveryAgent.class)
class SlackIdentityTest {

    static final String SECRET = "test-signing-secret";
    static final FakeSlackServer slack;
    static final FakeMcpServer tools0;
    static final FakeMcpServer sales0;
    static final AtomicInteger ids = new AtomicInteger();

    static {
        try {
            slack = new FakeSlackServer();
            tools0 = new FakeMcpServer();
            sales0 = new FakeMcpServer();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        slack.close();
        tools0.close();
        sales0.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.slack.signing-secret", () -> SECRET);
        registry.add("zer0.slack.bot-token", () -> "xoxb-test");
        registry.add("zer0.slack.api-base", slack::apiBase);
        registry.add("zer0.model.anthropic-api-key", () -> "unused");
        registry.add("zer0.mcp.servers", () -> "tools0=" + tools0.url() + ",sales0=" + sales0.url());
        registry.add("ZER0_MCP_TOKEN_TOOLS0", () -> "t0-mcp");
        registry.add("ZER0_MCP_TOKEN_SALES0", () -> "s0-mcp");
        // The legacy list would allow nobody on sales0; it only matters while the tenant has no owner.
        registry.add("ZER0_AGENT_USERS_SALES0", () -> "ULEGACY");
    }

    /** A model that asks every agent it is offered, once, then replies. Records what it was offered. */
    @TestConfiguration
    static class AskEveryAgent {
        static final List<List<String>> offered = new CopyOnWriteArrayList<>();
        static final List<String> prompts = new CopyOnWriteArrayList<>();

        @Bean
        @Primary
        LlmClient everyAgent() {
            return new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    offered.add(tools.stream().map(ToolSpec::name).toList());
                    prompts.add(systemPrompt);
                    return new LlmSession() {
                        @Override
                        public LlmTurn send(String userText) {
                            List<ToolCall> calls = new ArrayList<>();
                            for (ToolSpec t : tools) {
                                if (t.name().endsWith("__ask_docs")) {
                                    calls.add(new ToolCall("c" + calls.size(), t.name(), Map.of("question", userText)));
                                }
                            }
                            return calls.isEmpty() ? new LlmTurn(StopReason.END_TURN, "I can't reach any agent.", List.of(),
                                    10, 1, "end_turn") : new LlmTurn(StopReason.TOOL_USE, "", calls, 10, 1, "tool_use");
                        }

                        @Override
                        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                            return new LlmTurn(StopReason.END_TURN, "Done.", List.of(), 10, 1, "end_turn");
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

    @Autowired
    SigningKeys keys;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE feedback, turn, conversation RESTART IDENTITY CASCADE").update();
        IdentityData.reset(jdbc);
        slack.calls.clear();
        slack.emails.clear();
        tools0.calls.clear();
        sales0.calls.clear();
        AskEveryAgent.offered.clear();
        AskEveryAgent.prompts.clear();
    }

    /** Makes roles decide for smalltech: it gets an owner (not the asker). */
    void roleMode() {
        String boss = IdentityData.user(jdbc, "boss@smalltech.in");
        IdentityData.member(jdbc, "smalltech", boss, "owner");
    }

    /** A fresh Slack user id, so the per-person caches of one test do not affect another. */
    static String slackUser() {
        return "UT" + ids.incrementAndGet();
    }

    void ask(String team, String user, String text) throws Exception {
        String event = "{\"type\":\"app_mention\",\"channel\":\"CPUB\",\"user\":\"" + user + "\",\"ts\":\""
                + ids.incrementAndGet() + ".1\",\"text\":\"<@" + FakeSlackServer.BOT + "> " + text + "\"}";
        String body = "{\"type\":\"event_callback\",\"event_id\":\"Ev" + ids.incrementAndGet() + "\""
                + (team == null ? "" : ",\"team_id\":\"" + team + "\"") + ",\"event\":" + event + "}";
        send("/slack/events", body, MediaType.APPLICATION_JSON_VALUE);
    }

    void send(String path, String body, String contentType) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        mvc.perform(post(path).contentType(contentType).content(body).header(SlackSignature.TIMESTAMP_HEADER, ts)
                .header(SlackSignature.SIGNATURE_HEADER, SlackSignature.sign(SECRET, ts, body.getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isOk());
    }

    JWTClaimsSet verified(String token) throws Exception {
        SignedJWT jwt = SignedJWT.parse(token);
        assertThat(jwt.getHeader().getKeyID()).isEqualTo(keys.keyId());
        assertThat(jwt.verify(new RSASSAVerifier(keys.publicKey()))).isTrue();
        return jwt.getJWTClaimsSet();
    }

    List<FakeSlackServer.Call> hints() {
        return slack.calls("chat.postEphemeral").stream()
                .filter(c -> c.body().get("text").getAsString().contains("sign in once")).toList();
    }

    @Test
    void eachAgentCallCarriesAFreshIdentityTokenForThatAgent() throws Exception {
        roleMode();
        String u = slackUser();
        String ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "tools0", "viewer");
        IdentityData.role(jdbc, "smalltech", ana, "sales0", "editor");
        slack.emails.put(u, "Ana@SmallTech.in");

        ask("T1", u, "how are sales?");

        assertThat(AskEveryAgent.offered.get(0)).contains("tools0__ask_docs", "sales0__ask_docs");
        assertThat(tools0.calls).hasSize(1);
        assertThat(sales0.calls).hasSize(1);
        // The service token is still sent, next to the identity.
        assertThat(tools0.calls.get(0).authorization()).isEqualTo("Bearer t0-mcp");
        assertThat(sales0.calls.get(0).authorization()).isEqualTo("Bearer s0-mcp");

        JWTClaimsSet t = verified(tools0.calls.get(0).identity());
        JWTClaimsSet s = verified(sales0.calls.get(0).identity());
        assertThat(t.getAudience()).containsExactly("tools0");
        assertThat(t.getStringListClaim("roles")).containsExactly("viewer");
        assertThat(s.getAudience()).containsExactly("sales0");
        assertThat(s.getStringListClaim("roles")).containsExactly("editor");
        for (JWTClaimsSet c : List.of(t, s)) {
            assertThat(c.getIssuer()).isEqualTo("http://zer0.test");
            assertThat(c.getSubject()).isEqualTo(ana);
            assertThat(c.getStringClaim("email")).isEqualTo("ana@smalltech.in");
            assertThat(c.getStringClaim("name")).isEqualTo("ana");
            assertThat(c.getStringClaim("tenant")).isEqualTo("smalltech");
            assertThat(c.getStringClaim("slack_user_id")).isEqualTo(u);
            assertThat(c.getStringClaim("typ")).isEqualTo("zer0-identity");
            assertThat(c.getJWTID()).isNotBlank();
            long life = (c.getExpirationTime().getTime() - c.getIssueTime().getTime()) / 1000;
            assertThat(life).isPositive().isLessThanOrEqualTo(300);
        }
        assertThat(t.getJWTID()).isNotEqualTo(s.getJWTID());
        // The workspace now belongs to the default tenant and the Slack user is linked.
        assertThat(jdbc.sql("SELECT tenant FROM slack_workspace WHERE team_id = 'T1'").query(String.class).single())
                .isEqualTo("smalltech");
        assertThat(jdbc.sql("SELECT user_id FROM slack_user_link WHERE slack_user_id = ?").param(u).query(String.class)
                .single()).isEqualTo(ana);
        assertThat(hints()).isEmpty();

        // A 👍 on the reply is forwarded with the rater's identity too.
        long turn = jdbc.sql("SELECT id FROM turn").query(Long.class).single();
        String payload = "{\"type\":\"block_actions\",\"team\":{\"id\":\"T1\"},\"user\":{\"id\":\"" + u + "\"},"
                + "\"channel\":{\"id\":\"CPUB\"},\"actions\":[{\"action_id\":\"zer0_feedback_up\",\"value\":\"" + turn + "\"}]}";
        send("/slack/interactions", "payload=" + URLEncoder.encode(payload, StandardCharsets.UTF_8),
                MediaType.APPLICATION_FORM_URLENCODED_VALUE);
        var feedback = tools0.calls.stream().filter(c -> c.tool().equals("record_feedback")).toList();
        assertThat(feedback).isNotEmpty();
        assertThat(verified(feedback.get(0).identity()).getSubject()).isEqualTo(ana);
    }

    @Test
    void anAgentWithoutARoleIsNotOffered() throws Exception {
        roleMode();
        String u = slackUser();
        String raj = IdentityData.user(jdbc, "raj@smalltech.in");
        IdentityData.member(jdbc, "smalltech", raj, "member");
        IdentityData.role(jdbc, "smalltech", raj, "tools0", "viewer");
        slack.emails.put(u, "raj@smalltech.in");

        ask("T1", u, "how are sales?");

        assertThat(AskEveryAgent.offered.get(0)).contains("tools0__ask_docs").noneMatch(n -> n.startsWith("sales0__"));
        assertThat(AskEveryAgent.prompts.get(0)).contains("Agents available now: tools0.");
        assertThat(sales0.calls).isEmpty();
        assertThat(tools0.calls).hasSize(1);
    }

    @Test
    void anUnknownSlackUserGetsNoAgentsAndASignInHint() throws Exception {
        roleMode();
        String u = slackUser();
        slack.emails.put(u, "stranger@gmail.com");

        ask("T1", u, "anything?");

        assertThat(AskEveryAgent.offered.get(0)).isEmpty();
        assertThat(tools0.calls).isEmpty();
        assertThat(sales0.calls).isEmpty();
        assertThat(hints()).hasSize(1);
        assertThat(hints().get(0).body().get("text").getAsString()).contains("http://zer0.test/login");
        assertThat(hints().get(0).body().get("user").getAsString()).isEqualTo(u);
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE email = 'stranger@gmail.com'").query(Long.class).single())
                .isZero();
    }

    @Test
    void someoneFromTheTenantsDomainGetsTheDefaultRolesBeforeSigningInAndOneHint() throws Exception {
        roleMode();
        String u = slackUser();
        slack.emails.put(u, "newbie@smalltech.in");

        ask("T1", u, "first question");
        ask("T1", u, "second question");

        String id = jdbc.sql("SELECT id FROM app_user WHERE email = 'newbie@smalltech.in'").query(String.class).single();
        assertThat(jdbc.sql("SELECT google_sub FROM app_user WHERE id = ?").param(id).query(String.class).optional()).isEmpty();
        assertThat(jdbc.sql("SELECT tenant_role FROM membership WHERE user_id = ?").param(id).query(String.class).single())
                .isEqualTo("member");
        assertThat(AskEveryAgent.offered.get(0)).contains("tools0__ask_docs").noneMatch(n -> n.startsWith("sales0__"));
        assertThat(verified(tools0.calls.get(0).identity()).getSubject()).isEqualTo(id);
        // The hint is shown once, not on every question.
        assertThat(hints()).hasSize(1);
        // users.info was asked once: the link is stored.
        assertThat(slack.calls("users.info").stream().filter(c -> c.body().get("user").getAsString().equals(u))).hasSize(1);
    }

    @Test
    void aLinkedPersonAnAdminRemovedGetsNoAgentsAndIsNotJoinedAgain() throws Exception {
        roleMode();
        String u = slackUser();
        slack.emails.put(u, "gone@smalltech.in");
        ask("T1", u, "first");
        assertThat(tools0.calls).hasSize(1);
        jdbc.sql("DELETE FROM membership WHERE user_id = (SELECT id FROM app_user WHERE email = 'gone@smalltech.in')")
                .update();
        ask("T1", u, "second");
        assertThat(AskEveryAgent.offered.get(1)).isEmpty();
        assertThat(tools0.calls).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM membership m JOIN app_user u ON u.id = m.user_id "
                + "WHERE u.email = 'gone@smalltech.in'").query(Long.class).single()).isZero();
    }

    @Test
    void untilTheTenantHasAnOwnerTheLegacyListsDecideAndNoHintIsShown() throws Exception {
        String u = slackUser();
        ask(null, u, "question");
        // tools0 has no list (open to all); sales0's list does not name this person.
        assertThat(AskEveryAgent.offered.get(0)).contains("tools0__ask_docs").noneMatch(n -> n.startsWith("sales0__"));
        assertThat(tools0.calls.get(0).identity()).isNull(); // nobody linked: legacy call without identity
        assertThat(hints()).isEmpty();

        ask(null, "ULEGACY", "question");
        assertThat(AskEveryAgent.offered.get(1)).contains("sales0__ask_docs");
    }

    @Test
    void aSecondUnknownWorkspaceBelongsToNoTenantAndGetsNoAgents() throws Exception {
        roleMode();
        String u = slackUser();
        String ana = IdentityData.user(jdbc, "ana2@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "tools0", "admin");
        slack.emails.put(u, "ana2@smalltech.in");
        ask("T1", u, "claim the tenant");
        assertThat(tools0.calls).hasSize(1);

        String other = slackUser();
        slack.emails.put(other, "ana2@smalltech.in");
        ask("T2", other, "from another workspace");
        assertThat(AskEveryAgent.offered.get(1)).isEmpty();
        assertThat(tools0.calls).hasSize(1);
    }
}
