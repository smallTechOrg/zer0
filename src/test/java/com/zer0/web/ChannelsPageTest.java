package com.zer0.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.slack.ChannelSettings;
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

/**
 * The channels page (SMA-191 Phase 6): owners and admins only, CSRF on every change, On / Quiet / Off per channel of
 * the tenant's Slack workspaces, who set it and when. Also {@link ChannelSettings} itself (V8).
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class ChannelsPageTest {

    static final String PAGE = "/admin/t/smalltech/channels";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ChannelSettings settings;

    String owner;
    String admin;
    String member;
    IdentityData.Browser ownerBrowser;
    IdentityData.Browser adminBrowser;
    IdentityData.Browser memberBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        jdbc.sql("TRUNCATE channel_setting, quiet_thread, channel_brief, background_spend, nudge_post, tracked_item")
                .update();
        owner = IdentityData.user(jdbc, "owner@smalltech.in");
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        member = IdentityData.user(jdbc, "member@smalltech.in");
        IdentityData.member(jdbc, "smalltech", owner, "owner");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        IdentityData.member(jdbc, "smalltech", member, "member");
        ownerBrowser = IdentityData.signIn(jdbc, owner);
        adminBrowser = IdentityData.signIn(jdbc, admin);
        memberBrowser = IdentityData.signIn(jdbc, member);
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech')").update();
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

    @Test
    void settingsDefaultToOnAndRememberModesQuietThreadsAndTheIntro() {
        assertThat(settings.mode("C1")).isEqualTo("on");
        assertThat(settings.channels("T1")).isEmpty();
        settings.touch("C1", "T1", null);
        settings.touch("C1", "T1", "zer0-test");
        settings.touch("C1", null, null);
        assertThat(settings.channels("T1")).singleElement().isEqualTo(
                new ChannelSettings.Channel("C1", "zer0-test", "on", null, null));

        settings.setMode("C1", "quiet", "USAI");
        assertThat(settings.mode("C1")).isEqualTo("quiet");
        ChannelSettings.Channel c = settings.channels("T1").getFirst();
        assertThat(c.setBy()).isEqualTo("USAI");
        assertThat(c.setAt()).isNotNull();
        // setMode on a channel without a row creates it.
        settings.setMode("C2", "off", "zer0:x");
        assertThat(settings.mode("C2")).isEqualTo("off");
        assertThatThrownBy(() -> settings.setMode("C1", "loud", "USAI")).isInstanceOf(IllegalArgumentException.class);
        assertThat(settings.mode("C1")).isEqualTo("quiet");

        assertThat(settings.threadQuiet("C1", "100.1")).isFalse();
        settings.setThreadQuiet("C1", "100.1", true, "USAI");
        settings.setThreadQuiet("C1", "100.1", true, "UVAR");
        assertThat(settings.threadQuiet("C1", "100.1")).isTrue();
        assertThat(settings.threadQuiet("C1", "200.1")).isFalse();
        assertThat(settings.threadQuiet("C9", "100.1")).isFalse();
        settings.setThreadQuiet("C1", "100.1", false, "UVAR");
        assertThat(settings.threadQuiet("C1", "100.1")).isFalse();

        // The intro once per channel, ever; also for a channel Zer0 had not heard from.
        assertThat(settings.markIntroduced("C1", "T1")).isTrue();
        assertThat(settings.markIntroduced("C1", "T1")).isFalse();
        assertThat(settings.markIntroduced("C3", "T1")).isTrue();
        assertThat(settings.markIntroduced("C3", "T1")).isFalse();
        assertThat(settings.channels("T1")).extracting(ChannelSettings.Channel::id).containsExactly("C3", "C1");
    }

    @Test
    void onlyOwnersAndAdminsOfTheTenantSeeThePage() throws Exception {
        assertThat(mvc.perform(get(PAGE)).andExpect(status().isFound()).andReturn().getResponse().getHeader("Location"))
                .startsWith("/login?return_to=");
        mvc.perform(get(PAGE).cookie(memberBrowser.cookie())).andExpect(status().isForbidden());
        IdentityData.tenant(jdbc, "acme", "Acme");
        mvc.perform(get("/admin/t/acme/channels").cookie(adminBrowser.cookie())).andExpect(status().isForbidden());
        for (IdentityData.Browser b : List.of(ownerBrowser, adminBrowser)) {
            assertThat(page(b)).contains("Channels").contains("No channels yet");
        }
        settings.touch("C1", "T1", "zer0-test");
        for (IdentityData.Browser b : List.of(ownerBrowser, adminBrowser)) {
            assertThat(page(b)).contains("#zer0-test").doesNotContain("No channels yet")
                    .contains("name=\"_csrf\" value=\"" + b.csrf() + "\"");
        }
        // The tenant page links here.
        assertThat(mvc.perform(get("/admin/t/smalltech").cookie(adminBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).contains("href=\"" + PAGE + "\"");
    }

    @Test
    void theAdminSwitchesAChannelOffAndThePageShowsWhoAndWhen(CapturedOutput output) throws Exception {
        settings.touch("C1", "T1", "zer0-test");
        settings.touch("C2", "T1", "general");
        settings.touch("COTHER", "T9", "elsewhere");
        String page = page(adminBrowser);
        assertThat(page).contains("#zer0-test").contains("#general").doesNotContain("elsewhere")
                .contains("value=\"on\" checked> On").contains("> Quiet").contains("> Off");
        assertThat(page.indexOf("#general")).isLessThan(page.indexOf("#zer0-test"));

        assertThat(location(form(adminBrowser, "channel", "C1", "mode", "off"))).isEqualTo(PAGE + "?msg=saved");
        assertThat(settings.mode("C1")).isEqualTo("off");
        assertThat(settings.mode("C2")).isEqualTo("on");
        assertThat(jdbc.sql("SELECT mode_set_by FROM channel_setting WHERE channel_id = 'C1'").query(String.class)
                .single()).isEqualTo("zer0:" + admin);
        assertThat(output.getOut()).contains("channel_mode_change channel=C1 before=on after=off by=zer0:" + admin);

        page = page(ownerBrowser);
        String row = page.substring(page.indexOf("#zer0-test"));
        row = row.substring(0, row.indexOf("</tr>"));
        assertThat(row).contains("value=\"off\" checked> Off").contains("admin@smalltech.in").contains(" UTC");

        assertThat(location(form(ownerBrowser, "channel", "C1", "mode", "quiet"))).isEqualTo(PAGE + "?msg=saved");
        assertThat(settings.mode("C1")).isEqualTo("quiet");
        // A mode set from Slack shows the Slack user.
        settings.setMode("C2", "quiet", "USAI");
        assertThat(page(adminBrowser)).contains("Slack USAI");
        assertThat(mvc.perform(get(PAGE + "?msg=saved").cookie(adminBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).contains("It takes effect on the next message.");
    }

    @Test
    void everyChangeNeedsTheCsrfTokenAndAnAdmin() throws Exception {
        settings.touch("C1", "T1", "zer0-test");
        mvc.perform(post(PAGE).cookie(adminBrowser.cookie()).param("channel", "C1").param("mode", "off"))
                .andExpect(status().isForbidden());
        mvc.perform(post(PAGE).cookie(adminBrowser.cookie()).param("_csrf", "nope").param("channel", "C1")
                .param("mode", "off")).andExpect(status().isForbidden());
        mvc.perform(post(PAGE).cookie(adminBrowser.cookie()).param("_csrf", memberBrowser.csrf()).param("channel", "C1")
                .param("mode", "off")).andExpect(status().isForbidden());
        mvc.perform(post(PAGE).param("_csrf", adminBrowser.csrf()).param("channel", "C1").param("mode", "off"))
                .andExpect(status().isForbidden());
        mvc.perform(form(memberBrowser, "channel", "C1", "mode", "off")).andExpect(status().isForbidden());
        // Nor may the admin change another tenant's channels.
        IdentityData.tenant(jdbc, "acme", "Acme");
        mvc.perform(post("/admin/t/acme/channels").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .cookie(adminBrowser.cookie()).param("_csrf", adminBrowser.csrf()).param("channel", "C1")
                .param("mode", "off")).andExpect(status().isForbidden());
        assertThat(settings.mode("C1")).isEqualTo("on");
    }

    @Test
    void badModesAndOtherWorkspacesChannelsAreRefused() throws Exception {
        settings.touch("C1", "T1", "zer0-test");
        settings.touch("COTHER", "T9", "elsewhere");
        assertThat(location(form(adminBrowser, "channel", "C1", "mode", "loud"))).isEqualTo(PAGE + "?msg=bad-input");
        assertThat(location(form(adminBrowser, "channel", "C1"))).isEqualTo(PAGE + "?msg=bad-input");
        assertThat(location(form(adminBrowser, "mode", "off"))).isEqualTo(PAGE + "?msg=bad-input");
        assertThat(location(form(adminBrowser, "channel", "COTHER", "mode", "off"))).isEqualTo(PAGE + "?msg=not-found");
        assertThat(location(form(adminBrowser, "channel", "CNEW", "mode", "off"))).isEqualTo(PAGE + "?msg=not-found");
        assertThat(settings.mode("C1")).isEqualTo("on");
        assertThat(settings.mode("COTHER")).isEqualTo("on");
        assertThat(settings.mode("CNEW")).isEqualTo("on");
        // Names are escaped.
        settings.touch("C3", "T1", "<script>x</script>");
        assertThat(page(adminBrowser)).doesNotContain("<script>x").contains("&lt;script&gt;");
    }

    /** Phase 8: each channel's brief (escaped, line breaks kept) and the background spend this month. */
    @Test
    void thePageShowsEachChannelsBriefAndTheBackgroundSpend() throws Exception {
        settings.touch("C1", "T1", "zer0-test");
        settings.touch("C2", "T1", "general");
        String empty = page(adminBrowser);
        assertThat(empty).contains("Background spend this month (channel briefs): $0.00 of $50.00.")
                .contains("No brief yet");

        jdbc.sql("""
                INSERT INTO channel_brief (channel_id, kind, brief, text, last_ts, updated_at)
                VALUES ('C1', 'channel', '{}', ?, '1.000001', '2026-12-10T08:30:00Z')""")
                .param("Purpose: launch the <b>pricing</b> page.\nOpen asks: Vartika asked Ravi for the logs (thread 1.1)")
                .update();
        // A DM brief never shows on the channels page.
        jdbc.sql("INSERT INTO channel_brief (channel_id, kind, text) VALUES ('DSAI', 'dm', 'Sai DM summary')").update();
        jdbc.sql("INSERT INTO background_spend (kind, channel_id, cost_usd) VALUES ('brief', 'C1', 12.345)").update();

        String page = page(ownerBrowser);
        String row = page.substring(page.indexOf("#zer0-test"));
        row = row.substring(0, row.indexOf("</tr>"));
        assertThat(row).contains("Purpose: launch the &lt;b&gt;pricing&lt;/b&gt; page.<br>Open asks: Vartika asked Ravi")
                .contains("Updated 2026-12-10 08:30 UTC");
        String general = page.substring(page.indexOf("#general"));
        assertThat(general.substring(0, general.indexOf("</tr>"))).contains("No brief yet");
        assertThat(page).doesNotContain("Sai DM summary").contains("$12.35 of $50.00.")
                .doesNotContain("The cap is reached");

        jdbc.sql("INSERT INTO background_spend (kind, channel_id, cost_usd) VALUES ('brief', 'C1', 40)").update();
        assertThat(page(adminBrowser)).contains("$52.35 of $50.00.").contains("The cap is reached")
                .contains("Answers continue.");
        // Members still may not see it.
        mvc.perform(get(PAGE).cookie(memberBrowser.cookie())).andExpect(status().isForbidden());
    }

    /** Phase 9: the nudges, roundups and unasked replies of the last 30 days per channel. */
    @Test
    void thePageShowsTheUnaskedPostsOfTheLast30DaysPerChannel() throws Exception {
        settings.touch("C1", "T1", "zer0-test");
        settings.touch("C2", "T1", "general");
        String empty = page(adminBrowser);
        String row = empty.substring(empty.indexOf("#zer0-test"));
        assertThat(row.substring(0, row.indexOf("</tr>"))).contains("0 nudges, 0 roundups, 0 unasked replies");
        assertThat(empty).contains("<th>Unasked (30 days)</th>");

        jdbc.sql("""
                INSERT INTO nudge_post (kind, channel_id, thread_ts, items, text, message_ts, created_at) VALUES
                ('nudge', 'C1', '1.1', 1, '<@USAI> SMA-12 “Fix <login>” was due 8 Dec. Still on?', '9.1', now() - interval '1 day'),
                ('roundup', 'C1', NULL, 3, 'Weekly roundup: 3 open items here may need a look.', '9.2', now() - interval '2 days'),
                ('nudge', 'C1', '1.2', 1, 'An old nudge from long ago', '9.3', now() - interval '40 days'),
                ('nudge', 'C2', '2.1', 1, 'General nudge', '9.4', now() - interval '3 days')""").update();
        // An unasked (PROACTIVE) reply in C1, and one in a DM that is not on this page.
        long conv = jdbc.sql("""
                INSERT INTO conversation (channel_id, thread_ts, is_dm) VALUES ('C1', '1.5', false) RETURNING id""")
                .query(Long.class).single();
        jdbc.sql("INSERT INTO turn (conversation_id, question, reply, outcome) VALUES (?, 'q', 'r', 'PROACTIVE')")
                .param(conv).update();
        jdbc.sql("INSERT INTO turn (conversation_id, question, reply, outcome) VALUES (?, 'q', 'r', 'REPLIED')")
                .param(conv).update();

        String page = page(ownerBrowser);
        String c1 = page.substring(page.indexOf("#zer0-test"));
        c1 = c1.substring(0, c1.indexOf("</tr>"));
        assertThat(c1).contains("1 nudge, 1 roundup, 1 unasked reply")
                .contains("nudge</span> &lt;@USAI&gt; SMA-12 “Fix &lt;login&gt;” was due 8 Dec. Still on?")
                .contains("roundup (3)</span> Weekly roundup: 3 open items here may need a look.")
                .doesNotContain("An old nudge").doesNotContain("General nudge");
        assertThat(c1.indexOf("SMA-12")).isLessThan(c1.indexOf("Weekly roundup"));
        String c2 = page.substring(page.indexOf("#general"));
        assertThat(c2.substring(0, c2.indexOf("</tr>"))).contains("1 nudge, 0 roundups, 0 unasked replies")
                .contains("General nudge");
        jdbc.sql("TRUNCATE turn, conversation RESTART IDENTITY CASCADE").update();
    }
}
