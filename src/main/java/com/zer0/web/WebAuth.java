package com.zer0.web;

import com.zer0.config.Zer0Properties;
import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import com.zer0.identity.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Who may see which page: signed in, tenant owner/admin, or Zer0 operator (owner of the default tenant). */
@Component
public class WebAuth {

    private final WebSessions sessions;
    private final Directory directory;
    private final String defaultTenant;
    private final Zer0Properties.Identity settings;

    public WebAuth(WebSessions sessions, Directory directory, Zer0Properties props) {
        this.sessions = sessions;
        this.directory = directory;
        this.settings = props.identity();
        this.defaultTenant = settings.tenant();
    }

    public Optional<WebSessions.Session> session(HttpServletRequest request) {
        return sessions.current(request);
    }

    public String defaultTenant() {
        return defaultTenant;
    }

    public boolean managesTenant(WebSessions.Session session, String tenant) {
        return directory.tenantRole(tenant, session.user().id()).map(Roles::manages).orElse(false);
    }

    public boolean ownsTenant(WebSessions.Session session, String tenant) {
        return directory.tenantRole(tenant, session.user().id()).map("owner"::equals).orElse(false);
    }

    /**
     * Operators run Zer0 itself (auto-join domains, OIDC clients): a Google-signed-in email on ZER0_OPERATORS, or on
     * ZER0_BOOTSTRAP_OWNERS while it owns the default tenant.
     */
    public boolean operator(WebSessions.Session session) {
        if (!session.user().signedIn()) {
            return false;
        }
        String email = Roles.lower(session.user().email());
        return settings.operatorEmails().contains(email)
                || (settings.bootstrapOwnerEmails().contains(email) && ownsTenant(session, defaultTenant));
    }

    public boolean managesAny(WebSessions.Session session) {
        return directory.memberships(session.user().id()).stream().anyMatch(m -> Roles.manages(m.tenantRole()));
    }

    /** Where to send someone who must sign in to see this page. */
    public static String loginFor(HttpServletRequest request) {
        String here = request.getRequestURI() + (request.getQueryString() == null ? "" : "?" + request.getQueryString());
        return "/login?return_to=" + URLEncoder.encode(here, StandardCharsets.UTF_8);
    }
}
