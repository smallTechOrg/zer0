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
        // No small writes here: linear_create_issue must keep going through Confirm in these tests.
        registry.add("ZER0_NO_CONFIRM_TOOLS", () -> "");
    }

    /** A model that asks every agent it is offered, once, then replies. Records what it was offered. */
    @TestConfiguration
    static class AskEveryAgent {
        static final List<List<String>> offered = new CopyOnWriteArrayList<>();
        static final List<String> prompts = new CopyOnWriteArrayList<>();
        /** When set, the model asks to create a Linear issue in tools0 instead (needs confirmation). */
        static volatile boolean propose;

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
                            if (propose) {
                                return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("p",
                                        "tools0__linear_create_issue", Map.of("team", "Eng", "title", "Fix"))), 10, 1,
                                        "tool_use");
                            }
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
        AskEveryAgent.propose = false;
    }

    /** Makes roles decide for smalltech: it gets an owner (not the asker). */
    void roleMode() {
        String boss = IdentityData.user(jdbc, "boss@smalltech.in");
        IdentityData.member(jdbc, "smalltech", boss, "owner");
    }

    /** Links the Slack user (workspace T1) to the Zer0 user, as /link/slack would. */
    void link(String slackUser, String userId) {
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech') ON CONFLICT DO NOTHING").update();
        jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES ('T1', ?, ?)").param(slackUser)
                .param(userId).update();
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
                .filter(c -> c.body().get("text").getAsString().contains("link your Slack account")).toList();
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
        link(u, ana);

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
            assertThat(c.getIssuer()).isEqualTo("http://localhost:8090");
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
        assertThat(t.getBooleanClaim("linked")).isTrue();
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
        link(u, raj);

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
        assertThat(hints().get(0).body().get("text").getAsString()).contains("http://localhost:8090/link/slack?code=");
        assertThat(hints().get(0).body().get("user").getAsString()).isEqualTo(u);
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE email = 'stranger@gmail.com'").query(Long.class).single())
                .isZero();
    }

    @Test
    void someoneFromTheTenantsDomainGetsTheDefaultRolesBeforeLinkingAndOneHint() throws Exception {
        roleMode();
        String u = slackUser();
        slack.emails.put(u, "newbie@smalltech.in");

        ask("T1", u, "first question");
        ask("T1", u, "second question");

        // No account is made from Slack data; the calls carry a pseudo subject and the default roles.
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE email = 'newbie@smalltech.in'").query(Long.class)
                .single()).isZero();
        assertThat(AskEveryAgent.offered.get(0)).contains("tools0__ask_docs").noneMatch(n -> n.startsWith("sales0__"));
        JWTClaimsSet c = verified(tools0.calls.get(0).identity());
        assertThat(c.getSubject()).isEqualTo("slack:T1:" + u);
        assertThat(c.getBooleanClaim("linked")).isFalse();
        assertThat(c.getStringClaim("tenant")).isEqualTo("smalltech");
        // Re-review 2: the Slack email is not a verified identity, so it is not in "email".
        assertThat(c.getClaims()).doesNotContainKey("email");
        assertThat(c.getStringClaim("slack_email")).isEqualTo("newbie@smalltech.in");
        // The hint is shown once, not on every question.
        assertThat(hints()).hasSize(1);
    }

    @Test
    void aLinkedPersonAnAdminRemovedGetsNoAgents() throws Exception {
        roleMode();
        String u = slackUser();
        String gone = IdentityData.user(jdbc, "gone@smalltech.in");
        IdentityData.member(jdbc, "smalltech", gone, "member");
        IdentityData.role(jdbc, "smalltech", gone, "tools0", "viewer");
        slack.emails.put(u, "gone@smalltech.in");
        link(u, gone);
        ask("T1", u, "first");
        assertThat(tools0.calls).hasSize(1);
        jdbc.sql("DELETE FROM membership WHERE user_id = ?").param(gone).update();
        ask("T1", u, "second");
        assertThat(AskEveryAgent.offered.get(1)).isEmpty();
        assertThat(tools0.calls).hasSize(1);
    }

    /** Review finding 1 (was: a Slack user whose email matched an existing Zer0 account acted as that person). */
    @Test
    void aSlackEmailNeverLinksToAnExistingGoogleAccount() throws Exception {
        roleMode();
        String victim = IdentityData.user(jdbc, "ceo@smalltech.in");
        IdentityData.member(jdbc, "smalltech", victim, "owner");
        IdentityData.role(jdbc, "smalltech", victim, "sales0", "admin");
        String attacker = slackUser();
        slack.emails.put(attacker, "ceo@smalltech.in");
        ask("T1", attacker, "hi");

        // A Zer0 account with that email exists: nothing until the Slack user links (then its roles decide).
        assertThat(AskEveryAgent.offered.get(0)).isEmpty();
        assertThat(sales0.calls).isEmpty();
        assertThat(tools0.calls).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM slack_user_link").query(Long.class).single()).isZero();
        // They are told how to link, with a one-time link.
        assertThat(hints()).hasSize(1);
        assertThat(hints().get(0).body().get("text").getAsString()).contains("http://localhost:8090/link/slack?code=");
    }

    static String linkCode(FakeSlackServer.Call hint) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("/link/slack\\?code=([A-Za-z0-9_-]+)")
                .matcher(hint.body().get("text").getAsString());
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    @Test
    void theOneTimeLinkLinksOnlyTheGoogleAccountWithTheSameEmailAndOnlyOnce() throws Exception {
        roleMode();
        String ana = IdentityData.user(jdbc, "ana3@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "sales0", "editor");
        String mallory = IdentityData.user(jdbc, "mallory@smalltech.in");
        String u = slackUser();
        slack.emails.put(u, "Ana3@smalltech.in");
        ask("T1", u, "hi");
        String code = linkCode(hints().get(0));

        // Not signed in: sent to sign in first, and back.
        String login = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/link/slack").param("code", code)).andExpect(status().isFound()).andReturn().getResponse()
                .getHeader("Location");
        assertThat(login).startsWith("/login?return_to=");
        // Someone else signed in (different Google email): refused, nothing linked, and the code still works.
        IdentityData.Browser m = IdentityData.signIn(jdbc, mallory);
        mvc.perform(post("/link/slack").cookie(m.cookie()).param("_csrf", m.csrf()).param("code", code))
                .andExpect(status().isForbidden());
        // Without the CSRF token: refused.
        IdentityData.Browser a = IdentityData.signIn(jdbc, ana);
        mvc.perform(post("/link/slack").cookie(a.cookie()).param("code", code)).andExpect(status().isForbidden());
        assertThat(jdbc.sql("SELECT count(*) FROM slack_user_link").query(Long.class).single()).isZero();
        // The right person: the confirmation page, then the link.
        String page = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/link/slack")
                .param("code", code).cookie(a.cookie())).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        assertThat(page).contains(u).contains("T1").contains("name=\"_csrf\"").contains(u.toLowerCase())
                .contains("https://avatars.example/" + u + ".png").contains("smallTech HQ")
                .contains("Only continue if you just asked Zer0 in Slack and this is your Slack account");
        mvc.perform(post("/link/slack").cookie(a.cookie()).param("_csrf", a.csrf()).param("code", code))
                .andExpect(status().isOk());
        assertThat(jdbc.sql("SELECT user_id FROM slack_user_link WHERE slack_user_id = ?").param(u).query(String.class)
                .single()).isEqualTo(ana);
        // Single use.
        mvc.perform(post("/link/slack").cookie(a.cookie()).param("_csrf", a.csrf()).param("code", code))
                .andExpect(status().isBadRequest());

        ask("T1", u, "again");
        assertThat(AskEveryAgent.offered.get(1)).contains("sales0__ask_docs");
        JWTClaimsSet c = verified(sales0.calls.get(0).identity());
        assertThat(c.getSubject()).isEqualTo(ana);
        assertThat(c.getBooleanClaim("linked")).isTrue();
        // The Slack email changing later does not move the link, but the team is checked on every use.
        slack.teams.put(u, "T9");
        ask("T1", u, "from elsewhere");
        assertThat(AskEveryAgent.offered.get(2)).isEmpty();
    }

    /** Re-review 1: someone Zer0 knows (removed or downgraded) gets no default roles through Slack. */
    @Test
    void aKnownEmailGetsNoDefaultRolesUntilLinked() throws Exception {
        roleMode();
        jdbc.sql("UPDATE tenant_default_role SET role = 'editor' WHERE agent = 'tools0'").update();
        String raj = IdentityData.user(jdbc, "raj5@smalltech.in"); // was a member; an admin removed him
        String u = slackUser();
        slack.emails.put(u, "raj5@smalltech.in");
        ask("T1", u, "still here?");
        assertThat(AskEveryAgent.offered.get(0)).isEmpty();
        assertThat(tools0.calls).isEmpty();

        // Downgraded: a member without a tools0 role does not get the default one through Slack either.
        IdentityData.member(jdbc, "smalltech", raj, "member");
        ask("T1", u, "and now?");
        assertThat(AskEveryAgent.offered.get(1)).isEmpty();
    }

    @Test
    void anEmailAnAdminRemovedNeverGetsDefaultRolesThroughSlack(@Autowired com.zer0.identity.Directory directory)
            throws Exception {
        roleMode();
        String boss = jdbc.sql("SELECT user_id FROM membership WHERE tenant_role = 'owner'").query(String.class).single();
        String gone = IdentityData.user(jdbc, "gone6@smalltech.in");
        IdentityData.member(jdbc, "smalltech", gone, "member");
        assertThat(directory.changeMembership("smalltech", boss, gone, null))
                .isEqualTo(com.zer0.identity.Directory.Change.DONE);
        jdbc.sql("DELETE FROM app_user WHERE id = ?").param(gone).update(); // even without the account any more
        String u = slackUser();
        slack.emails.put(u, "Gone6@smalltech.in");
        ask("T1", u, "hi");
        assertThat(AskEveryAgent.offered.get(0)).isEmpty();
        assertThat(tools0.calls).isEmpty();
    }

    /** Re-review 3: the Slack profile is fetched again when the link is confirmed. */
    @Test
    void theLinkIsRefusedWhenTheSlackProfileChangedSinceTheHint() throws Exception {
        roleMode();
        String ana = IdentityData.user(jdbc, "ana7@smalltech.in");
        for (String change : List.of("email", "guest", "team")) {
            String u = slackUser();
            slack.emails.put(u, "ana7@smalltech.in");
            hintsBefore = hints().size();
            ask("T1", u, "hi");
            String code = linkCode(hints().get(hintsBefore));
            switch (change) {
                case "email" -> slack.emails.put(u, "someone@smalltech.in");
                case "guest" -> slack.flags.put(u, "is_stranger");
                default -> slack.teams.put(u, "T9");
            }
            IdentityData.Browser a = IdentityData.signIn(jdbc, ana);
            int status = mvc.perform(post("/link/slack").cookie(a.cookie()).param("_csrf", a.csrf()).param("code", code))
                    .andReturn().getResponse().getStatus();
            assertThat(status).as(change).isEqualTo(403);
            assertThat(jdbc.sql("SELECT count(*) FROM slack_user_link").query(Long.class).single()).as(change).isZero();
        }
    }

    int hintsBefore;

    @Test
    void anExpiredLinkCodeIsRefused() throws Exception {
        roleMode();
        String ana = IdentityData.user(jdbc, "ana4@smalltech.in");
        String u = slackUser();
        slack.emails.put(u, "ana4@smalltech.in");
        ask("T1", u, "hi");
        String code = linkCode(hints().get(0));
        jdbc.sql("UPDATE slack_link_code SET expires_at = now() - interval '1 second'").update();
        IdentityData.Browser a = IdentityData.signIn(jdbc, ana);
        mvc.perform(post("/link/slack").cookie(a.cookie()).param("_csrf", a.csrf()).param("code", code))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.sql("SELECT count(*) FROM slack_user_link").query(Long.class).single()).isZero();
    }

    @Test
    void guestsSlackConnectUsersAndOtherWorkspacesGetNothing() throws Exception {
        roleMode();
        for (String flag : List.of("is_restricted", "is_ultra_restricted", "is_stranger", "other-team")) {
            String u = slackUser();
            slack.emails.put(u, "guest-" + u + "@smalltech.in");
            if (flag.equals("other-team")) {
                slack.teams.put(u, "T9");
            } else {
                slack.flags.put(u, flag);
            }
            int before = tools0.calls.size();
            ask("T1", u, "hi");
            assertThat(AskEveryAgent.offered.get(AskEveryAgent.offered.size() - 1)).as(flag).isEmpty();
            assertThat(tools0.calls).hasSize(before);
        }
        assertThat(hints()).isEmpty();
    }

    /** Review finding 2: a tenant that had owners and has none left denies every agent, no legacy fallback. */
    @Test
    void aTenantWithoutOwnersAnyMoreDeniesEveryAgent() throws Exception {
        roleMode();
        jdbc.sql("DELETE FROM membership WHERE tenant_role = 'owner'").update();
        ask(null, "ULEGACY", "question");
        assertThat(AskEveryAgent.offered.get(0)).isEmpty();
        assertThat(tools0.calls).isEmpty();
    }

    void click(String team, String user, String actionId, long value) throws Exception {
        String payload = "{\"type\":\"block_actions\",\"team\":{\"id\":\"" + team + "\"},\"user\":{\"id\":\"" + user
                + "\"},\"channel\":{\"id\":\"CPUB\"},\"container\":{\"thread_ts\":\"1.1\"},\"actions\":[{\"action_id\":\""
                + actionId + "\",\"value\":\"" + value + "\"}]}";
        send("/slack/interactions", "payload=" + URLEncoder.encode(payload, StandardCharsets.UTF_8),
                MediaType.APPLICATION_FORM_URLENCODED_VALUE);
    }

    List<FakeMcpServer.Call> creates() {
        return tools0.calls.stream().filter(c -> c.tool().equals("linear_create_issue")).toList();
    }

    /** Review finding 4: the role is checked again at Confirm, and a call is never sent without identity. */
    @Test
    void confirmChecksTheRoleAgainAndRunsWithTheIdentity() throws Exception {
        roleMode();
        String u = slackUser();
        String ed = IdentityData.user(jdbc, "ed@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ed, "member");
        IdentityData.role(jdbc, "smalltech", ed, "tools0", "editor");
        slack.emails.put(u, "ed@smalltech.in");
        link(u, ed);
        AskEveryAgent.propose = true;

        ask("T1", u, "file it");
        long first = jdbc.sql("SELECT max(id) FROM pending_call").query(Long.class).single();
        jdbc.sql("UPDATE agent_role SET role = 'viewer' WHERE user_id = ?").param(ed).update();
        click("T1", u, "zer0_confirm", first);
        assertThat(creates()).isEmpty();
        assertThat(jdbc.sql("SELECT status FROM pending_call WHERE id = ?").param(first).query(String.class).single())
                .isEqualTo("FAILED");

        jdbc.sql("UPDATE agent_role SET role = 'editor' WHERE user_id = ?").param(ed).update();
        ask("T1", u, "file it again");
        long second = jdbc.sql("SELECT max(id) FROM pending_call").query(Long.class).single();
        click("T1", u, "zer0_confirm", second);
        assertThat(creates()).hasSize(1);
        assertThat(verified(creates().get(0).identity()).getSubject()).isEqualTo(ed);
    }

    @Test
    void feedbackFromSomeoneWithoutAnIdentityIsNotForwarded() throws Exception {
        roleMode();
        String u = slackUser();
        slack.emails.put(u, "asker@smalltech.in");
        ask("T1", u, "question");
        long turn = jdbc.sql("SELECT id FROM turn").query(Long.class).single();
        String stranger = slackUser();
        slack.emails.put(stranger, "stranger@gmail.com");
        click("T1", stranger, "zer0_feedback_down", turn);
        assertThat(tools0.calls.stream().filter(c -> c.tool().equals("record_feedback"))).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM feedback").query(Long.class).single()).isEqualTo(1); // still recorded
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
        link(u, ana);
        ask("T1", u, "claim the tenant");
        assertThat(tools0.calls).hasSize(1);

        String other = slackUser();
        slack.emails.put(other, "ana2@smalltech.in");
        ask("T2", other, "from another workspace");
        assertThat(AskEveryAgent.offered.get(1)).isEmpty();
        assertThat(tools0.calls).hasSize(1);
    }
}
