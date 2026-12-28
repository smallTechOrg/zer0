package com.zer0.web;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.identity.Directory;
import com.zer0.identity.OidcClients;
import com.zer0.identity.Roles;
import com.zer0.mcp.AgentRegistry;
import com.zer0.slack.AgentNotifier;
import com.zer0.slack.AgentOrigins;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/agents/notify}: an agent asks Zer0 to tell one person something in Slack (spec/identity.md,
 * "Agent notifications"). The agent authenticates with its OIDC client credentials exactly as at the token endpoint
 * (client_secret_basic, compared in constant time); it may notify only as itself and only in its tenant scope.
 */
@RestController
public class AgentNotifyController {

    private static final Logger log = LoggerFactory.getLogger(AgentNotifyController.class);
    public static final String PATH = "/api/agents/notify";
    static final int MAX_BODY = 16 * 1024;
    static final int MAX_TITLE = 150;
    static final int MAX_TEXT = 1000;
    static final int MAX_URL = 2000;
    static final int MAX_DEDUPE_KEY = 200;
    static final int MAX_LABEL = 30;
    static final List<String> KINDS = List.of("needs_you", "succeeded", "failed");
    private static final Pattern USER_SUB = Pattern.compile("u_[a-z0-9]{1,64}");
    private static final Pattern DEDUPE_KEY = Pattern.compile("[\\x21-\\x7e]{1," + MAX_DEDUPE_KEY + "}");

    private final OidcClients clients;
    private final Directory directory;
    private final AgentNotifier notifier;
    private final AgentRegistry registry;

    public AgentNotifyController(OidcClients clients, Directory directory, AgentNotifier notifier,
            AgentRegistry registry) {
        this.registry = registry;
        this.clients = clients;
        this.directory = directory;
        this.notifier = notifier;
    }

    @PostMapping(PATH)
    public ResponseEntity<Map<String, Object>> notify(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) byte[] raw) {
        String[] basic = OidcProviderController.basic(authorization);
        // Always authenticate (an unknown client costs the same time as a wrong secret), before reading the body.
        Optional<OidcClients.Client> client = basic == null ? clients.authenticate(null, null)
                : clients.authenticate(basic[0], basic[1]);
        if (client.isEmpty()) {
            log.info("Notify: client authentication failed");
            return answer(HttpStatus.UNAUTHORIZED, Map.of("error", "invalid_client",
                    "error_description", "client authentication failed"));
        }
        String clientId = client.get().clientId();
        if (raw == null || raw.length == 0 || raw.length > MAX_BODY) {
            return bad(clientId, "the body must be a JSON object of at most " + MAX_BODY + " bytes");
        }
        JsonObject body;
        try {
            JsonElement parsed = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                return bad(clientId, "the body must be a JSON object");
            }
            body = parsed.getAsJsonObject();
        } catch (RuntimeException e) {
            return bad(clientId, "the body is not valid JSON");
        }
        String agent = string(body, "agent");
        String tenant = string(body, "tenant");
        if (agent == null || tenant == null) {
            return bad(clientId, "agent and tenant are required strings");
        }
        if (!agent.equals(clientId)) {
            log.info("Notify: client={} refused: agent {} is not the authenticated client", clientId,
                    Roles.validAgentName(agent) ? agent : "(invalid)");
            return answer(HttpStatus.FORBIDDEN, Map.of("error", "forbidden",
                    "error_description", "agent must be the authenticated client_id"));
        }
        boolean inScope = Roles.validSlug(tenant) && directory.tenant(tenant).isPresent()
                && (client.get().tenant() == null || client.get().tenant().equals(tenant));
        if (!inScope) {
            log.info("Notify: client={} refused: tenant out of scope", clientId);
            return answer(HttpStatus.FORBIDDEN, Map.of("error", "forbidden",
                    "error_description", "the tenant is not in this client's scope"));
        }
        String problem = problem(body);
        if (problem != null) {
            return bad(clientId, problem);
        }
        String actionProblem = registryProblem(agent, body);
        if (actionProblem != null) {
            return bad(clientId, actionProblem);
        }
        String deadline = string(body, "deadline_at");
        AgentNotifier.Notification n = new AgentNotifier.Notification(agent, tenant, string(body, "recipient_sub"),
                string(body, "kind"), string(body, "title"), string(body, "text"), string(body, "url"),
                string(body, "demo_url"), deadline == null ? null : OffsetDateTime.parse(deadline).toInstant(),
                string(body, "dedupe_key"), string(body, "ref"), action(body));
        AgentNotifier.Outcome outcome = notifier.notify(n);
        return switch (outcome) {
            case DELIVERED -> answer(HttpStatus.ACCEPTED, Map.of("delivered", true));
            case SLACK_FAILED -> answer(HttpStatus.SERVICE_UNAVAILABLE, Map.of("delivered", false,
                    "reason", "slack_unavailable"));
            default -> answer(HttpStatus.OK, Map.of("delivered", false, "reason", outcome.code()));
        };
    }

    /** What is wrong with the body, or null. {@code agent} and {@code tenant} are checked before. */
    static String problem(JsonObject body) {
        if (!(body.get("v") instanceof JsonElement v) || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()
                || v.getAsDouble() != 1) {
            return "v must be 1";
        }
        String sub = string(body, "recipient_sub");
        if (sub == null || !(USER_SUB.matcher(sub).matches() || AgentNotifier.isSlackSub(sub))) {
            return "recipient_sub must be a Zer0 user id (u_...) or slack:<team>:<user>";
        }
        String kind = string(body, "kind");
        if (kind == null || !KINDS.contains(kind)) {
            return "kind must be one of " + String.join(", ", KINDS);
        }
        String title = string(body, "title");
        if (title == null || title.isBlank() || title.codePointCount(0, title.length()) > MAX_TITLE) {
            return "title must be 1-" + MAX_TITLE + " characters";
        }
        String text = string(body, "text");
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > MAX_TEXT) {
            return "text must be 1-" + MAX_TEXT + " characters";
        }
        if (!link(string(body, "url"))) {
            return "url must be an absolute https URL";
        }
        if (!nullOr(body, "demo_url") || (string(body, "demo_url") != null && !link(string(body, "demo_url")))) {
            return "demo_url must be an absolute https URL or null";
        }
        if (!nullOr(body, "deadline_at")) {
            return "deadline_at must be an ISO-8601 date-time or null";
        }
        String deadline = string(body, "deadline_at");
        if (deadline != null) {
            if (!"needs_you".equals(kind)) {
                return "deadline_at is only for kind needs_you";
            }
            try {
                OffsetDateTime.parse(deadline);
            } catch (DateTimeParseException e) {
                return "deadline_at must be an ISO-8601 date-time with offset, e.g. 2026-12-04T15:10:00Z";
            }
        }
        String key = string(body, "dedupe_key");
        if (key == null || !DEDUPE_KEY.matcher(key).matches()) {
            return "dedupe_key must be 1-" + MAX_DEDUPE_KEY + " printable ASCII characters without spaces";
        }
        String actionProblem = actionProblem(body, kind);
        if (actionProblem != null) {
            return actionProblem;
        }
        if (!nullOr(body, "ref") || (string(body, "ref") != null && !AgentOrigins.validRef(string(body, "ref")))) {
            return "ref must be 1-100 printable ASCII characters without spaces, or null";
        }
        return null;
    }

    private static final Pattern ARG_KEY = Pattern.compile("[a-z][a-z0-9_]{0,39}");

    /** The shape of {@code action} (null when absent): only for needs_you, a tool on Zer0's allowlist, small args. */
    static String actionProblem(JsonObject body, String kind) {
        JsonElement a = body.get("action");
        if (a == null || a.isJsonNull()) {
            return null;
        }
        String shape = "action must be {\"tool\": ..., \"label\": ..., \"args\": {...}}";
        if (!a.isJsonObject() || !"needs_you".equals(kind)) {
            return a.isJsonObject() ? "action is only for kind needs_you" : shape;
        }
        JsonObject o = a.getAsJsonObject();
        if (!o.keySet().stream().allMatch(k -> k.equals("tool") || k.equals("label") || k.equals("args"))) {
            return shape;
        }
        String tool = string(o, "tool");
        String label = string(o, "label");
        if (tool == null || label == null || !AgentNotifier.actionable(string(body, "agent"), tool)) {
            return "action.tool is not a tool a notification may offer";
        }
        if (label.isBlank() || label.codePointCount(0, label.length()) > MAX_LABEL
                || label.codePoints().anyMatch(Character::isISOControl)) {
            return "action.label must be 1-" + MAX_LABEL + " characters of plain text";
        }
        if (!(o.get("args") instanceof JsonObject args) || args.size() > 5) {
            return "action.args must be an object of at most 5 entries";
        }
        for (var e : args.entrySet()) {
            JsonElement v = e.getValue();
            boolean text = v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()
                    && v.getAsString().length() <= 200;
            boolean whole = v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()
                    && v.getAsString().matches("-?[0-9]{1,15}");
            if (!ARG_KEY.matcher(e.getKey()).matches() || !(text || whole)) {
                return "action.args values must be short strings or integers";
            }
        }
        return null;
    }

    /** The action tool must be one the authenticated agent itself exposes in Zer0's registry. */
    private String registryProblem(String agent, JsonObject body) {
        JsonElement a = body.get("action");
        if (a == null || !a.isJsonObject()) {
            return null;
        }
        String tool = string(a.getAsJsonObject(), "tool");
        return registry.find(agent + "__" + tool).filter(t -> t.server().equals(agent)).isPresent() ? null
                : "action.tool is not a tool of " + agent;
    }

    private static AgentNotifier.Action action(JsonObject body) {
        if (!(body.get("action") instanceof JsonObject o)) {
            return null;
        }
        return new AgentNotifier.Action(string(o, "tool"), string(o, "label"), o.getAsJsonObject("args"));
    }

    /** An absolute https URL without user info (http only for localhost), at most {@link #MAX_URL} characters. */
    static boolean link(String url) {
        if (url == null || url.length() > MAX_URL) {
            return false;
        }
        try {
            URI u = new URI(url);
            if (!u.isAbsolute() || u.getHost() == null || u.getRawUserInfo() != null) {
                return false;
            }
            String host = u.getHost().toLowerCase(Locale.ROOT);
            boolean local = host.equals("localhost") || host.equals("127.0.0.1");
            return "https".equals(u.getScheme()) || ("http".equals(u.getScheme()) && local);
        } catch (Exception e) {
            return false;
        }
    }

    /** The field when it is a JSON string, else null. */
    static String string(JsonObject body, String field) {
        JsonElement e = body.get(field);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    /** True when the field is absent, null or a string. */
    private static boolean nullOr(JsonObject body, String field) {
        JsonElement e = body.get(field);
        return e == null || e.isJsonNull() || (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString());
    }

    private static ResponseEntity<Map<String, Object>> bad(String clientId, String description) {
        log.info("Notify: client={} refused: bad body ({})", clientId, description);
        return answer(HttpStatus.BAD_REQUEST, Map.of("error", "invalid_request", "error_description", description));
    }

    private static ResponseEntity<Map<String, Object>> answer(HttpStatus status, Map<String, Object> body) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(status).cacheControl(CacheControl.noStore());
        if (status == HttpStatus.UNAUTHORIZED) {
            b.header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"zer0\"");
        }
        return b.body(new LinkedHashMap<>(body));
    }
}
