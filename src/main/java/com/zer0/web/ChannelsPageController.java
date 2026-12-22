package com.zer0.web;

import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import com.zer0.identity.WebSessions;
import com.zer0.memory.BackgroundBudget;
import com.zer0.memory.ChannelBriefs;
import com.zer0.proactive.Nudges;
import com.zer0.slack.ChannelSettings;
import jakarta.servlet.http.HttpServletRequest;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The channels page (spec/slack-teammate.md › "Admin channel switch"): tenant owners and admins see every channel Zer0
 * is in or has heard from in the tenant's Slack workspaces and switch each On / Quiet / Off. CSRF on every POST; every
 * change is logged by {@link ChannelSettings} with {@code zer0:<user id>}. From Phase 8 each channel shows its brief
 * (purpose, people, topics, open asks, answer style; {@link ChannelBriefs}) and the page shows the background spend
 * this month against ZER0_BACKGROUND_BUDGET_USD ({@link BackgroundBudget}). From Phase 9 each channel shows what Zer0
 * posted unasked in the last 30 days: nudges and roundups ({@link Nudges#sentSince}) and the number of unasked replies
 * (PROACTIVE turns).
 */
@RestController
public class ChannelsPageController {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'");
    private static final List<String> MODES = List.of(ChannelSettings.ON, ChannelSettings.QUIET, ChannelSettings.OFF);
    private static final Map<String, String> LABELS = Map.of(ChannelSettings.ON, "On", ChannelSettings.QUIET, "Quiet",
            ChannelSettings.OFF, "Off");
    private static final Map<String, String> MESSAGES = Map.of(
            "saved", "Saved. It takes effect on the next message.",
            "not-found", "Zer0 does not know that channel in this workspace.",
            "bad-input", "Some values were not valid.");

    private final WebAuth auth;
    private final Directory directory;
    private final ChannelSettings settings;
    private final ChannelBriefs briefs;
    private final BackgroundBudget budget;
    private final Nudges nudges;

    /** Unasked posts shown per channel: the last 30 days, the newest few listed. */
    static final java.time.Duration UNASKED_WINDOW = java.time.Duration.ofDays(30);
    static final int UNASKED_LISTED = 5;

    public ChannelsPageController(WebAuth auth, Directory directory, ChannelSettings settings, ChannelBriefs briefs,
            BackgroundBudget budget, Nudges nudges) {
        this.auth = auth;
        this.directory = directory;
        this.settings = settings;
        this.briefs = briefs;
        this.budget = budget;
        this.nudges = nudges;
    }

    private Optional<ResponseEntity<String>> refuse(WebSessions.Session session, String tenant) {
        if (!Roles.validSlug(tenant) || !auth.managesTenant(session, tenant)) {
            return Optional.of(Html.page(HttpStatus.FORBIDDEN, "Not allowed", "<p>You are not an admin here.</p>",
                    Html.nav(auth.managesAny(session))));
        }
        return Optional.empty();
    }

    @GetMapping("/admin/t/{tenant}/channels")
    public ResponseEntity<String> page(@PathVariable String tenant,
            @RequestParam(name = "msg", required = false) String msg, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        var refused = refuse(session.get(), tenant);
        if (refused.isPresent()) {
            return refused.get();
        }
        WebSessions.Session s = session.get();
        Directory.Tenant t = directory.tenant(tenant).orElseThrow();
        String action = "/admin/t/" + Html.e(tenant) + "/channels";
        StringBuilder b = new StringBuilder();
        String text = msg == null ? null : MESSAGES.get(msg);
        if (text != null) {
            b.append("<p class=\"note\"><b>").append(Html.e(text)).append("</b></p>");
        }
        b.append("<p><a href=\"/admin/t/").append(Html.e(tenant)).append("\">← ").append(Html.e(t.name()))
                .append("</a></p>")
                .append("<p class=\"note\">On: Zer0 answers when asked and may chip in. Quiet: it answers only when "
                        + "asked directly. Off: it does not post in the channel at all, and Slack cannot switch it "
                        + "back on.</p>");
        b.append(spendLine());

        List<ChannelSettings.Channel> channels = settings.tenantChannels(tenant);
        if (channels.isEmpty()) {
            b.append("<p>No channels yet: Zer0 lists a channel once it is added to it or hears from it.</p>");
        } else {
            List<String> ids = channels.stream().map(ChannelSettings.Channel::id).toList();
            Map<String, ChannelBriefs.Brief> byChannel = briefs.briefs(ids);
            Map<String, List<Nudges.Sent>> sent;
            Map<String, Long> unasked;
            boolean unaskedKnown = true;
            try {
                sent = nudges.sentSince(ids, UNASKED_WINDOW);
                unasked = nudges.unaskedRepliesSince(ids, UNASKED_WINDOW);
            } catch (RuntimeException e) {
                sent = Map.of();
                unasked = Map.of();
                unaskedKnown = false;
            }
            b.append("<table><tr><th>Channel</th><th>Mode</th><th>Set by</th><th>Brief</th>"
                    + "<th>Unasked (30 days)</th></tr>");
            for (ChannelSettings.Channel c : channels) {
                b.append("<tr><td>").append(c.name() == null ? "" : "#" + Html.e(c.name()))
                        .append(" <span class=\"note\">").append(Html.e(c.id())).append("</span></td><td>")
                        .append("<form class=\"inline\" method=\"post\" action=\"").append(action).append("\">")
                        .append(Html.csrf(s))
                        .append("<input type=\"hidden\" name=\"channel\" value=\"").append(Html.e(c.id())).append("\">");
                for (String m : MODES) {
                    b.append("<label><input type=\"radio\" name=\"mode\" value=\"").append(m).append("\"")
                            .append(m.equals(c.mode()) ? " checked" : "").append("> ").append(LABELS.get(m))
                            .append("</label> ");
                }
                b.append("<button>Save</button></form></td><td>").append(Html.e(who(c.setBy())))
                        .append("<br><span class=\"note\">")
                        .append(c.setAt() == null ? "" : Html.e(WHEN.format(c.setAt().atZoneSameInstant(ZoneOffset.UTC))))
                        .append("</span></td><td>").append(brief(byChannel.get(c.id()))).append("</td><td>")
                        .append(unaskedKnown ? unasked(sent.getOrDefault(c.id(), List.of()),
                                unasked.getOrDefault(c.id(), 0L))
                                : "<span class=\"err\">Could not be read.</span>")
                        .append("</td></tr>");
            }
            b.append("</table>");
        }
        return Html.page(HttpStatus.OK, "Channels · " + t.name(), b.toString(), Html.nav(true));
    }

    /** Background spend this month against the cap; a note when the cap is reached. */
    private String spendLine() {
        try {
            java.math.BigDecimal spent = budget.spentThisMonth();
            java.math.BigDecimal cap = budget.cap();
            String line = "<p class=\"note\">Background spend this month (channel briefs): $"
                    + Html.e(spent.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()) + " of $"
                    + Html.e(cap.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()) + ".";
            if (cap.signum() <= 0) {
                line += " <b>Background work is off (ZER0_BACKGROUND_BUDGET_USD is 0).</b>";
            } else if (spent.compareTo(cap) >= 0) {
                line += " <b>The cap is reached: briefs are not refreshed until next month (UTC). Answers continue.</b>";
            }
            return line + "</p>";
        } catch (RuntimeException e) {
            return "<p class=\"err\">Background spend could not be read.</p>";
        }
    }

    /** A channel's brief as escaped text with line breaks, and when it was refreshed; a note when there is none. */
    private static String brief(ChannelBriefs.Brief brief) {
        if (brief == null || brief.text() == null || brief.text().isBlank()) {
            return "<span class=\"note\">No brief yet: written after 30 messages or a day with new messages.</span>";
        }
        return "<div class=\"brief\">" + Html.e(brief.text()).replace("\n", "<br>") + "</div><span class=\"note\">"
                + (brief.updatedAt() == null ? ""
                        : "Updated " + Html.e(WHEN.format(brief.updatedAt().atZoneSameInstant(ZoneOffset.UTC))))
                + "</span>";
    }

    /** Nudges, roundups and unasked replies of one channel in the last 30 days; the newest few nudges listed. */
    static String unasked(List<Nudges.Sent> sent, long replies) {
        long nudgeCount = sent.stream().filter(x -> "nudge".equals(x.kind())).count();
        long roundupCount = sent.size() - nudgeCount;
        StringBuilder b = new StringBuilder();
        b.append(nudgeCount).append(nudgeCount == 1 ? " nudge, " : " nudges, ").append(roundupCount)
                .append(roundupCount == 1 ? " roundup, " : " roundups, ").append(replies)
                .append(replies == 1 ? " unasked reply" : " unasked replies");
        if (!sent.isEmpty()) {
            b.append("<ul class=\"nudges\">");
            for (Nudges.Sent x : sent.subList(0, Math.min(UNASKED_LISTED, sent.size()))) {
                String text = x.text() == null ? "" : x.text();
                if (text.length() > 300) {
                    text = text.substring(0, 299) + "…";
                }
                b.append("<li><span class=\"note\">")
                        .append(Html.e(WHEN.format(x.at().atZoneSameInstant(ZoneOffset.UTC)))).append(" · ")
                        .append("nudge".equals(x.kind()) ? "nudge" : "roundup (" + x.items() + ")")
                        .append("</span> ").append(Html.e(text)).append("</li>");
            }
            b.append("</ul>");
        }
        return b.toString();
    }

    /** Who set a mode: a Zer0 user's email for {@code zer0:<id>}, "Slack <id>" for a Slack user, "-" when never set. */
    private String who(String setBy) {
        if (setBy == null || setBy.isBlank()) {
            return "-";
        }
        if (setBy.startsWith("zer0:")) {
            String id = setBy.substring("zer0:".length());
            return directory.user(id).map(Directory.AppUser::email).orElse(setBy);
        }
        return "Slack " + setBy;
    }

    @PostMapping("/admin/t/{tenant}/channels")
    public ResponseEntity<String> change(@PathVariable String tenant, @RequestParam MultiValueMap<String, String> form,
            HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty() || !WebSessions.csrfValid(session.get(), form.getFirst(WebSessions.CSRF_FIELD))) {
            return Html.page(HttpStatus.FORBIDDEN, "Not allowed",
                    "<p class=\"err\">Your session or this form has expired. Go back, reload and try again.</p>");
        }
        var refused = refuse(session.get(), tenant);
        if (refused.isPresent()) {
            return refused.get();
        }
        String channel = form.getFirst("channel");
        String mode = form.getFirst("mode");
        if (channel == null || channel.isBlank() || mode == null || !ChannelSettings.MODES.contains(mode)) {
            return back(tenant, "bad-input");
        }
        if (settings.tenantChannel(tenant, channel).isEmpty()) {
            return back(tenant, "not-found");
        }
        settings.setMode(channel, mode, "zer0:" + session.get().user().id());
        return back(tenant, "saved");
    }

    private static ResponseEntity<String> back(String tenant, String msg) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(java.net.URI.create("/admin/t/" + tenant + "/channels?msg=" + msg)).body("");
    }
}
