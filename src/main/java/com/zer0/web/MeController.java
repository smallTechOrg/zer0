package com.zer0.web;

import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** "My access": any signed-in person's tenants, roles and linked Slack accounts. */
@RestController
public class MeController {

    private final WebAuth auth;
    private final Directory directory;

    public MeController(WebAuth auth, Directory directory) {
        this.auth = auth;
        this.directory = directory;
    }

    @GetMapping("/me")
    public ResponseEntity<String> me(HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        Directory.AppUser user = session.get().user();
        StringBuilder body = new StringBuilder();
        body.append("<p>Signed in as <b>").append(Html.e(user.email())).append("</b>")
                .append(user.name() == null ? "" : " (" + Html.e(user.name()) + ")")
                .append(". Your Zer0 id is <code>").append(Html.e(user.id())).append("</code>.</p>");
        var memberships = directory.memberships(user.id());
        body.append("<h2>Organisations</h2>");
        if (memberships.isEmpty()) {
            body.append("<p>You are not a member of any organisation yet, so the agents will not let you in. "
                    + "Ask an admin to invite you.</p>");
        } else {
            body.append("<table><tr><th>Organisation</th><th>Your role</th><th>Agents</th></tr>");
            for (Directory.Membership m : memberships) {
                Map<String, String> roles = directory.agentRoles(m.tenant(), user.id());
                StringBuilder agents = new StringBuilder();
                roles.forEach((agent, role) -> agents.append(Html.e(agent)).append(": ").append(Html.e(role)).append("<br>"));
                body.append("<tr><td>").append(Html.e(m.tenantName())).append(" <span class=\"note\">(")
                        .append(Html.e(m.tenant())).append(")</span></td><td>").append(Html.e(m.tenantRole()))
                        .append("</td><td>").append(roles.isEmpty() ? "none" : agents).append("</td></tr>");
            }
            body.append("</table>");
        }
        var links = directory.links(user.id());
        body.append("<h2>Slack</h2>");
        if (links.isEmpty()) {
            body.append("<p>No Slack account is linked yet. It is linked automatically the next time you message "
                    + "Zer0 in Slack, when your Slack email is this one.</p>");
        } else {
            body.append("<table><tr><th>Workspace</th><th>Slack user</th><th>Organisation</th></tr>");
            for (Directory.SlackLink l : links) {
                body.append("<tr><td>").append(Html.e(l.teamId())).append("</td><td>").append(Html.e(l.slackUserId()))
                        .append("</td><td>").append(Html.e(l.tenant() == null ? "-" : l.tenant())).append("</td></tr>");
            }
            body.append("</table>");
        }
        boolean admin = memberships.stream().anyMatch(m -> Roles.manages(m.tenantRole()));
        return Html.page(HttpStatus.OK, "My access", body.toString(), Html.nav(admin));
    }
}
