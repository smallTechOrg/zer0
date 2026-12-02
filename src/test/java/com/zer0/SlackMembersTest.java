package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.slack.AskerAccess;
import com.zer0.support.FakeSlackServer;
import com.zer0.support.IdentityData;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** "Link all Slack workspace members": owners only, eligible members only, existing roles and links kept. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class SlackMembersTest {

    static final String PATH = "/admin/t/smalltech/slack/link-members";
    static final FakeSlackServer slack;

    static {
        try {
            slack = new FakeSlackServer();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        slack.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.slack.bot-token", () -> "xoxb-test");
        registry.add("zer0.slack.api-base", slack::apiBase);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    AskerAccess access;

    String owner;
    String admin;
    String outsider;
    IdentityData.Browser ownerBrowser;
    IdentityData.Browser adminBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        slack.calls.clear();
        slack.workspace.clear();
        slack.emails.clear();
        slack.flags.clear();
        slack.teams.clear();
        slack.bots.clear();
        owner = IdentityData.user(jdbc, "owner@smalltech.in");
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        outsider = IdentityData.user(jdbc, "known@smalltech.in");
        IdentityData.member(jdbc, "smalltech", owner, "owner");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        IdentityData.role(jdbc, "smalltech", owner, "sales0", "admin");
        ownerBrowser = IdentityData.signIn(jdbc, owner);
        adminBrowser = IdentityData.signIn(jdbc, admin);
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech')").update();

        person("UOWNER", "Owner@smalltech.in");
        person("UNEW", "new@smalltech.in");
        person("UKNOWN", "known@smalltech.in");
        person("UGMAIL", "someone@gmail.com");
        person("UGUEST", "guest@smalltech.in");
        slack.flags.put("UGUEST", "is_restricted");
        person("UCONNECT", "connect@smalltech.in");
        slack.teams.put("UCONNECT", "T2");
        person("UGONE", "gone@smalltech.in");
        slack.flags.put("UGONE", "deleted");
        person("UREMOVED", "removed@smalltech.in");
        jdbc.sql("INSERT INTO tenant_removed_email (tenant, email) VALUES ('smalltech', 'removed@smalltech.in')").update();
        person("UNOMAIL", null);
        slack.workspace.add("USLACKBOT");
        person("UBOT", null);
        slack.bots.put("UBOT", true);
    }

    static void person(String id, String email) {
        slack.workspace.add(id);
        if (email != null) {
            slack.emails.put(id, email);
        }
    }

    MockHttpServletRequestBuilder form(IdentityData.Browser b) {
        return post(PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(b.cookie()).param("_csrf", b.csrf());
    }

    long count(String sql, Object... params) {
        var q = jdbc.sql(sql);
        for (Object p : params) {
            q = q.param(p);
        }
        return q.query(Long.class).single();
    }

    String linked(String slackUser) {
        return jdbc.sql("SELECT user_id FROM slack_user_link WHERE team_id = 'T1' AND slack_user_id = ?").param(slackUser)
                .query(String.class).optional().orElse(null);
    }

    String userByEmail(String email) {
        return jdbc.sql("SELECT id FROM app_user WHERE lower(email) = ?").param(email).query(String.class).optional()
                .orElse(null);
    }

    Map<String, String> roles(String user) {
        Map<String, String> out = new java.util.TreeMap<>();
        jdbc.sql("SELECT agent, role FROM agent_role WHERE tenant = 'smalltech' AND user_id = ?").param(user)
                .query(rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                });
        return out;
    }

    @Test
    void onlyOwnersWithTheCsrfTokenMayLinkEveryone() throws Exception {
        mvc.perform(post(PATH).cookie(ownerBrowser.cookie())).andExpect(status().isForbidden());
        mvc.perform(post(PATH).cookie(ownerBrowser.cookie()).param("_csrf", adminBrowser.csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(form(adminBrowser)).andExpect(status().isForbidden());
        assertThat(count("SELECT count(*) FROM slack_user_link")).isZero();
        assertThat(slack.calls("users.list")).isEmpty();
        // The button is on the page for owners only.
        assertThat(mvc.perform(get("/admin/t/smalltech").cookie(adminBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).doesNotContain("link-members");
        assertThat(mvc.perform(get("/admin/t/smalltech").cookie(ownerBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).contains("/slack/link-members").contains("Link all Slack workspace members");
    }

    @Test
    void linksEligibleMembersAndSkipsEveryoneElse() throws Exception {
        String page = mvc.perform(form(ownerBrowser)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        assertThat(slack.calls("users.list")).hasSize(1);

        // An existing member: linked, roles and tenant role untouched.
        assertThat(linked("UOWNER")).isEqualTo(owner);
        assertThat(roles(owner)).isEqualTo(Map.of("sales0", "admin"));
        assertThat(count("SELECT count(*) FROM membership WHERE user_id = ? AND tenant_role = 'owner'", owner)).isOne();
        // Unknown to Zer0: a new account (not signed in yet) that joins with the default roles.
        String created = userByEmail("new@smalltech.in");
        assertThat(created).isNotNull();
        assertThat(linked("UNEW")).isEqualTo(created);
        assertThat(count("SELECT count(*) FROM app_user WHERE id = ? AND google_sub IS NULL", created)).isOne();
        assertThat(count("SELECT count(*) FROM membership WHERE user_id = ? AND tenant_role = 'member'", created)).isOne();
        assertThat(roles(created)).isEqualTo(Map.of("tools0", "viewer"));
        // A Zer0 account that was not a member yet joins like a domain auto-join.
        assertThat(linked("UKNOWN")).isEqualTo(outsider);
        assertThat(roles(outsider)).isEqualTo(Map.of("tools0", "viewer"));
        // Nobody else is linked or created.
        for (String skipped : new String[] {"UGMAIL", "UGUEST", "UCONNECT", "UGONE", "UREMOVED", "UNOMAIL", "USLACKBOT", "UBOT"}) {
            assertThat(linked(skipped)).as(skipped).isNull();
        }
        for (String email : new String[] {"someone@gmail.com", "guest@smalltech.in", "connect@smalltech.in",
                "gone@smalltech.in", "removed@smalltech.in"}) {
            assertThat(userByEmail(email)).as(email).isNull();
        }
        assertThat(count("SELECT count(*) FROM tenant_removed_email WHERE email = 'removed@smalltech.in'")).isOne();
        assertThat(page).contains("email outside the organisation&#39;s domain").contains("guest or Slack Connect user")
                .contains("from another workspace").contains("deactivated").contains("removed from the organisation")
                .contains("no email in the Slack profile").contains("new Zer0 account");

        // AskerAccess now resolves the linked person with their roles.
        AskerAccess.Asker asker = access.resolve("T1", "UNEW");
        assertThat(asker.user()).isNotNull();
        assertThat(asker.user().id()).isEqualTo(created);
        assertThat(asker.roles()).isEqualTo(Map.of("tools0", "viewer"));

        // Running again changes nothing and reports the links.
        long users = count("SELECT count(*) FROM app_user");
        String again = mvc.perform(form(ownerBrowser)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        assertThat(again).contains("3 already linked");
        assertThat(count("SELECT count(*) FROM app_user")).isEqualTo(users);
        assertThat(count("SELECT count(*) FROM slack_user_link")).isEqualTo(3);
    }

    @Test
    void anExistingLinkIsNeverChanged() throws Exception {
        jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES ('T1', 'UNEW', ?)").param(admin)
                .update();
        String page = mvc.perform(form(ownerBrowser)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        assertThat(linked("UNEW")).isEqualTo(admin);
        assertThat(userByEmail("new@smalltech.in")).isNull();
        assertThat(page).contains("already linked to another Zer0 account");
    }

    @Test
    void refusedWhenTheWorkspaceIsNotTheTenants() throws Exception {
        jdbc.sql("DELETE FROM slack_workspace").update();
        mvc.perform(form(ownerBrowser)).andExpect(status().isConflict());
        assertThat(count("SELECT count(*) FROM slack_user_link")).isZero();
        assertThat(slack.calls("users.list")).isEmpty();
    }
}
