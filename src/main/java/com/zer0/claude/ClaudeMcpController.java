package com.zer0.claude;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.zer0.identity.Directory;
import com.zer0.identity.IdentityTokens;
import com.zer0.identity.Roles;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import com.zer0.web.OidcProviderController;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * SMA-225: Zer0's own MCP server for Claude, a gateway to the agents. {@code POST /mcp} (Streamable HTTP, plain JSON
 * answers, no sessions) lists the tools of the agents the signed-in person has a role for in the grant's tenant and
 * calls them with that person's X-Zer0-Identity, exactly as a Slack question would. Also the discovery Claude needs
 * to sign in: protected-resource metadata (RFC 9728), authorization-server metadata (RFC 8414) and dynamic client
 * registration (RFC 7591).
 */
@RestController
public class ClaudeMcpController {

    private static final Logger log = LoggerFactory.getLogger(ClaudeMcpController.class);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    static final String REGISTER_PATH = "/oauth2/register";
    static final List<String> PROTOCOLS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    static final int MAX_BODY = 1_000_000;

    private final ClaudeAccess access;
    private final IdentityTokens tokens;
    private final Directory directory;
    private final AgentRegistry agents;
    private final String version;

    public ClaudeMcpController(ClaudeAccess access, IdentityTokens tokens, Directory directory, AgentRegistry agents,
            @Value("${ZER0_VERSION:dev}") String version) {
        this.access = access;
        this.tokens = tokens;
        this.directory = directory;
        this.agents = agents;
        this.version = version == null || version.isBlank() ? "dev" : version.strip();
    }

    // ---- discovery ----

    @GetMapping({"/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp"})
    public ResponseEntity<Map<String, Object>> protectedResource() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("resource", access.resource());
        d.put("authorization_servers", List.of(tokens.issuer()));
        d.put("bearer_methods_supported", List.of("header"));
        d.put("resource_name", "Zer0");
        return cached(d);
    }

    @GetMapping({"/.well-known/oauth-authorization-server", "/.well-known/oauth-authorization-server/mcp"})
    public ResponseEntity<Map<String, Object>> authorizationServer() {
        String iss = tokens.issuer();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("issuer", iss);
        d.put("authorization_endpoint", iss + OidcProviderController.AUTHORIZE_PATH);
        d.put("token_endpoint", iss + OidcProviderController.TOKEN_PATH);
        d.put("registration_endpoint", iss + REGISTER_PATH);
        d.put("revocation_endpoint", iss + OidcProviderController.REVOKE_PATH);
        d.put("jwks_uri", iss + "/.well-known/jwks.json");
        d.put("response_types_supported", List.of("code"));
        d.put("grant_types_supported", List.of("authorization_code", "refresh_token"));
        d.put("token_endpoint_auth_methods_supported", List.of("none", "client_secret_basic"));
        d.put("code_challenge_methods_supported", List.of("S256"));
        d.put("scopes_supported", List.of("zer0"));
        return cached(d);
    }

    private static ResponseEntity<Map<String, Object>> cached(Map<String, Object> body) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)))
                .header("Access-Control-Allow-Origin", "*").body(body);
    }

    /** RFC 7591, public clients only, with Claude's return addresses (or loopback for Claude Code). */
    @PostMapping(REGISTER_PATH)
    public ResponseEntity<Map<String, Object>> register(HttpServletRequest request) {
        JsonObject body = readJson(request);
        if (body == null) {
            return registerError("invalid_client_metadata", "the body must be a JSON object");
        }
        List<String> uris = new java.util.ArrayList<>();
        if (body.get("redirect_uris") instanceof JsonArray a) {
            for (JsonElement e : a) {
                if (e.isJsonPrimitive()) {
                    uris.add(e.getAsString());
                }
            }
        }
        // Whatever method the client asks for, it is registered as a public client (PKCE, no secret): RFC 7591 lets
        // the server choose, and the answer says "none".
        String method = string(body, "token_endpoint_auth_method");
        ClaudeAccess.Registered r = access.register(string(body, "client_name"), uris);
        if (r.outcome() == ClaudeAccess.Registration.TOO_MANY) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).cacheControl(CacheControl.noStore())
                    .body(Map.of("error", "temporarily_unavailable", "error_description", "too many registrations"));
        }
        if (r.outcome() == ClaudeAccess.Registration.BAD_REDIRECT) {
            log.info("MCP client registration refused: redirect_uris not allowed: {} (asked auth method {})",
                    uris.stream().map(ClaudeMcpController::origin).toList(), method);
            return registerError("invalid_redirect_uri",
                    "Zer0 accepts Claude's return addresses and loopback addresses only");
        }
        log.info("MCP client registered: client={} name={} redirects={} asked_auth={}", r.client().clientId(),
                r.client().name(), r.client().redirectUris(), method);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("client_id", r.client().clientId());
        out.put("client_id_issued_at", java.time.Instant.now().getEpochSecond());
        out.put("client_name", r.client().name());
        out.put("redirect_uris", r.client().redirectUris());
        out.put("grant_types", List.of("authorization_code", "refresh_token"));
        out.put("response_types", List.of("code"));
        out.put("token_endpoint_auth_method", "none");
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(out);
    }

    /** Scheme, host and path of a URI, for logs (no query). */
    static String origin(String uri) {
        try {
            java.net.URI u = new java.net.URI(uri);
            return u.getScheme() + "://" + u.getHost() + (u.getPort() < 0 ? "" : ":" + u.getPort()) + u.getPath();
        } catch (java.net.URISyntaxException | RuntimeException e) {
            return "(not a URI)";
        }
    }

        private static ResponseEntity<Map<String, Object>> registerError(String error, String description) {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .body(Map.of("error", error, "error_description", description));
    }

    // ---- the MCP endpoint ----

    @RequestMapping(path = "/mcp", method = {RequestMethod.GET, RequestMethod.DELETE})
    public ResponseEntity<String> noStream() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header(HttpHeaders.ALLOW, "POST").body("");
    }

    /** Who is calling: the person, their tenant and the grant. */
    record Caller(ClaudeAccess.Grant grant, Directory.AppUser user, String tenant) {}

    @PostMapping("/mcp")
    public ResponseEntity<String> mcp(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        String token = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7).strip()
                : null;
        Optional<ClaudeAccess.Grant> grant = token == null ? Optional.empty() : access.verify(token);
        if (grant.isEmpty()) {
            String challenge = "Bearer resource_metadata=\"" + tokens.issuer()
                    + "/.well-known/oauth-protected-resource/mcp\"" + (token == null ? "" : ", error=\"invalid_token\"");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, challenge)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"error\":\"invalid_token\",\"error_description\":\"Sign in to Zer0 first.\"}");
        }
        JsonObject msg = readJson(request);
        if (msg == null) {
            return json(HttpStatus.BAD_REQUEST, error(null, -32700, "Parse error: send one JSON-RPC message"));
        }
        JsonElement id = msg.get("id");
        String method = string(msg, "method");
        if (method == null) {
            // A response or something else from the client: nothing to answer.
            return ResponseEntity.accepted().build();
        }
        if (id == null || id.isJsonNull()) {
            return ResponseEntity.accepted().build(); // a notification (e.g. notifications/initialized)
        }
        ClaudeAccess.Grant g = grant.get();
        Optional<Directory.AppUser> user = directory.user(g.userId());
        boolean member = user.isPresent() && directory.tenantRole(g.tenant(), g.userId()).isPresent();
        if (!member || !access.enabled(g.tenant())) {
            return json(HttpStatus.OK, error(id, -32001, !member
                    ? "You are no longer a member of " + g.tenant() + " in Zer0."
                    : "Using Zer0 from Claude is turned off for " + g.tenant() + ". Ask a Zer0 admin."));
        }
        access.touch(g.id());
        Caller caller = new Caller(g, user.get(), g.tenant());
        JsonObject params = msg.get("params") instanceof JsonObject p ? p : new JsonObject();
        return switch (method) {
            case "initialize" -> json(HttpStatus.OK, result(id, initialize(params)));
            case "ping" -> json(HttpStatus.OK, result(id, new JsonObject()));
            case "tools/list" -> json(HttpStatus.OK, result(id, listTools(caller)));
            case "tools/call" -> json(HttpStatus.OK, callTool(id, caller, params));
            default -> json(HttpStatus.OK, error(id, -32601, "Method not found: " + method));
        };
    }

    private JsonObject initialize(JsonObject params) {
        String asked = string(params, "protocolVersion");
        JsonObject r = new JsonObject();
        r.addProperty("protocolVersion", asked != null && PROTOCOLS.contains(asked) ? asked : PROTOCOLS.get(1));
        JsonObject caps = new JsonObject();
        JsonObject tools = new JsonObject();
        tools.addProperty("listChanged", false);
        caps.add("tools", tools);
        r.add("capabilities", caps);
        JsonObject info = new JsonObject();
        info.addProperty("name", "zer0");
        info.addProperty("title", "Zer0");
        info.addProperty("version", version);
        r.add("serverInfo", info);
        r.addProperty("instructions", "Zer0 is smallTech's agent hub. Its tools are the agents' tools (tools0, sales0, "
                + "...), named <agent>__<tool>, and run as the signed-in person with their roles. Tools not marked "
                + "read-only change something (post, create, update): confirm with the person before calling them.");
        return r;
    }

    /** The agents this person may use in the grant's tenant (at least viewer), with their roles. */
    private Map<String, String> roles(Caller caller) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, String> roles = directory.agentRoles(caller.tenant(), caller.user().id());
        for (String agent : agents.servers()) {
            if (Roles.atLeast(roles.get(agent), "viewer")) {
                out.put(agent, roles.get(agent));
            }
        }
        return out;
    }

    private JsonObject listTools(Caller caller) {
        JsonArray list = new JsonArray();
        for (AgentRegistry.ModelTool t : agents.modelToolsOf(roles(caller).keySet())) {
            JsonObject tool = new JsonObject();
            tool.addProperty("name", t.qualifiedName());
            tool.addProperty("description", t.spec().description());
            JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", GSON.toJsonTree(t.spec().properties()));
            if (!t.spec().required().isEmpty()) {
                schema.add("required", GSON.toJsonTree(t.spec().required()));
            }
            tool.add("inputSchema", schema);
            JsonObject annotations = new JsonObject();
            annotations.addProperty("readOnlyHint", t.readOnly());
            if (!t.readOnly()) {
                annotations.addProperty("destructiveHint", true);
            }
            tool.add("annotations", annotations);
            list.add(tool);
        }
        JsonObject r = new JsonObject();
        r.add("tools", list);
        return r;
    }

    private JsonObject callTool(JsonElement id, Caller caller, JsonObject params) {
        String name = string(params, "name");
        Map<String, String> roles = roles(caller);
        Optional<AgentRegistry.ModelTool> tool = name == null ? Optional.empty()
                : agents.find(name).filter(t -> roles.containsKey(t.server()));
        if (tool.isEmpty()) {
            return error(id, -32602, "Unknown tool: " + name);
        }
        Map<String, Object> args = params.get("arguments") instanceof JsonObject a
                ? GSON.fromJson(a, new TypeToken<Map<String, Object>>() {}.getType()) : Map.of();
        String slackId = directory.links(caller.user().id()).stream()
                .filter(l -> caller.tenant().equals(l.tenant())).map(Directory.SlackLink::slackUserId).findFirst()
                .orElse(null);
        AgentRegistry.CallContext context = new AgentRegistry.CallContext(audience(caller.user(), slackId), null,
                slackId, Set.copyOf(roles.keySet()), agent -> roles.get(agent) == null ? null
                        : tokens.forAgentCall(agent, caller.user(), caller.tenant(), roles.get(agent), slackId));
        JsonObject r = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject text = new JsonObject();
        text.addProperty("type", "text");
        boolean failed;
        try {
            McpClient.Result result = agents.call(tool.get(), args, context);
            failed = result.isError();
            text.addProperty("text", result.text() == null || result.text().isEmpty() ? "(no output)" : result.text());
        } catch (McpClient.McpException e) {
            failed = true;
            text.addProperty("text", tool.get().server() + " did not answer: " + e.getMessage());
        }
        log.info("mcp_call client={} grant={} sub={} tenant={} tool={} error={}", caller.grant().clientId(),
                caller.grant().id(), caller.user().id(), caller.tenant(), tool.get().qualifiedName(), failed);
        content.add(text);
        r.add("content", content);
        r.addProperty("isError", failed);
        return result(id, r);
    }

    /** Only this person sees the answer, as in a Slack DM. */
    static JsonObject audience(Directory.AppUser user, String slackId) {
        JsonObject member = new JsonObject();
        member.addProperty("slack_user_id", slackId != null ? slackId : "zer0:" + user.id());
        member.addProperty("email", user.email());
        JsonArray members = new JsonArray();
        members.add(member);
        JsonObject a = new JsonObject();
        a.add("members", members);
        return a;
    }

    // ---- JSON-RPC ----

    private static JsonObject result(JsonElement id, JsonObject result) {
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.add("id", id);
        o.add("result", result);
        return o;
    }

    private static JsonObject error(JsonElement id, int code, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.add("id", id == null ? com.google.gson.JsonNull.INSTANCE : id);
        JsonObject e = new JsonObject();
        e.addProperty("code", code);
        e.addProperty("message", message);
        o.add("error", e);
        return o;
    }

    private static ResponseEntity<String> json(HttpStatus status, JsonObject body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                .body(GSON.toJson(body));
    }

    private static JsonObject readJson(HttpServletRequest request) {
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) {
                return null;
            }
            JsonElement e = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    private static String string(JsonObject o, String name) {
        JsonElement e = o.get(name);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }
}
