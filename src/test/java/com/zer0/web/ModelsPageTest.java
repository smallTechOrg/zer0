package com.zer0.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.agent.LlmClient;
import com.zer0.agent.ModelSettings;
import com.zer0.agent.RoutingLlmClient;
import com.zer0.support.IdentityData;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The models page (SMA-191 Phase 7, spec/slack-teammate.md › "Model choice"): Zer0 operators only (spec/architecture.md)
 * pick the default model, the reasoning model (or none), when to switch, and the prices; only the
 * three Claude 5.5 models are accepted; CSRF on every change; the next answer uses the change without a restart.
 */
@SpringBootTest(properties = "zer0.identity.operators=ops@example.com")
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class ModelsPageTest {

    static final String PAGE = "/admin/models";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ModelSettings settings;

    @Autowired
    LlmClient llm;

    String admin;
    String operator;
    IdentityData.Browser ownerBrowser;
    IdentityData.Browser adminBrowser;
    IdentityData.Browser memberBrowser;
    IdentityData.Browser otherAdminBrowser;
    IdentityData.Browser operatorBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        jdbc.sql("TRUNCATE app_setting").update();
        settings.refresh();
        String owner = IdentityData.user(jdbc, "owner@smalltech.in");
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        String member = IdentityData.user(jdbc, "member@smalltech.in");
        String otherAdmin = IdentityData.user(jdbc, "boss@acme.example");
        operator = IdentityData.user(jdbc, "ops@example.com");
        IdentityData.member(jdbc, "smalltech", owner, "owner");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        IdentityData.member(jdbc, "smalltech", member, "member");
        IdentityData.tenant(jdbc, "acme", "Acme");
        IdentityData.member(jdbc, "acme", otherAdmin, "admin");
        ownerBrowser = IdentityData.signIn(jdbc, owner);
        adminBrowser = IdentityData.signIn(jdbc, admin);
        memberBrowser = IdentityData.signIn(jdbc, member);
        otherAdminBrowser = IdentityData.signIn(jdbc, otherAdmin);
        operatorBrowser = IdentityData.signIn(jdbc, operator);
    }

    @AfterEach
    void clean() {
        jdbc.sql("TRUNCATE app_setting").update();
        settings.refresh();
    }

    MockHttpServletRequestBuilder form(IdentityData.Browser b, String... fields) {
        var req = post(PAGE).contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(b.cookie()).param("_csrf", b.csrf());
        for (int i = 0; i < fields.length; i += 2) {
            req.param(fields[i], fields[i + 1]);
        }
        return req;
    }

    String location(MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(req).andExpect(status().isSeeOther()).andReturn().getResponse().getHeader("Location");
    }

    String page(IdentityData.Browser b) throws Exception {
        return mvc.perform(get(PAGE).cookie(b.cookie())).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
    }

    List<Map<String, Object>> rows() {
        return jdbc.sql("SELECT key, value, updated_by FROM app_setting ORDER BY key").query().listOfRows();
    }

    @Test
    void onlyOperatorsSeeThePage() throws Exception {
        assertThat(mvc.perform(get(PAGE)).andExpect(status().isFound()).andReturn().getResponse().getHeader("Location"))
                .startsWith("/login?return_to=");
        // Members, admins and non-bootstrap owners of the default tenant, and admins of other tenants, are refused.
        for (IdentityData.Browser b : List.of(memberBrowser, adminBrowser, ownerBrowser, otherAdminBrowser)) {
            mvc.perform(get(PAGE).cookie(b.cookie())).andExpect(status().isForbidden());
        }
        assertThat(page(operatorBrowser)).contains("<h1>Models")
                .contains("<option value=\"claude-haiku-5-5\" selected>Claude Haiku 5.5</option>")
                .contains("<option value=\"claude-sonnet-5-5\">Claude Sonnet 5.5</option>")
                .contains("<option value=\"claude-opus-5-5\">Claude Opus 5.5</option>")
                .contains("<option value=\"none\">None (never switch)</option>")
                .contains("name=\"model.escalate_after_rounds\" value=\"2\"")
                .contains("name=\"price.claude-sonnet-5-5.in\" value=\"3\"")
                .contains("name=\"price.claude-opus-5-5.out\" value=\"25\"")
                .contains("name=\"_csrf\" value=\"" + operatorBrowser.csrf() + "\"")
                .doesNotContain("gpt");
        // The admin index links here for operators only.
        assertThat(mvc.perform(get("/admin").cookie(operatorBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).contains("href=\"/admin/models\"");
        for (IdentityData.Browser b : List.of(adminBrowser, ownerBrowser, otherAdminBrowser)) {
            assertThat(mvc.perform(get("/admin").cookie(b.cookie())).andExpect(status().isOk()).andReturn()
                    .getResponse().getContentAsString()).contains("Organisations").doesNotContain("/admin/models");
        }
    }

    @Test
    void aChangeIsSavedLoggedAndUsedByTheNextAnswerWithoutARestart(CapturedOutput output) throws Exception {
        // The application's model is the routing client, starting on Haiku (ZER0_LLM_MODEL is empty in tests).
        assertThat(llm).isInstanceOf(RoutingLlmClient.class);
        assertThat(llm.activeModel()).isEqualTo("claude-haiku-5-5");
        List<String> calls = new CopyOnWriteArrayList<>();
        var routed = new RoutingLlmClient(recording(calls), settings::current);
        routed.start("s", List.of()).send("before");

        assertThat(location(form(operatorBrowser, "model.default", "claude-sonnet-5-5", "model.reasoning", "none",
                "model.escalate_after_rounds", "3", "price.claude-sonnet-5-5.in", "2.5",
                "price.claude-sonnet-5-5.out", "15", "price.claude-haiku-5-5.in", "1")))
                .isEqualTo(PAGE + "?msg=saved");
        // Only what changed is stored, with who changed it.
        assertThat(rows()).extracting(r -> r.get("key") + "=" + r.get("value") + " by " + r.get("updated_by"))
                .containsExactly("model.default=claude-sonnet-5-5 by zer0:" + operator,
                        "model.escalate_after_rounds=3 by zer0:" + operator,
                        "model.reasoning=none by zer0:" + operator,
                        "price.claude-sonnet-5-5.in=2.5 by zer0:" + operator);
        assertThat(output.getAll()).contains("model_setting_change key=model.default before=claude-haiku-5-5 "
                + "after=claude-sonnet-5-5 by=zer0:" + operator);

        assertThat(llm.activeModel()).isEqualTo("claude-sonnet-5-5");
        var turn = routed.start("s", List.of()).send("after");
        for (int i = 0; i < 4; i++) {
            routed.start("s", List.of()).sendToolResults(List.of(), null);
        }
        assertThat(calls.getFirst()).isEqualTo("claude-haiku-5-5");
        assertThat(calls.subList(1, calls.size())).hasSize(5).allMatch("claude-sonnet-5-5"::equals);
        // 1000 in at $2.50 + 100 out at $15 per million.
        assertThat(turn.costUsd()).isEqualByComparingTo("0.004");

        String html = page(operatorBrowser);
        assertThat(html).contains("<option value=\"claude-sonnet-5-5\" selected>")
                .contains("<option value=\"none\" selected>")
                .contains("name=\"model.escalate_after_rounds\" value=\"3\"")
                .contains("name=\"price.claude-sonnet-5-5.in\" value=\"2.5\"")
                .contains("ops@example.com");
        assertThat(mvc.perform(get(PAGE + "?msg=saved").cookie(operatorBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).contains("Saved. The next answer uses it.");

        // The same form again changes nothing.
        assertThat(location(form(operatorBrowser, "model.default", "claude-sonnet-5-5", "model.reasoning", "none")))
                .isEqualTo(PAGE + "?msg=unchanged");
        assertThat(rows()).hasSize(4);
    }

    @Test
    void otherModelsAndBadNumbersAreRefusedAndNothingIsSaved() throws Exception {
        for (String[] bad : List.of(
                new String[] {"model.default", "gpt-5"},
                new String[] {"model.default", "none"},
                new String[] {"model.default", ""},
                new String[] {"model.reasoning", "claude-sonnet-4-5"},
                new String[] {"model.escalate_after_rounds", "99"},
                new String[] {"model.escalate_after_rounds", "two"},
                new String[] {"price.claude-haiku-5-5.in", "-1"},
                new String[] {"price.claude-haiku-5-5.in", "0"},
                new String[] {"price.claude-sonnet-5-5.out", "0.000"},
                new String[] {"price.claude-haiku-5-5.out", "lots"})) {
            // A valid change in the same form is not saved either.
            assertThat(location(form(operatorBrowser, "price.claude-opus-5-5.in", "4", bad[0], bad[1])))
                    .as(bad[0] + "=" + bad[1]).isEqualTo(PAGE + "?msg=bad-input");
        }
        assertThat(rows()).isEmpty();
        assertThat(settings.current().reasoningModel()).isEqualTo("claude-sonnet-5-5");
        assertThat(settings.current().cost("claude-opus-5-5", 1_000_000, 0)).isEqualByComparingTo("5");
        // Unknown fields are ignored, not stored.
        assertThat(location(form(operatorBrowser, "price.gpt-5.in", "1", "model.secret", "x")))
                .isEqualTo(PAGE + "?msg=unchanged");
        assertThat(rows()).isEmpty();
    }

    @Test
    void changesNeedTheFormTokenAndTheRightRole() throws Exception {
        mvc.perform(post(PAGE).contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(operatorBrowser.cookie())
                .param("model.default", "claude-opus-5-5")).andExpect(status().isForbidden());
        mvc.perform(post(PAGE).contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(operatorBrowser.cookie())
                .param("_csrf", memberBrowser.csrf()).param("model.default", "claude-opus-5-5"))
                .andExpect(status().isForbidden());
        mvc.perform(post(PAGE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("model.default", "claude-opus-5-5")).andExpect(status().isForbidden());
        mvc.perform(form(memberBrowser, "model.default", "claude-opus-5-5")).andExpect(status().isForbidden());
        mvc.perform(form(otherAdminBrowser, "model.default", "claude-opus-5-5")).andExpect(status().isForbidden());
        // Owners and admins of the default tenant do not choose Zer0's model.
        mvc.perform(form(adminBrowser, "model.default", "claude-opus-5-5")).andExpect(status().isForbidden());
        mvc.perform(form(ownerBrowser, "model.default", "claude-opus-5-5")).andExpect(status().isForbidden());
        assertThat(rows()).isEmpty();
        // An operator who is not a member may change it.
        assertThat(location(form(operatorBrowser, "model.default", "claude-opus-5-5"))).isEqualTo(PAGE + "?msg=saved");
        assertThat(settings.current().defaultModel()).isEqualTo("claude-opus-5-5");
    }

    @Test
    void settingsSurviveARestartAndOtherInstancesSeeThemWithin30Seconds() throws Exception {
        location(form(operatorBrowser, "model.default", "claude-opus-5-5", "model.escalate_after_rounds", "0"));
        // A fresh instance (a restart, or another Cloud Run instance) reads the stored values.
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-10T12:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        var other = new ModelSettings(jdbc, "claude-haiku-5-5", clock);
        assertThat(other.current().defaultModel()).isEqualTo("claude-opus-5-5");
        assertThat(other.current().modelFor(0)).isEqualTo("claude-sonnet-5-5");

        location(form(operatorBrowser, "model.default", "claude-haiku-5-5"));
        now.set(now.get().plus(Duration.ofSeconds(29)));
        assertThat(other.current().defaultModel()).as("cached").isEqualTo("claude-opus-5-5");
        now.set(now.get().plus(Duration.ofSeconds(2)));
        assertThat(other.current().defaultModel()).isEqualTo("claude-haiku-5-5");

        // A hand-edited bad row is ignored rather than breaking answers.
        jdbc.sql("UPDATE app_setting SET value = 'gpt-5' WHERE key = 'model.default'").update();
        assertThat(new ModelSettings(jdbc, "claude-sonnet-5-5", clock).current().defaultModel())
                .isEqualTo("claude-sonnet-5-5");
    }

    /** Records the model of every call; each call uses 1000 input and 100 output tokens. */
    static LlmClient recording(List<String> calls) {
        return new LlmClient() {
            @Override
            public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                AtomicReference<String> model = new AtomicReference<>();
                return new LlmSession() {
                    @Override
                    public LlmTurn send(String userText) {
                        calls.add(model.get());
                        return new LlmTurn(StopReason.END_TURN, "ok", List.of(), 1000, 100, "end_turn");
                    }

                    @Override
                    public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                        return send(note);
                    }

                    @Override
                    public void useModel(String m) {
                        model.set(m);
                    }
                };
            }

            @Override
            public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
