package com.zer0.web;

import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import com.zer0.identity.WebSessions;
import com.zer0.slack.SlackApi;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Linking a Slack user to a Zer0 account: the person opens the one-time link Zer0 sent them in Slack, signs in with
 * Google, and confirms. The link works once, for an hour, and only for the Google account whose email equals the
 * Slack profile email it was issued for. The confirmation page shows whose Slack account it is (name, avatar,
 * workspace) with a warning, and the Slack profile is read again when the link is confirmed: same workspace, same
 * email, not a guest or Slack Connect user, otherwise nothing is linked.
 */
@RestController
public class SlackLinkController {

    private static final Logger log = LoggerFactory.getLogger(SlackLinkController.class);
    private static final String INVALID = "This link is not valid any more. Ask Zer0 something in Slack to get a new one.";

    private final WebAuth auth;
    private final Directory directory;
    private final SlackApi slack;

    public SlackLinkController(WebAuth auth, Directory directory, SlackApi slack) {
        this.auth = auth;
        this.directory = directory;
        this.slack = slack;
    }

    /** The Slack profile behind the code, read now, when it still matches it; else empty. */
    private Optional<SlackApi.User> currentProfile(Directory.SlackLinkCode link) {
        SlackApi.User p;
        try {
            p = slack.user(link.slackUserId());
        } catch (RuntimeException e) {
            log.info("Slack link: profile of {} not readable: {}", link.slackUserId(), e.getMessage());
            return Optional.empty();
        }
        boolean same = !p.bot() && !p.deleted() && !p.guest() && link.teamId().equals(p.teamId())
                && p.email() != null && Roles.lower(p.email()).equals(Roles.lower(link.slackEmail()));
        return same ? Optional.of(p) : Optional.empty();
    }

    private static ResponseEntity<String> changed() {
        return Html.page(HttpStatus.FORBIDDEN, "Link Slack", "<p class=\"err\">This Slack account changed since the "
                + "link was sent (workspace, email or account type), so it cannot be linked. Ask Zer0 in Slack again.</p>",
                Html.nav(false));
    }

    @GetMapping("/link/slack")
    public ResponseEntity<String> confirmPage(@RequestParam(name = "code", required = false) String code,
            HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        Directory.AppUser user = session.get().user();
        Optional<Directory.SlackLinkCode> link = directory.slackLinkCode(code);
        if (link.isEmpty()) {
            return Html.page(HttpStatus.BAD_REQUEST, "Link Slack", "<p class=\"err\">" + Html.e(INVALID) + "</p>",
                    Html.nav(false));
        }
        if (!sameEmail(user, link.get())) {
            return mismatch(user);
        }
        Optional<SlackApi.User> profile = currentProfile(link.get());
        if (profile.isEmpty()) {
            return changed();
        }
        String workspace = null;
        try {
            workspace = slack.workspaceName(link.get().teamId());
        } catch (RuntimeException e) {
            log.debug("Workspace name not available: {}", e.getMessage());
        }
        String avatar = profile.get().image() != null && profile.get().image().startsWith("https://")
                ? "<img src=\"" + Html.e(profile.get().image()) + "\" alt=\"\" width=\"48\" height=\"48\" "
                        + "style=\"vertical-align:middle;border-radius:6px\"> " : "";
        return Html.page(HttpStatus.OK, "Link Slack", "<p class=\"err\"><b>Only continue if you just asked Zer0 in Slack "
                + "and this is your Slack account.</b> If someone sent you this link, close this page.</p>"
                + "<p>" + avatar + "<b>" + Html.e(profile.get().name()) + "</b> (Slack user <code>"
                + Html.e(link.get().slackUserId()) + "</code>) in workspace <b>"
                + Html.e(workspace == null ? link.get().teamId() : workspace) + "</b> <span class=\"note\">("
                + Html.e(link.get().teamId()) + ")</span></p>"
                + "<p>Link it to your Zer0 account <b>" + Html.e(user.email()) + "</b>? Zer0 will then act for you in "
                + "Slack with your roles.</p>"
                + "<form method=\"post\" action=\"/link/slack\">" + Html.csrf(session.get())
                + "<input type=\"hidden\" name=\"code\" value=\"" + Html.e(code) + "\">"
                + "<button type=\"submit\">Link my Slack account</button></form>", Html.nav(false));
    }

    @PostMapping("/link/slack")
    public ResponseEntity<String> link(@RequestParam(name = "code", required = false) String code,
            @RequestParam(name = WebSessions.CSRF_FIELD, required = false) String csrf, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty() || !WebSessions.csrfValid(session.get(), csrf)) {
            return Html.page(HttpStatus.FORBIDDEN, "Link Slack",
                    "<p class=\"err\">Your session or this form has expired. Open the link from Slack again.</p>");
        }
        Directory.AppUser user = session.get().user();
        if (!user.signedIn()) {
            return mismatch(user);
        }
        Optional<Directory.SlackLinkCode> pending = directory.slackLinkCode(code);
        if (pending.isPresent() && sameEmail(user, pending.get()) && currentProfile(pending.get()).isEmpty()) {
            log.info("Slack link refused: the Slack profile of {} no longer matches the code", pending.get().slackUserId());
            return changed();
        }
        Optional<Directory.SlackLinkCode> linked = directory.redeemSlackLinkCode(code, user.id(), user.email());
        if (linked.isEmpty()) {
            // Either the code is not usable, or it was issued for another email (then it stays usable).
            return directory.slackLinkCode(code).isPresent() ? mismatch(user)
                    : Html.page(HttpStatus.BAD_REQUEST, "Link Slack", "<p class=\"err\">" + Html.e(INVALID) + "</p>",
                            Html.nav(false));
        }
        log.info("Slack user {} in {} linked to Zer0 user {}", linked.get().slackUserId(), linked.get().teamId(),
                user.id());
        return Html.page(HttpStatus.OK, "Slack linked", "<p>Your Slack account is linked. Ask Zer0 again in Slack.</p>"
                + "<p><a href=\"/me\">See your access</a></p>", Html.nav(false));
    }

    private static boolean sameEmail(Directory.AppUser user, Directory.SlackLinkCode link) {
        return user.signedIn() && Roles.lower(user.email()).equals(Roles.lower(link.slackEmail()));
    }

    private static ResponseEntity<String> mismatch(Directory.AppUser user) {
        return Html.page(HttpStatus.FORBIDDEN, "Link Slack", "<p class=\"err\">This link is for another email address "
                + "than " + Html.e(user.email()) + ". Sign in with the Google account that has your Slack email.</p>"
                + "<p><a href=\"/logout\">Use another account</a></p>", Html.nav(false));
    }
}
