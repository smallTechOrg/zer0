package com.zer0.web;

import com.zer0.claude.ClaudeAccess;
import com.zer0.identity.AuthCodes;
import com.zer0.identity.Delegations;
import com.zer0.identity.Directory;
import com.zer0.identity.IdentityTokens;
import com.zer0.identity.OidcClients;
import com.zer0.identity.Roles;
import com.zer0.identity.Secrets;
import com.zer0.identity.SigningKeys;
import com.zer0.identity.TokenExchange;
import com.zer0.identity.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Zer0 as the OpenID Connect provider of the agents (identity contract, section B): discovery, JWKS, the
 * authorization endpoint (code flow, PKCE S256 required, exact redirect URI, tenant choice, no code without a
 * role for the client agent) and the token endpoint (client_secret_basic, one-time 60 s codes). Contract v1.1: the
 * token endpoint also runs the token-exchange grant ({@link TokenExchange}), and {@code /oauth2/revoke} revokes
 * delegations (RFC 7009).
 */
@RestController
public class OidcProviderController {

    private static final Logger log = LoggerFactory.getLogger(OidcProviderController.class);
    public static final String AUTHORIZE_PATH = "/oauth2/authorize";
    public static final String TOKEN_PATH = "/oauth2/token";
    public static final String REVOKE_PATH = "/oauth2/revoke";
    /** Parameters that count only in the POST body; any of them in the URL query is refused. */
    private static final List<String> BODY_ONLY = List.of("grant_type", "code", "code_verifier", "redirect_uri",
            "client_id", "client_secret", "subject_token", "subject_token_type", "requested_token_type", "audience",
            "scope", "resource", "actor_token", "actor_token_type", "token", "token_type_hint");
    private static final List<String> EXCHANGE_PARAMS = List.of("grant_type", "subject_token", "subject_token_type",
            "requested_token_type", "audience", "scope", "resource", "actor_token", "actor_token_type");
    /** RFC 7636: 43-128 characters of [A-Za-z0-9-._~]. A S256 challenge is exactly 43. */
    private static final Pattern PKCE = Pattern.compile("[A-Za-z0-9._~-]{43,128}");

    private final OidcClients clients;
    private final WebSessions sessions;
    private final Directory directory;
    private final AuthCodes codes;
    private final IdentityTokens tokens;
    private final SigningKeys keys;
    private final TokenExchange exchange;
    private final Delegations delegations;
    private final ClaudeAccess claude;

    public OidcProviderController(OidcClients clients, WebSessions sessions, Directory directory, AuthCodes codes,
            IdentityTokens tokens, SigningKeys keys, TokenExchange exchange, Delegations delegations,
            ClaudeAccess claude) {
        this.claude = claude;
        this.exchange = exchange;
        this.delegations = delegations;
        this.clients = clients;
        this.sessions = sessions;
        this.directory = directory;
        this.codes = codes;
        this.tokens = tokens;
        this.keys = keys;
    }

    @GetMapping("/.well-known/openid-configuration")
    public ResponseEntity<Map<String, Object>> discovery() {
        String iss = tokens.issuer();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("issuer", iss);
        d.put("authorization_endpoint", iss + AUTHORIZE_PATH);
        d.put("token_endpoint", iss + TOKEN_PATH);
        d.put("jwks_uri", iss + "/.well-known/jwks.json");
        d.put("revocation_endpoint", iss + REVOKE_PATH);
        d.put("registration_endpoint", iss + "/oauth2/register");
        d.put("response_types_supported", List.of("code"));
        d.put("grant_types_supported", List.of("authorization_code", "refresh_token", TokenExchange.GRANT_TYPE));
        d.put("subject_types_supported", List.of("public"));
        d.put("id_token_signing_alg_values_supported", List.of("RS256"));
        d.put("scopes_supported", List.of("openid", "email", "profile"));
        d.put("token_endpoint_auth_methods_supported", List.of("client_secret_basic", "none"));
        d.put("revocation_endpoint_auth_methods_supported", List.of("client_secret_basic"));
        d.put("code_challenge_methods_supported", List.of("S256"));
        d.put("prompt_values_supported", List.of("none", "login", "select_account"));
        d.put("claims_supported", List.of("iss", "aud", "sub", "email", "email_verified", "name", "picture", "nonce",
                "tenant", "roles", "typ", "iat", "exp", "jti", "act", "scope"));
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(java.time.Duration.ofMinutes(5))).body(d);
    }

    @GetMapping("/.well-known/jwks.json")
    public ResponseEntity<Map<String, Object>> jwks() {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(java.time.Duration.ofMinutes(5))).body(keys.jwks());
    }

    // ---- authorization endpoint ----

    @GetMapping(AUTHORIZE_PATH)
    public ResponseEntity<String> authorize(HttpServletRequest request) {
        Map<String, String[]> params = request.getParameterMap();
        String clientId = single(params, "client_id");
        String redirectUri = single(params, "redirect_uri");
        Optional<OidcClients.Client> client = clients.find(clientId);
        if (client.isEmpty()) {
            Optional<ClaudeAccess.Client> mcp = claude.client(clientId);
            if (mcp.isPresent()) {
                return authorizeMcp(request, params, mcp.get(), redirectUri);
            }
        }
        // Until client and redirect URI are known to be good, errors are shown here, never redirected.
        if (client.isEmpty()) {
            return Html.page(HttpStatus.BAD_REQUEST, "Sign-in request not valid",
                    "<p class=\"err\">Unknown client. The agent that sent you here is not registered with Zer0.</p>");
        }
        if (redirectUri == null || !client.get().redirectUris().contains(redirectUri)) {
            return Html.page(HttpStatus.BAD_REQUEST, "Sign-in request not valid",
                    "<p class=\"err\">The return address (redirect_uri) is not registered for "
                            + Html.e(client.get().clientId()) + ".</p>");
        }
        String state = single(params, "state");
        for (String name : List.of("response_type", "client_id", "redirect_uri", "scope", "state", "nonce",
                "code_challenge", "code_challenge_method", "tenant", "prompt")) {
            if (params.containsKey(name) && params.get(name).length > 1) {
                return errorRedirect(redirectUri, "invalid_request", name + " is repeated", state);
            }
        }
        if (!"code".equals(single(params, "response_type"))) {
            return errorRedirect(redirectUri, "unsupported_response_type", "only response_type=code is supported", state);
        }
        String scope = single(params, "scope");
        if (scope == null || !List.of(scope.split(" ")).contains("openid")) {
            return errorRedirect(redirectUri, "invalid_scope", "scope must include openid", state);
        }
        String challenge = single(params, "code_challenge");
        if (challenge == null || !PKCE.matcher(challenge).matches()) {
            return errorRedirect(redirectUri, "invalid_request", "PKCE code_challenge is required", state);
        }
        if (!"S256".equals(single(params, "code_challenge_method"))) {
            return errorRedirect(redirectUri, "invalid_request", "code_challenge_method must be S256", state);
        }
        String nonce = single(params, "nonce");
        if ((nonce != null && nonce.length() > 512) || (state != null && state.length() > 2048)) {
            return errorRedirect(redirectUri, "invalid_request", "state or nonce too long", state);
        }
        String tenantParam = single(params, "tenant");
        if (tenantParam != null && !Roles.validSlug(tenantParam)) {
            return errorRedirect(redirectUri, "invalid_request", "tenant is not a valid tenant id", state);
        }
        // OIDC prompt: none (never show a page), login / select_account (ask Google which account, even with a
        // Zer0 session). Other values are ignored.
        String promptParam = single(params, "prompt");
        List<String> prompt = promptParam == null ? List.of()
                : List.of(promptParam.trim().split(" +")).stream().filter(v -> !v.isEmpty()).toList();
        boolean promptNone = prompt.contains("none");
        if (promptNone && prompt.size() > 1) {
            return errorRedirect(redirectUri, "invalid_request", "prompt=none cannot be combined with other values",
                    state);
        }
        if (prompt.contains("login") || prompt.contains("select_account")) {
            // Resume with the same request minus prompt: after Google, it uses the new session and cannot loop.
            String resume = AUTHORIZE_PATH + "?" + query(params, "prompt");
            return Html.redirect("/login?prompt=select_account&return_to="
                    + URLEncoder.encode(resume, StandardCharsets.UTF_8));
        }

        var session = sessions.current(request);
        if (session.isEmpty()) {
            if (promptNone) {
                return errorRedirect(redirectUri, "login_required", "no Zer0 session", state);
            }
            String here = AUTHORIZE_PATH + "?" + query(params, null);
            return Html.redirect("/login?return_to=" + URLEncoder.encode(here, StandardCharsets.UTF_8));
        }
        Directory.AppUser user = session.get().user();
        String agent = client.get().clientId();
        List<Directory.Membership> memberships = directory.memberships(user.id()).stream()
                .filter(m -> client.get().tenant() == null || client.get().tenant().equals(m.tenant())).toList();
        String tenant;
        if (tenantParam != null) {
            tenant = tenantParam;
            if (memberships.stream().noneMatch(m -> m.tenant().equals(tenant))) {
                return noAccess(agent, tenant, user, promptNone, redirectUri, state);
            }
        } else if (memberships.size() == 1) {
            tenant = memberships.get(0).tenant();
        } else if (memberships.isEmpty()) {
            return noAccess(agent, null, user, promptNone, redirectUri, state);
        } else if (promptNone) {
            return errorRedirect(redirectUri, "interaction_required", "choose an organisation (tenant)", state);
        } else {
            return chooser(agent, memberships, params);
        }
        String role = directory.agentRoles(tenant, user.id()).get(agent);
        if (role == null) {
            return noAccess(agent, tenant, user, promptNone, redirectUri, state);
        }
        String code = codes.issue(agent, user.id(), tenant, redirectUri, challenge, nonce);
        log.info("Authorize: code for client={} sub={} tenant={}", agent, user.id(), tenant);
        StringBuilder location = new StringBuilder(redirectUri).append(redirectUri.contains("?") ? '&' : '?')
                .append("code=").append(enc(code));
        if (state != null) {
            location.append("&state=").append(enc(state));
        }
        return Html.redirect(location.toString());
    }

    /** No access: with prompt=none, access_denied back at the client (never a page); else the 403 page. */
    private ResponseEntity<String> noAccess(String agent, String tenant, Directory.AppUser user, boolean promptNone,
            String redirectUri, String state) {
        if (promptNone) {
            log.info("Authorize: no access client={} sub={} tenant={}", agent, user.id(), tenant);
            return errorRedirect(redirectUri, "access_denied", "no access to " + agent, state);
        }
        return noAccess(agent, tenant, user);
    }

    private ResponseEntity<String> noAccess(String agent, String tenant, Directory.AppUser user) {
        log.info("Authorize: no access client={} sub={} tenant={}", agent, user.id(), tenant);
        String where = tenant == null ? "" : " in " + Html.e(tenant);
        return Html.page(HttpStatus.FORBIDDEN, "No access",
                "<p>You don't have access to " + Html.e(agent) + where + ". Ask an admin.</p>"
                        + "<p class=\"note\">Signed in as " + Html.e(user.email())
                        + ". <a href=\"/me\">See your access</a> · <a href=\"/logout\">Use another account</a></p>",
                Html.nav(false));
    }

    private ResponseEntity<String> chooser(String agent, List<Directory.Membership> memberships,
            Map<String, String[]> params) {
        StringBuilder body = new StringBuilder("<p>Which organisation do you want to use " + Html.e(agent)
                + " for?</p><ul>");
        for (Directory.Membership m : memberships) {
            String href = AUTHORIZE_PATH + "?" + query(params, "tenant") + "&tenant=" + enc(m.tenant());
            body.append("<li><a href=\"").append(Html.e(href)).append("\">").append(Html.e(m.tenantName()))
                    .append("</a> <span class=\"note\">(").append(Html.e(m.tenant())).append(")</span></li>");
        }
        return Html.page(HttpStatus.OK, "Choose an organisation", body.append("</ul>").toString());
    }

    private static ResponseEntity<String> errorRedirect(String redirectUri, String error, String description,
            String state) {
        StringBuilder location = new StringBuilder(redirectUri).append(redirectUri.contains("?") ? '&' : '?')
                .append("error=").append(enc(error)).append("&error_description=").append(enc(description));
        if (state != null) {
            location.append("&state=").append(enc(state));
        }
        return Html.redirect(location.toString());
    }

    // ---- token endpoint ----

    /** The authenticated client, or the 401/400 answer. */
    private record ClientAuth(OidcClients.Client client, ResponseEntity<Map<String, Object>> refused) {}

    /**
     * client_secret_basic only (client_secret_post is refused), and the grant's parameters only in the POST body
     * (the URL ends up in logs).
     */
    private ClientAuth authenticateClient(HttpServletRequest request, String what) {
        if (request.getParameter("client_secret") != null) {
            return new ClientAuth(null, tokenError(HttpStatus.UNAUTHORIZED, "invalid_client",
                    "client_secret_post is not supported; use client_secret_basic"));
        }
        String[] basic = basic(request.getHeader(HttpHeaders.AUTHORIZATION));
        if (basic == null) {
            return new ClientAuth(null, tokenError(HttpStatus.UNAUTHORIZED, "invalid_client",
                    "client_secret_basic authentication is required"));
        }
        String clientIdParam = request.getParameter("client_id");
        if (clientIdParam != null && !clientIdParam.equals(basic[0])) {
            return new ClientAuth(null, tokenError(HttpStatus.BAD_REQUEST, "invalid_request",
                    "client_id does not match the credentials"));
        }
        Optional<OidcClients.Client> client = clients.authenticate(basic[0], basic[1]);
        if (client.isEmpty()) {
            log.info("{}: client authentication failed", what);
            return new ClientAuth(null, tokenError(HttpStatus.UNAUTHORIZED, "invalid_client",
                    "client authentication failed"));
        }
        if (queryNames(request.getQueryString()).stream().anyMatch(BODY_ONLY::contains)) {
            return new ClientAuth(null, tokenError(HttpStatus.BAD_REQUEST, "invalid_request",
                    "parameters must be sent in the request body"));
        }
        return new ClientAuth(client.get(), null);
    }

    @PostMapping(TOKEN_PATH)
    public ResponseEntity<Map<String, Object>> token(HttpServletRequest request) {
        Optional<ClaudeAccess.Client> mcp = publicClient(request);
        if (mcp.isPresent()) {
            return mcpToken(mcp.get(), request);
        }
        ClientAuth auth = authenticateClient(request, "Token");
        if (auth.refused() != null) {
            return auth.refused();
        }
        Optional<OidcClients.Client> client = Optional.of(auth.client());
        String grantType = request.getParameter("grant_type");
        if (TokenExchange.GRANT_TYPE.equals(grantType)) {
            return tokenExchange(client.get(), request);
        }
        if (!"authorization_code".equals(grantType)) {
            return tokenError(HttpStatus.BAD_REQUEST, "unsupported_grant_type",
                    "only authorization_code and " + TokenExchange.GRANT_TYPE + " are supported");
        }
        String code = request.getParameter("code");
        if (code == null || code.isBlank()) {
            return tokenError(HttpStatus.BAD_REQUEST, "invalid_request", "code is required");
        }
        String verifier = request.getParameter("code_verifier");
        if (verifier == null || !PKCE.matcher(verifier).matches()) {
            return tokenError(HttpStatus.BAD_REQUEST, "invalid_grant", "PKCE verification failed");
        }
        // One statement checks client, redirect URI, PKCE, expiry and single use, and only then uses the code up:
        // a wrong client or verifier cannot burn someone else's code.
        Optional<AuthCodes.Code> redeemed = codes.redeem(code, client.get().clientId(),
                request.getParameter("redirect_uri"), Secrets.s256(verifier));
        if (redeemed.isEmpty()) {
            log.info("Token: code refused for client={} (unknown, used, expired, or client/redirect/PKCE mismatch)",
                    client.get().clientId());
            return tokenError(HttpStatus.BAD_REQUEST, "invalid_grant",
                    "the code is not valid, expired, already used, or does not match this client, redirect_uri or "
                            + "code_verifier");
        }
        AuthCodes.Code c = redeemed.get();
        Optional<Directory.AppUser> user = directory.user(c.userId());
        // Roles are read again now, so access removed since the code was issued is respected.
        String role = user.map(u -> directory.agentRoles(c.tenant(), u.id()).get(c.clientId())).orElse(null);
        if (role == null) {
            return tokenError(HttpStatus.BAD_REQUEST, "invalid_grant", "the person has no access to this agent");
        }
        String idToken = tokens.idToken(c.clientId(), user.get(), c.tenant(), role, c.nonce());
        log.info("Token: id_token for client={} sub={} tenant={}", c.clientId(), c.userId(), c.tenant());
        Map<String, Object> body = new LinkedHashMap<>();
        // The access token is opaque and not accepted anywhere: agents use the ID token only.
        body.put("access_token", Secrets.token(32));
        body.put("token_type", "Bearer");
        body.put("expires_in", IdentityTokens.LIFETIME.toSeconds());
        body.put("scope", "openid email profile");
        body.put("id_token", idToken);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(body);
    }

    /** Contract v1.1 C.1: the token-exchange grant. Each parameter at most once. */
    private ResponseEntity<Map<String, Object>> tokenExchange(OidcClients.Client client, HttpServletRequest request) {
        for (String name : EXCHANGE_PARAMS) {
            String[] values = request.getParameterValues(name);
            if (values != null && values.length > 1) {
                return tokenError(HttpStatus.BAD_REQUEST, "invalid_request", name + " is repeated.");
            }
        }
        if (request.getParameter("actor_token") != null || request.getParameter("resource") != null) {
            return tokenError(HttpStatus.BAD_REQUEST, "invalid_request",
                    "actor_token and resource are not supported; use audience.");
        }
        TokenExchange.Outcome outcome = exchange.exchange(client.clientId(), new TokenExchange.Request(
                blankToNull(request.getParameter("subject_token")),
                blankToNull(request.getParameter("subject_token_type")),
                blankToNull(request.getParameter("requested_token_type")), blankToNull(request.getParameter("audience")),
                blankToNull(request.getParameter("scope"))));
        return ResponseEntity.status(outcome.status()).cacheControl(CacheControl.noStore()).header("Pragma", "no-cache")
                .body(outcome.body());
    }

    /**
     * Contract v1.1 C.2 / RFC 7009: revokes a delegation the authenticated client holds. 200 whether or not the token
     * was known, valid, or someone else's (then nothing happens).
     */
    @PostMapping(REVOKE_PATH)
    public ResponseEntity<Map<String, Object>> revoke(HttpServletRequest request) {
        Optional<ClaudeAccess.Client> mcp = publicClient(request);
        if (mcp.isPresent()) {
            String token = request.getParameter("token");
            boolean revoked = token != null && (claude.revokeByRefresh(token, mcp.get().clientId())
                    || claude.verify(token).filter(g -> g.clientId().equals(mcp.get().clientId()))
                            .map(g -> claude.revoke(g.id(), g.userId())).orElse(false));
            log.info("Revoke: mcp client={} revoked={}", mcp.get().clientId(), revoked);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(Map.of());
        }
        ClientAuth auth = authenticateClient(request, "Revoke");
        if (auth.refused() != null) {
            return auth.refused();
        }
        String[] values = request.getParameterValues("token");
        if (values == null || values.length != 1 || values[0].isBlank()) {
            return tokenError(HttpStatus.BAD_REQUEST, "invalid_request", "token is required once.");
        }
        boolean revoked = delegations.revoke(values[0], auth.client().clientId());
        log.info("Revoke: client={} revoked={}", auth.client().clientId(), revoked);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(Map.of());
    }

    // ---- SMA-225: Claude and other MCP clients (public clients, PKCE, consent, refresh tokens) ----

    /** A registered MCP client calling without client authentication (RFC 6749 public client), or empty. */
    private Optional<ClaudeAccess.Client> publicClient(HttpServletRequest request) {
        if (request.getHeader(HttpHeaders.AUTHORIZATION) != null) {
            return Optional.empty();
        }
        return claude.client(request.getParameter("client_id"));
    }

    private boolean resourceOk(String resource) {
        if (resource == null) {
            return true;
        }
        String r = resource.endsWith("/") ? resource.substring(0, resource.length() - 1) : resource;
        return r.equals(claude.resource()) || r.equals(tokens.issuer());
    }

    /**
     * The authorization endpoint for an MCP client: PKCE S256, exact redirect URI, the tenant chosen as for agents,
     * the tenant must allow Claude, and the person approves on a consent page first. "Allow" is a link carrying a MAC
     * of this request keyed by the session's CSRF secret, so another site cannot approve for them.
     */
    private ResponseEntity<String> authorizeMcp(HttpServletRequest request, Map<String, String[]> params,
            ClaudeAccess.Client client, String redirectUri) {
        if (redirectUri == null || !client.redirectUris().contains(redirectUri)) {
            return Html.page(HttpStatus.BAD_REQUEST, "Sign-in request not valid",
                    "<p class=\"err\">The return address (redirect_uri) is not registered for this app.</p>");
        }
        String state = single(params, "state");
        for (String name : List.of("response_type", "client_id", "redirect_uri", "scope", "state", "code_challenge",
                "code_challenge_method", "tenant", "resource", "consent")) {
            if (params.containsKey(name) && params.get(name).length > 1) {
                return errorRedirect(redirectUri, "invalid_request", name + " is repeated", state);
            }
        }
        if (!"code".equals(single(params, "response_type"))) {
            return errorRedirect(redirectUri, "unsupported_response_type", "only response_type=code is supported", state);
        }
        String challenge = single(params, "code_challenge");
        if (challenge == null || !PKCE.matcher(challenge).matches()
                || !"S256".equals(single(params, "code_challenge_method"))) {
            return errorRedirect(redirectUri, "invalid_request", "PKCE with S256 is required", state);
        }
        if (state != null && state.length() > 2048) {
            return errorRedirect(redirectUri, "invalid_request", "state too long", state);
        }
        if (!resourceOk(single(params, "resource"))) {
            return errorRedirect(redirectUri, "invalid_target", "resource must be " + claude.resource(), state);
        }
        String tenantParam = single(params, "tenant");
        if (tenantParam != null && !Roles.validSlug(tenantParam)) {
            return errorRedirect(redirectUri, "invalid_request", "tenant is not a valid tenant id", state);
        }
        var session = sessions.current(request);
        if (session.isEmpty()) {
            String here = AUTHORIZE_PATH + "?" + query(params, null);
            return Html.redirect("/login?return_to=" + URLEncoder.encode(here, StandardCharsets.UTF_8));
        }
        Directory.AppUser user = session.get().user();
        List<Directory.Membership> memberships = directory.memberships(user.id());
        String tenant;
        if (tenantParam != null) {
            tenant = tenantParam;
            if (memberships.stream().noneMatch(m -> m.tenant().equals(tenant))) {
                return noAccess(client.name(), tenant, user);
            }
        } else if (memberships.size() == 1) {
            tenant = memberships.get(0).tenant();
        } else if (memberships.isEmpty()) {
            return noAccess(client.name(), null, user);
        } else {
            return chooser(client.name(), memberships, params);
        }
        if (!claude.enabled(tenant)) {
            log.info("Authorize: mcp client={} refused, Claude is off for tenant={}", client.clientId(), tenant);
            return Html.page(HttpStatus.FORBIDDEN, "Not turned on",
                    "<p>Using Zer0 from Claude is turned off for " + Html.e(tenant) + ". An admin of " + Html.e(tenant)
                            + " can turn it on on the organisation's admin page.</p>", Html.nav(false));
        }
        String expected = consentMac(session.get().csrf(), client.clientId(), redirectUri, tenant, challenge);
        String consent = single(params, "consent");
        if (consent == null || !Secrets.equal(consent, expected)) {
            String allow = AUTHORIZE_PATH + "?" + query(params, "consent")
                    + (tenantParam == null ? "&tenant=" + enc(tenant) : "") + "&consent=" + enc(expected);
            StringBuilder deny = new StringBuilder(redirectUri).append(redirectUri.contains("?") ? '&' : '?')
                    .append("error=access_denied");
            if (state != null) {
                deny.append("&state=").append(enc(state));
            }
            String host = java.net.URI.create(redirectUri).getHost();
            return Html.page(HttpStatus.OK, "Allow " + client.name() + "?",
                    "<p><b>" + Html.e(client.name()) + "</b> wants to use Zer0 as you (" + Html.e(user.email())
                            + ") in <b>" + Html.e(tenant) + "</b>: it can call the agents' tools you have access to, "
                            + "with your roles. It returns to <code>" + Html.e(host) + "</code>.</p>"
                            + "<p><a href=\"" + Html.e(allow) + "\"><b>Allow</b></a> &nbsp; <a href=\""
                            + Html.e(deny.toString()) + "\">Cancel</a></p>"
                            + "<p class=\"note\">You can disconnect it any time on <a href=\"/me\">My access</a>.</p>",
                    Html.nav(false));
        }
        String code = codes.issue(client.clientId(), user.id(), tenant, redirectUri, challenge, null);
        log.info("Authorize: code for mcp client={} sub={} tenant={}", client.clientId(), user.id(), tenant);
        StringBuilder location = new StringBuilder(redirectUri).append(redirectUri.contains("?") ? '&' : '?')
                .append("code=").append(enc(code));
        if (state != null) {
            location.append("&state=").append(enc(state));
        }
        return Html.redirect(location.toString());
    }

    static String consentMac(String key, String clientId, String redirectUri, String tenant, String challenge) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal(String.join("\n", "mcp-consent", clientId, redirectUri, tenant, challenge)
                    .getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private ResponseEntity<Map<String, Object>> mcpToken(ClaudeAccess.Client client, HttpServletRequest request) {
        if (queryNames(request.getQueryString()).stream().anyMatch(BODY_ONLY::contains)) {
            return tokenError(HttpStatus.BAD_REQUEST, "invalid_request", "parameters must be sent in the request body");
        }
        if (!resourceOk(blankToNull(request.getParameter("resource")))) {
            return tokenError(HttpStatus.BAD_REQUEST, "invalid_target", "resource must be " + claude.resource());
        }
        String grantType = request.getParameter("grant_type");
        ClaudeAccess.Tokens issued;
        if ("authorization_code".equals(grantType)) {
            String verifier = request.getParameter("code_verifier");
            if (verifier == null || !PKCE.matcher(verifier).matches()) {
                return tokenError(HttpStatus.BAD_REQUEST, "invalid_grant", "PKCE verification failed");
            }
            Optional<AuthCodes.Code> redeemed = codes.redeem(request.getParameter("code"), client.clientId(),
                    request.getParameter("redirect_uri"), Secrets.s256(verifier));
            if (redeemed.isEmpty()) {
                log.info("Token: code refused for mcp client={}", client.clientId());
                return tokenError(HttpStatus.BAD_REQUEST, "invalid_grant",
                        "the code is not valid, expired, already used, or does not match this client, redirect_uri or "
                                + "code_verifier");
            }
            AuthCodes.Code c = redeemed.get();
            if (!stillAllowed(c.userId(), c.tenant())) {
                return tokenError(HttpStatus.BAD_REQUEST, "invalid_grant",
                        "the person is no longer a member, or Claude is turned off for " + c.tenant());
            }
            issued = claude.grant(client.clientId(), c.userId(), c.tenant());
            log.info("Token: mcp grant for client={} sub={} tenant={}", client.clientId(), c.userId(), c.tenant());
        } else if ("refresh_token".equals(grantType)) {
            String[] next = new String[1];
            Optional<ClaudeAccess.Grant> g = claude.rotate(request.getParameter("refresh_token"), client.clientId(), next);
            if (g.isEmpty()) {
                return tokenError(HttpStatus.BAD_REQUEST, "invalid_grant", "the refresh token is not valid");
            }
            if (!stillAllowed(g.get().userId(), g.get().tenant())) {
                claude.revoke(g.get().id(), g.get().userId());
                return tokenError(HttpStatus.BAD_REQUEST, "invalid_grant",
                        "the person is no longer a member, or Claude is turned off for " + g.get().tenant());
            }
            issued = new ClaudeAccess.Tokens(claude.access(g.get().id(), client.clientId(), g.get().userId(),
                    g.get().tenant()), next[0], ClaudeAccess.ACCESS_LIFETIME.toSeconds());
        } else {
            return tokenError(HttpStatus.BAD_REQUEST, "unsupported_grant_type",
                    "only authorization_code and refresh_token are supported");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", issued.accessToken());
        body.put("token_type", "Bearer");
        body.put("expires_in", issued.expiresIn());
        body.put("refresh_token", issued.refreshToken());
        body.put("scope", "zer0");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(body);
    }

    private boolean stillAllowed(String userId, String tenant) {
        return directory.user(userId).isPresent() && directory.tenantRole(tenant, userId).isPresent()
                && claude.enabled(tenant);
    }

    private static String blankToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    static java.util.Set<String> queryNames(String query) {
        java.util.Set<String> names = new java.util.HashSet<>();
        if (query != null) {
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                names.add(URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8));
            }
        }
        return names;
    }

    /** client_id and client_secret from a Basic header (each form-url-encoded, RFC 6749 2.3.1), or null. */
    static String[] basic(String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(header.substring(6).strip()), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon <= 0) {
                return null;
            }
            return new String[] {URLDecoder.decode(decoded.substring(0, colon), StandardCharsets.UTF_8),
                    URLDecoder.decode(decoded.substring(colon + 1), StandardCharsets.UTF_8)};
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ResponseEntity<Map<String, Object>> tokenError(HttpStatus status, String error, String description) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache");
        if (status == HttpStatus.UNAUTHORIZED) {
            b.header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"zer0\"");
        }
        return b.body(Map.of("error", error, "error_description", description));
    }

    private static String single(Map<String, String[]> params, String name) {
        String[] values = params.get(name);
        return values == null || values.length == 0 || values[0].isEmpty() ? null : values[0];
    }

    /** The request's parameters as a query string again, without {@code skip}. */
    private static String query(Map<String, String[]> params, String skip) {
        StringBuilder q = new StringBuilder();
        params.forEach((name, values) -> {
            if (!name.equals(skip)) {
                for (String v : values) {
                    q.append(q.isEmpty() ? "" : "&").append(enc(name)).append('=').append(enc(v));
                }
            }
        });
        return q.toString();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
