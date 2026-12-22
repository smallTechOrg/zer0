package com.zer0.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.identity.OidcClients;
import com.zer0.support.IdentityData;
import java.util.List;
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

/** The agent links page (contract v1.1): owners and admins only, CSRF on every change, add/enable/disable/scopes, audit. */
@SpringBootTest(properties = {
        "zer0.identity.oidc-clients=account0=http://127.0.0.1:3710/auth/zer0/callback;"
                + "inbox0=http://localhost:3000/auth/zer0/callback;signin0=https://signin0.example/cb",
        "zer0.mcp.servers=account0=http://127.0.0.1:1/mcp,inbox0=http://127.0.0.1:1/mcp,tools0=http://127.0.0.1:1/mcp"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class AgentLinksPageTest {

    static final String PAGE = "/admin/t/smalltech/agent-links";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    OidcClients clients;

    String owner;
    String admin;
    String member;
    IdentityData.Browser ownerBrowser;
    IdentityData.Browser adminBrowser;
    IdentityData.Browser memberBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        owner = IdentityData.user(jdbc, "owner@smalltech.in");
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        member = IdentityData.user(jdbc, "member@smalltech.in");
        IdentityData.member(jdbc, "smalltech", owner, "owner");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        IdentityData.member(jdbc, "smalltech", member, "member");
        ownerBrowser = IdentityData.signIn(jdbc, owner);
        adminBrowser = IdentityData.signIn(jdbc, admin);
        memberBrowser = IdentityData.signIn(jdbc, member);
    }

    MockHttpServletRequestBuilder form(IdentityData.Browser b, String... fields) {
        var req = post(PAGE).contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(b.cookie()).param("_csrf", b.csrf());
        for (int i = 0; i < fields.length; i += 2) {
            req.param(fields[i], fields[i + 1]);
        }
        return req;
    }

    String state() {
        return jdbc.sql("SELECT enabled || ':' || scopes FROM agent_link WHERE tenant = 'smalltech' AND "
                + "source_agent = 'account0' AND target_agent = 'inbox0'").query(String.class).optional().orElse(null);
    }

    long links() {
        return jdbc.sql("SELECT count(*) FROM agent_link").query(Long.class).single();
    }

    String location(MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(req).andExpect(status().isSeeOther()).andReturn().getResponse().getHeader("Location");
    }

    @Test
    void onlyOwnersAndAdminsOfTheTenantSeeThePage() throws Exception {
        assertThat(mvc.perform(get(PAGE)).andExpect(status().isFound()).andReturn().getResponse().getHeader("Location"))
                .startsWith("/login?return_to=");
        mvc.perform(get(PAGE).cookie(memberBrowser.cookie())).andExpect(status().isForbidden());
        IdentityData.tenant(jdbc, "acme", "Acme");
        mvc.perform(get("/admin/t/acme/agent-links").cookie(adminBrowser.cookie())).andExpect(status().isForbidden());
        for (IdentityData.Browser b : List.of(ownerBrowser, adminBrowser)) {
            String page = mvc.perform(get(PAGE).cookie(b.cookie())).andExpect(status().isOk()).andReturn().getResponse()
                    .getContentAsString();
            assertThat(page).contains("Agent links").contains("No agent links yet")
                    .contains("name=\"_csrf\" value=\"" + b.csrf() + "\"")
                    .contains("Zer0 checks the person's roles on every call.");
            // The chooser offers OIDC clients that are also MCP agents only (not signin0, not tools0).
            String chooser = page.substring(page.indexOf("name=\"source\""));
            chooser = chooser.substring(0, chooser.indexOf("</select>"));
            assertThat(chooser).contains("value=\"account0\"").contains("value=\"inbox0\"")
                    .doesNotContain("signin0").doesNotContain("tools0");
        }
        // The tenant page links here.
        assertThat(mvc.perform(get("/admin/t/smalltech").cookie(adminBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).contains("href=\"" + PAGE + "\"");
    }

    @Test
    void everyChangeNeedsTheCsrfTokenAndAnAdmin() throws Exception {
        mvc.perform(post(PAGE).cookie(adminBrowser.cookie()).param("action", "add").param("source", "account0")
                .param("target", "inbox0")).andExpect(status().isForbidden());
        mvc.perform(post(PAGE).cookie(adminBrowser.cookie()).param("_csrf", "nope").param("action", "add")
                .param("source", "account0").param("target", "inbox0")).andExpect(status().isForbidden());
        mvc.perform(post(PAGE).cookie(adminBrowser.cookie()).param("_csrf", memberBrowser.csrf()).param("action", "add")
                .param("source", "account0").param("target", "inbox0")).andExpect(status().isForbidden());
        mvc.perform(post(PAGE).param("_csrf", adminBrowser.csrf()).param("action", "add").param("source", "account0")
                .param("target", "inbox0")).andExpect(status().isForbidden());
        // A member with a valid token of their own is not an admin.
        mvc.perform(form(memberBrowser, "action", "add", "source", "account0", "target", "inbox0"))
                .andExpect(status().isForbidden());
        assertThat(links()).isZero();
        // Nor may the admin change another tenant's links.
        IdentityData.tenant(jdbc, "acme", "Acme");
        mvc.perform(post("/admin/t/acme/agent-links").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .cookie(adminBrowser.cookie()).param("_csrf", adminBrowser.csrf()).param("action", "add")
                .param("source", "account0").param("target", "inbox0")).andExpect(status().isForbidden());
        assertThat(links()).isZero();
    }

    @Test
    void addTickScopesEnableAndDisableALinkWithAnAuditLine(CapturedOutput output) throws Exception {
        assertThat(location(form(adminBrowser, "action", "add", "source", "account0", "target", "inbox0")))
                .isEqualTo(PAGE + "?msg=added");
        assertThat(state()).isEqualTo("false:");
        assertThat(output.getOut()).contains("agent_link_change tenant=smalltech source=account0 target=inbox0 "
                + "before=none after=disabled[] by=" + admin);
        assertThat(location(form(adminBrowser, "action", "add", "source", "account0", "target", "inbox0")))
                .isEqualTo(PAGE + "?msg=exists");

        String page = mvc.perform(get(PAGE).cookie(adminBrowser.cookie())).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("account0 → inbox0")
                .contains("name=\"scope\" value=\"inbox0:invoices.read\">")
                .contains("name=\"scope\" value=\"inbox0:mailboxes.read\">")
                .contains("A link lets account0 act for a person who has access to both agents, with only the scopes "
                        + "ticked. Zer0 checks the person's roles on every call.")
                .contains(">Enable</button>");

        assertThat(location(form(adminBrowser, "action", "scopes", "source", "account0", "target", "inbox0", "scope",
                "inbox0:invoices.read"))).isEqualTo(PAGE + "?msg=saved");
        assertThat(state()).isEqualTo("false:inbox0:invoices.read");
        assertThat(output.getOut()).contains("before=disabled[] after=disabled[inbox0:invoices.read] by=" + admin);

        assertThat(location(form(ownerBrowser, "action", "enable", "source", "account0", "target", "inbox0")))
                .isEqualTo(PAGE + "?msg=saved");
        assertThat(state()).isEqualTo("true:inbox0:invoices.read");
        assertThat(output.getOut()).contains("before=disabled[inbox0:invoices.read] after=enabled[inbox0:invoices.read] "
                + "by=" + owner);
        page = mvc.perform(get(PAGE).cookie(adminBrowser.cookie())).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("value=\"inbox0:invoices.read\" checked>").contains(">Disable</button>")
                .contains("owner@smalltech.in");

        // Untick everything.
        location(form(adminBrowser, "action", "scopes", "source", "account0", "target", "inbox0"));
        assertThat(state()).isEqualTo("true:");
        location(form(adminBrowser, "action", "scopes", "source", "account0", "target", "inbox0", "scope",
                "inbox0:mailboxes.read", "scope", "inbox0:invoices.read"));
        assertThat(state()).isEqualTo("true:inbox0:invoices.read inbox0:mailboxes.read");

        assertThat(location(form(adminBrowser, "action", "disable", "source", "account0", "target", "inbox0")))
                .isEqualTo(PAGE + "?msg=saved");
        assertThat(state()).startsWith("false:");
        assertThat(output.getOut()).contains("after=disabled[inbox0:invoices.read inbox0:mailboxes.read] by=" + admin);
        assertThat(jdbc.sql("SELECT updated_by FROM agent_link").query(String.class).single()).isEqualTo(admin);
    }

    @Test
    void badChangesAreRefusedWithoutChangingAnything() throws Exception {
        // Source = target, agents that are not OIDC clients and MCP agents.
        assertThat(location(form(adminBrowser, "action", "add", "source", "inbox0", "target", "inbox0")))
                .isEqualTo(PAGE + "?msg=same");
        assertThat(location(form(adminBrowser, "action", "add", "source", "account0", "target", "tools0")))
                .isEqualTo(PAGE + "?msg=unknown-agent");
        assertThat(location(form(adminBrowser, "action", "add", "source", "signin0", "target", "inbox0")))
                .isEqualTo(PAGE + "?msg=unknown-agent");
        assertThat(location(form(adminBrowser, "action", "add", "source", "../x", "target", "inbox0")))
                .isEqualTo(PAGE + "?msg=bad-input");
        assertThat(links()).isZero();
        // A scope the target does not offer.
        location(form(adminBrowser, "action", "add", "source", "account0", "target", "inbox0"));
        assertThat(location(form(adminBrowser, "action", "scopes", "source", "account0", "target", "inbox0", "scope",
                "inbox0:delete.everything"))).isEqualTo(PAGE + "?msg=bad-scope");
        assertThat(state()).isEqualTo("false:");
        // A link that does not exist.
        assertThat(location(form(adminBrowser, "action", "enable", "source", "inbox0", "target", "account0")))
                .isEqualTo(PAGE + "?msg=not-found");
        assertThat(location(form(adminBrowser, "action", "explode", "source", "account0", "target", "inbox0")))
                .isEqualTo(PAGE + "?msg=bad-input");
        assertThat(state()).isEqualTo("false:");
    }
}
