package com.zer0.web;

import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import com.zer0.identity.WebSessions;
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
 * change is logged by {@link ChannelSettings} with {@code zer0:<user id>}.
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

    public ChannelsPageController(WebAuth auth, Directory directory, ChannelSettings settings) {
        this.auth = auth;
        this.directory = directory;
        this.settings = settings;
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

        List<ChannelSettings.Channel> channels = settings.tenantChannels(tenant);
        if (channels.isEmpty()) {
            b.append("<p>No channels yet: Zer0 lists a channel once it is added to it or hears from it.</p>");
        } else {
            b.append("<table><tr><th>Channel</th><th>Mode</th><th>Set by</th></tr>");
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
                        .append("</span></td></tr>");
            }
            b.append("</table>");
        }
        return Html.page(HttpStatus.OK, "Channels · " + t.name(), b.toString(), Html.nav(true));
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
