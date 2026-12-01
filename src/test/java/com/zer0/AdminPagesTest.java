package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.identity.OidcClients;
import com.zer0.support.IdentityData;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The admin pages: only owners/admins, CSRF on every change, owner rules, OIDC clients for operators. */
@SpringBootTest(properties = {"zer0.admin-token=" + AdminPagesTest.TOKEN, "zer0.identity.operators=owner@smalltech.in"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AdminPagesTest {

    static final String TOKEN = "admin-pages-token-77";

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
        owner = IdentityData.user(jdbc, "owner@smalltech.in");
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        member = IdentityData.user(jdbc, "member@smalltech.in");
        IdentityData.member(jdbc, "smalltech", owner, "owner");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        IdentityData.member(jdbc, "smalltech", member, "member");
        IdentityData.role(jdbc, "smalltech", member, "tools0", "viewer");
        ownerBrowser = IdentityData.signIn(jdbc, owner);
        adminBrowser = IdentityData.signIn(jdbc, admin);
        memberBrowser = IdentityData.signIn(jdbc, member);
    }

    MockHttpServletRequestBuilder form(String path, IdentityData.Browser b, String... fields) {
        var req = post(path).contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(b.cookie()).param("_csrf", b.csrf());
        for (int i = 0; i < fields.length; i += 2) {
            req.param(fields[i], fields[i + 1]);
        }
        return req;
    }

    String tenantRole(String user) {
        return jdbc.sql("SELECT tenant_role FROM membership WHERE user_id = ?").param(user).query(String.class).optional()
                .orElse(null);
    }

    String role(String user, String agent) {
        return jdbc.sql("SELECT role FROM agent_role WHERE user_id = ? AND agent = ?").param(user).param(agent)
                .query(String.class).optional().orElse(null);
    }

    @Test
    void pagesNeedASignInAndAnAdminRole() throws Exception {
        for (String path : List.of("/admin", "/admin/t/smalltech", "/admin/clients")) {
            assertThat(mvc.perform(get(path)).andExpect(status().isFound()).andReturn().getResponse().getHeader("Location"))
                    .startsWith("/login?return_to=");
            mvc.perform(get(path).cookie(memberBrowser.cookie())).andExpect(status().isForbidden());
        }
        String page = mvc.perform(get("/admin/t/smalltech").cookie(adminBrowser.cookie())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("member@smalltech.in").contains("owner@smalltech.in").contains("role." + member + ".tools0")
                .contains("name=\"_csrf\" value=\"" + adminBrowser.csrf() + "\"");
        // Admins of one tenant are not admins of another.
        IdentityData.tenant(jdbc, "acme", "Acme");
        mvc.perform(get("/admin/t/acme").cookie(adminBrowser.cookie())).andExpect(status().isForbidden());
        mvc.perform(get("/admin/t/..%2Fx").cookie(adminBrowser.cookie())).andExpect(status().is4xxClientError());
        // OIDC clients are for owners of the default tenant only.
        mvc.perform(get("/admin/clients").cookie(adminBrowser.cookie())).andExpect(status().isForbidden());
        mvc.perform(get("/admin/clients").cookie(ownerBrowser.cookie())).andExpect(status().isOk());
    }

    @Test
    void everyChangeNeedsTheCsrfTokenAndAnAdmin() throws Exception {
        String field = "role." + member + ".sales0";
        // No token, a wrong token, another session's token: refused, nothing changes.
        mvc.perform(post("/admin/t/smalltech/roles").cookie(adminBrowser.cookie()).param(field, "editor"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/admin/t/smalltech/roles").cookie(adminBrowser.cookie()).param("_csrf", "nope").param(field, "editor"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/admin/t/smalltech/roles").cookie(adminBrowser.cookie()).param("_csrf", memberBrowser.csrf())
                .param(field, "editor")).andExpect(status().isForbidden());
        // A member with a valid token of their own is not an admin.
        mvc.perform(form("/admin/t/smalltech/roles", memberBrowser, field, "admin")).andExpect(status().isForbidden());
        assertThat(role(member, "sales0")).isNull();

        mvc.perform(form("/admin/t/smalltech/roles", adminBrowser, field, "editor", "role." + member + ".tools0", ""))
                .andExpect(status().isSeeOther());
        assertThat(role(member, "sales0")).isEqualTo("editor");
        assertThat(role(member, "tools0")).isNull();
        // Junk in the grid is skipped.
        mvc.perform(form("/admin/t/smalltech/roles", adminBrowser, "role." + member + ".sales0", "superuser",
                "role.u_notamember.sales0", "viewer")).andExpect(status().isSeeOther());
        assertThat(role(member, "sales0")).isEqualTo("editor");
        assertThat(jdbc.sql("SELECT count(*) FROM agent_role WHERE user_id = 'u_notamember'").query(Long.class).single())
                .isZero();
    }

    @Test
    void onlyOwnersChangeOwnersAndTheLastOwnerStays() throws Exception {
        mvc.perform(form("/admin/t/smalltech/members/role", adminBrowser, "user", member, "tenant_role", "owner"))
                .andExpect(status().isSeeOther());
        assertThat(tenantRole(member)).isEqualTo("member");
        mvc.perform(form("/admin/t/smalltech/members/role", adminBrowser, "user", owner, "tenant_role", "member"))
                .andExpect(status().isSeeOther());
        mvc.perform(form("/admin/t/smalltech/members/remove", adminBrowser, "user", owner)).andExpect(status().isSeeOther());
        assertThat(tenantRole(owner)).isEqualTo("owner");
        // The only owner cannot demote or remove themselves.
        mvc.perform(form("/admin/t/smalltech/members/role", ownerBrowser, "user", owner, "tenant_role", "admin"))
                .andExpect(status().isSeeOther());
        mvc.perform(form("/admin/t/smalltech/members/remove", ownerBrowser, "user", owner)).andExpect(status().isSeeOther());
        assertThat(tenantRole(owner)).isEqualTo("owner");

        mvc.perform(form("/admin/t/smalltech/members/role", adminBrowser, "user", member, "tenant_role", "admin"))
                .andExpect(status().isSeeOther());
        assertThat(tenantRole(member)).isEqualTo("admin");
        mvc.perform(form("/admin/t/smalltech/members/role", ownerBrowser, "user", member, "tenant_role", "owner"))
                .andExpect(status().isSeeOther());
        assertThat(tenantRole(member)).isEqualTo("owner");
        mvc.perform(form("/admin/t/smalltech/members/remove", ownerBrowser, "user", admin)).andExpect(status().isSeeOther());
        assertThat(tenantRole(admin)).isNull();
    }

    @Test
    void anInviteWaitsForTheFirstSignInOrAppliesToSomeoneKnown() throws Exception {
        mvc.perform(form("/admin/t/smalltech/invites", adminBrowser, "email", "New@Gmail.com", "tenant_role", "member"))
                .andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT email || ':' || tenant_role FROM invite").query(String.class).list())
                .containsExactly("new@gmail.com:member");
        String page = mvc.perform(get("/admin/t/smalltech").cookie(adminBrowser.cookie())).andReturn().getResponse()
                .getContentAsString();
        assertThat(page).contains("new@gmail.com");
        // An admin cannot invite an owner; a bad address is refused.
        mvc.perform(form("/admin/t/smalltech/invites", adminBrowser, "email", "x@gmail.com", "tenant_role", "owner"))
                .andExpect(status().isSeeOther());
        mvc.perform(form("/admin/t/smalltech/invites", adminBrowser, "email", "not-an-email", "tenant_role", "member"))
                .andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT count(*) FROM invite").query(Long.class).single()).isEqualTo(1);
        // Someone Zer0 knows is not added: they accept on My access, then get the default roles.
        String known = IdentityData.user(jdbc, "known@gmail.com");
        mvc.perform(form("/admin/t/smalltech/invites", adminBrowser, "email", "known@gmail.com", "tenant_role", "member"))
                .andExpect(status().isSeeOther());
        assertThat(tenantRole(known)).isNull();
        IdentityData.Browser kb = IdentityData.signIn(jdbc, known);
        assertThat(mvc.perform(get("/me").cookie(kb.cookie())).andReturn().getResponse().getContentAsString())
                .contains("smallTech").contains("/me/invites/accept");
        mvc.perform(form("/me/invites/accept", kb, "tenant", "smalltech")).andExpect(status().isSeeOther());
        assertThat(tenantRole(known)).isEqualTo("member");
        assertThat(role(known, "tools0")).isEqualTo("viewer");
        mvc.perform(form("/admin/t/smalltech/invites/cancel", adminBrowser, "email", "new@gmail.com"))
                .andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT count(*) FROM invite").query(Long.class).single()).isZero();
    }

    @Test
    void preassignedRolesWaitForTheJoinAndWinOverTheDefaults() throws Exception {
        mvc.perform(form("/admin/t/smalltech/preassign", adminBrowser, "email", "Bhavya@SmallTech.in", "pre.sales0",
                "admin", "pre.tools0", "", "pre.chatbot0", "editor")).andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT email || ':' || agent || ':' || role FROM preassigned_role ORDER BY agent")
                .query(String.class).list()).containsExactly("bhavya@smalltech.in:chatbot0:editor",
                        "bhavya@smalltech.in:sales0:admin");
        assertThat(mvc.perform(get("/admin/t/smalltech").cookie(adminBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).contains("bhavya@smalltech.in");
        // Nothing is granted before the person joins; a member cannot set them; a bad role is refused.
        mvc.perform(form("/admin/t/smalltech/preassign", memberBrowser, "email", "x@smalltech.in", "pre.sales0", "admin"))
                .andExpect(status().isForbidden());
        mvc.perform(form("/admin/t/smalltech/preassign", adminBrowser, "email", "y@smalltech.in", "pre.sales0", "god"))
                .andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT count(DISTINCT email) FROM preassigned_role").query(Long.class).single()).isEqualTo(1);

        // Joining (here: an accepted invite; domain auto-join uses the same join) applies them over the defaults.
        String bhavya = IdentityData.user(jdbc, "bhavya@smalltech.in");
        assertThat(role(bhavya, "sales0")).isNull();
        mvc.perform(form("/admin/t/smalltech/invites", adminBrowser, "email", "bhavya@smalltech.in", "tenant_role",
                "member")).andExpect(status().isSeeOther());
        IdentityData.Browser bb = IdentityData.signIn(jdbc, bhavya);
        mvc.perform(form("/me/invites/accept", bb, "tenant", "smalltech")).andExpect(status().isSeeOther());
        assertThat(role(bhavya, "sales0")).isEqualTo("admin");
        assertThat(role(bhavya, "chatbot0")).isEqualTo("editor");
        assertThat(role(bhavya, "tools0")).isEqualTo("viewer"); // the default, as none was pre-assigned
        assertThat(jdbc.sql("SELECT count(*) FROM preassigned_role").query(Long.class).single()).isZero();

        // For someone who is already a member, the form sets their roles directly.
        mvc.perform(form("/admin/t/smalltech/preassign", adminBrowser, "email", "member@smalltech.in", "pre.sales0",
                "editor")).andExpect(status().isSeeOther());
        assertThat(role(member, "sales0")).isEqualTo("editor");
        assertThat(jdbc.sql("SELECT count(*) FROM preassigned_role").query(Long.class).single()).isZero();

        // Cancel.
        mvc.perform(form("/admin/t/smalltech/preassign", adminBrowser, "email", "z@smalltech.in", "pre.sales0", "viewer"))
                .andExpect(status().isSeeOther());
        mvc.perform(form("/admin/t/smalltech/preassign/cancel", adminBrowser, "email", "z@smalltech.in"))
                .andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT count(*) FROM preassigned_role").query(Long.class).single()).isZero();
    }

    @Test
    void domainAndDefaultRolesAreSettable() throws Exception {
        mvc.perform(form("/admin/t/smalltech/settings", ownerBrowser, "google_domain", "SmallTech.IN",
                "default.tools0", "viewer", "default.sales0", "editor", "default.cloud0", "")).andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT google_domain FROM tenant WHERE slug = 'smalltech'").query(String.class).single())
                .isEqualTo("smalltech.in");
        assertThat(jdbc.sql("SELECT agent || ':' || role FROM tenant_default_role ORDER BY agent").query(String.class).list())
                .containsExactly("sales0:editor", "tools0:viewer");
        mvc.perform(form("/admin/t/smalltech/settings", ownerBrowser, "google_domain", "")).andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT google_domain FROM tenant WHERE slug = 'smalltech'").query(String.class).optional())
                .isEmpty();
        mvc.perform(form("/admin/t/smalltech/settings", ownerBrowser, "google_domain", "evil\"><script>"))
                .andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT google_domain FROM tenant WHERE slug = 'smalltech'").query(String.class).optional())
                .isEmpty();
    }

    @Test
    void aRotatedClientSecretIsShownOnceAndThenAuthenticates() throws Exception {
        mvc.perform(form("/admin/clients", ownerBrowser, "client_id", "cloud0", "redirect_uris",
                "https://cloud0.smalltech.in/auth/zer0/callback\nhttp://evil.example/cb")).andExpect(status().isSeeOther());
        assertThat(clients.find("cloud0")).isEmpty(); // a plain-http non-local URI is refused
        mvc.perform(form("/admin/clients", ownerBrowser, "client_id", "cloud0", "redirect_uris",
                "https://cloud0.smalltech.in/auth/zer0/callback")).andExpect(status().isSeeOther());
        assertThat(clients.find("cloud0").orElseThrow().redirectUris())
                .containsExactly("https://cloud0.smalltech.in/auth/zer0/callback");
        mvc.perform(form("/admin/clients/cloud0/rotate", adminBrowser)).andExpect(status().isForbidden());

        MockHttpServletResponse r = mvc.perform(form("/admin/clients/cloud0/rotate", ownerBrowser))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(r.getHeader("Cache-Control")).contains("no-store");
        Matcher m = Pattern.compile("class=\"secret\">([^<]+)<").matcher(r.getContentAsString());
        assertThat(m.find()).isTrue();
        String secret = m.group(1);
        assertThat(clients.authenticate("cloud0", secret)).isPresent();
        assertThat(clients.authenticate("cloud0", secret + "x")).isEmpty();
        // Never shown again.
        assertThat(mvc.perform(get("/admin/clients").cookie(ownerBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).doesNotContain(secret);
        // Rotating again replaces it.
        mvc.perform(form("/admin/clients/cloud0/rotate", ownerBrowser)).andExpect(status().isOk());
        assertThat(clients.authenticate("cloud0", secret)).isEmpty();
    }

    @Test
    void turnsAndFeedbackSummaryAcceptAnAdminSignInAsWellAsTheToken() throws Exception {
        for (String path : List.of("/admin/turns", "/admin/feedback/summary")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).cookie(memberBrowser.cookie())).andExpect(status().isUnauthorized());
            mvc.perform(get(path).cookie(adminBrowser.cookie())).andExpect(status().isOk());
            mvc.perform(get(path).cookie(ownerBrowser.cookie())).andExpect(status().isOk());
            mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isOk());
            mvc.perform(get(path).header("Authorization", "Basic " + Base64.getEncoder().encodeToString(TOKEN.getBytes())))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void pagesCarrySecurityHeadersAndEscapeWhatPeopleTyped() throws Exception {
        jdbc.sql("UPDATE app_user SET name = '<script>alert(1)</script>' WHERE id = ?").param(member).update();
        MockHttpServletResponse r = mvc.perform(get("/admin/t/smalltech").cookie(adminBrowser.cookie())).andReturn()
                .getResponse();
        assertThat(r.getContentAsString()).doesNotContain("<script>").contains("&lt;script&gt;");
        assertThat(r.getHeader("Content-Security-Policy")).contains("frame-ancestors 'none'");
        assertThat(r.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(r.getHeader("Cache-Control")).contains("no-store");
    }

    /** Review finding 2: two owners demoting each other at once must leave one owner. */
    @Test
    void twoOwnersDemotingEachOtherAtOnceLeaveAnOwner() throws Exception {
        int zero = 0;
        for (int i = 0; i < 30; i++) {
            jdbc.sql("UPDATE membership SET tenant_role = 'owner' WHERE user_id IN (?, ?)").param(owner).param(admin).update();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            var latch = new java.util.concurrent.CountDownLatch(1);
            var f1 = pool.submit(() -> {
                latch.await();
                return mvc.perform(form("/admin/t/smalltech/members/role", ownerBrowser, "user", admin, "tenant_role",
                        "member")).andReturn();
            });
            var f2 = pool.submit(() -> {
                latch.await();
                return mvc.perform(form("/admin/t/smalltech/members/remove", adminBrowser, "user", owner)).andReturn();
            });
            latch.countDown();
            f1.get();
            f2.get();
            pool.shutdown();
            long owners = jdbc.sql("SELECT count(*) FROM membership WHERE tenant = 'smalltech' AND tenant_role = 'owner'")
                    .query(Long.class).single();
            if (owners == 0) {
                zero++;
            }
        }
        assertThat(zero).isZero();
    }

    /** Review finding 3: a tenant admin can neither claim another domain nor pull in people from elsewhere. */
    @Test
    void anotherTenantsAdminCannotClaimADomainOrPullPeopleIn() throws Exception {
        IdentityData.tenant(jdbc, "acme", "Acme");
        String evil = IdentityData.user(jdbc, "evil@acme.com");
        IdentityData.member(jdbc, "acme", evil, "owner");
        IdentityData.Browser eb = IdentityData.signIn(jdbc, evil);
        mvc.perform(form("/admin/t/acme/settings", eb, "google_domain", "smalltech.in", "default.sales0", "admin"))
                .andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT google_domain FROM tenant WHERE slug = 'acme'").query(String.class).optional()).isEmpty();
        // Same answer whether the email is known or not; nobody is added without accepting.
        String known = mvc.perform(form("/admin/t/acme/invites", eb, "email", "owner@smalltech.in", "tenant_role", "member"))
                .andExpect(status().isSeeOther()).andReturn().getResponse().getHeader("Location");
        String unknown = mvc.perform(form("/admin/t/acme/invites", eb, "email", "nobody@smalltech.in", "tenant_role",
                "member")).andExpect(status().isSeeOther()).andReturn().getResponse().getHeader("Location");
        assertThat(known).isEqualTo(unknown);
        assertThat(jdbc.sql("SELECT count(*) FROM membership WHERE tenant = 'acme' AND user_id = ?").param(owner)
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM agent_role WHERE tenant = 'acme' AND user_id = ?").param(owner)
                .query(Long.class).single()).isZero();
        // The invited person can decline.
        mvc.perform(form("/me/invites/decline", ownerBrowser, "tenant", "acme")).andExpect(status().isSeeOther());
        assertThat(jdbc.sql("SELECT count(*) FROM invite WHERE tenant = 'acme' AND email = 'owner@smalltech.in'")
                .query(Long.class).single()).isZero();
        // Accepting needs the CSRF token.
        mvc.perform(post("/me/invites/accept").cookie(ownerBrowser.cookie()).param("tenant", "acme"))
                .andExpect(status().isForbidden());
    }

    /** Re-review: the four-way variant (demote and remove from both sides at once) also leaves an owner. */
    @Test
    void fourConcurrentOwnerChangesLeaveAnOwner() throws Exception {
        int zero = 0;
        for (int i = 0; i < 30; i++) {
            jdbc.sql("UPDATE membership SET tenant_role = 'owner' WHERE user_id IN (?, ?)").param(owner).param(admin).update();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
            var latch = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<?>> all = List.of(
                    pool.submit(() -> {
                        latch.await();
                        return mvc.perform(form("/admin/t/smalltech/members/role", ownerBrowser, "user", admin,
                                "tenant_role", "member")).andReturn();
                    }),
                    pool.submit(() -> {
                        latch.await();
                        return mvc.perform(form("/admin/t/smalltech/members/role", adminBrowser, "user", owner,
                                "tenant_role", "member")).andReturn();
                    }),
                    pool.submit(() -> {
                        latch.await();
                        return mvc.perform(form("/admin/t/smalltech/members/remove", ownerBrowser, "user", admin)).andReturn();
                    }),
                    pool.submit(() -> {
                        latch.await();
                        return mvc.perform(form("/admin/t/smalltech/members/remove", adminBrowser, "user", owner)).andReturn();
                    }));
            latch.countDown();
            for (var f : all) {
                f.get();
            }
            pool.shutdown();
            long owners = jdbc.sql("SELECT count(*) FROM membership WHERE tenant = 'smalltech' AND tenant_role = 'owner'")
                    .query(Long.class).single();
            if (owners == 0) {
                zero++;
            }
            for (String u : List.of(owner, admin)) {
                jdbc.sql("INSERT INTO membership (tenant, user_id, tenant_role) VALUES ('smalltech', ?, 'owner') "
                        + "ON CONFLICT DO NOTHING").param(u).update();
            }
        }
        assertThat(zero).isZero();
    }
}
