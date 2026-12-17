package com.zer0.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.zer0.agent.LlmClient.ToolSpec;
import com.zer0.config.Zer0Properties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The agents Zer0 can call (ZER0_MCP_SERVERS) and the tools each one offers, as the model sees them. Arguments
 * that decide who may see what ({@link #INJECTED}) are removed from what the model sees and always filled in by
 * Zer0's code; tools meant for code only ({@link #CODE_ONLY}) are not offered to the model at all.
 */
@Component
public class AgentRegistry {

    private static final Logger log = LoggerFactory.getLogger(AgentRegistry.class);
    private static final Gson GSON = new Gson();
    static final Duration REFRESH = Duration.ofMinutes(10);
    static final Duration RETRY_AFTER_FAILURE = Duration.ofSeconds(30);

    /** Arguments Zer0's code fills in. Whatever a model puts in them is discarded. */
    public static final Set<String> INJECTED = Set.of("audience", "conversation", "asker_slack_id");
    /**
     * Tools never offered to a model: those Zer0's code calls itself (feedback buttons, corrections). The registry
     * adds the tools meant for agent-to-agent calls only (agents.json {@code code_only_tools}, e.g. inbox0's
     * {@code get_invoice_document}: raw document bytes for account0).
     */
    public static final Set<String> CODE_ONLY = Set.of("record_feedback", "submit_correction");

    /** A tool as the model sees it, and where it really lives. */
    public record ModelTool(String qualifiedName, String server, String tool, ToolSpec spec, Set<String> injected,
            boolean readOnly) {}

    /**
     * What Zer0's code knows about the current question, injected into every call that takes it. {@code agents}: the
     * agents this person may use (null: decided by the legacy per-agent Slack lists). {@code identity}: the
     * X-Zer0-Identity token for a call to an agent, or null (null function: none). {@code channelPost}: posts a new
     * message in the channel where the question was asked and returns its link (may be null); null when Zer0 cannot
     * post there (DMs, Claude, checks), and then the model is not offered the post tool (SMA-247).
     */
    public record CallContext(JsonObject audience, JsonObject conversation, String askerSlackId, Set<String> agents,
            java.util.function.Function<String, String> identity, Asker asker,
            java.util.function.Function<String, String> channelPost) {

        public CallContext(JsonObject audience, JsonObject conversation, String askerSlackId) {
            this(audience, conversation, askerSlackId, null, null, null, null);
        }

        public CallContext(JsonObject audience, JsonObject conversation, String askerSlackId, Set<String> agents,
                java.util.function.Function<String, String> identity) {
            this(audience, conversation, askerSlackId, agents, identity, null, null);
        }

        public CallContext(JsonObject audience, JsonObject conversation, String askerSlackId, Set<String> agents,
                java.util.function.Function<String, String> identity, Asker asker) {
            this(audience, conversation, askerSlackId, agents, identity, asker, null);
        }

        public String identityFor(String agent) {
            return identity == null ? null : identity.apply(agent);
        }
    }

    /**
     * Who is asking (SMA-234), so the model knows who "me" is: their name and email (from their Zer0 account, else
     * their Slack profile) and Slack user id. Any field may be null.
     */
    public record Asker(String name, String email, String slackUserId) {

        public boolean known() {
            return email != null || name != null || slackUserId != null;
        }
    }

    /** The health of one configured agent. */
    public record ServerStatus(String name, boolean up, String detail) {}

    private record Cached(List<McpClient.Tool> tools, Instant loadedAt, String error) {}

    private final Map<String, McpClient> clients = new LinkedHashMap<>();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Clock clock;
    /** Agent name to the Slack user ids who may use it. An agent with no entry is open to everyone. */
    private final Map<String, Set<String>> allowedUsers;

    /** Tools the model never sees: {@link #CODE_ONLY} plus the registry's agent-to-agent tools. */
    private final Set<String> codeOnly = new java.util.HashSet<>(CODE_ONLY);

    /**
     * The agents from ZER0_MCP_SERVERS when it is set (local runs, tests); otherwise every registry agent that has an
     * MCP URL and whose ZER0_MCP_TOKEN_&lt;NAME&gt; is set (an agent's MCP server refuses calls without its token).
     */
    @Autowired
    public AgentRegistry(Zer0Properties props, Environment env, com.zer0.agents.Agents registry) {
        this(clientsFor(props.mcp() == null ? null : props.mcp().servers(), env, registry), Clock.systemUTC(), null);
        this.codeOnly.addAll(registry.codeOnlyTools());
        this.clients.keySet().forEach(name -> {
            Set<String> users = parseUsers(env.getProperty("ZER0_AGENT_USERS_" + envName(name), ""));
            if (!users.isEmpty()) {
                this.allowedUsers.put(name, users);
                log.info("Agent {} is limited to {} Slack user(s)", name, users.size());
            }
        });
    }

    public AgentRegistry(List<McpClient> clients, Clock clock) {
        this(clients, clock, null);
    }

    public AgentRegistry(List<McpClient> clients, Clock clock, Map<String, Set<String>> allowedUsers) {
        clients.forEach(c -> this.clients.put(c.name(), c));
        this.clock = clock;
        this.allowedUsers = new ConcurrentHashMap<>(allowedUsers == null ? Map.of() : allowedUsers);
    }

    static String envName(String agent) {
        return agent.toUpperCase(Locale.ROOT).replace('-', '_');
    }

    /** Parses "U123, U456" (ZER0_AGENT_USERS_<NAME>); blank means no limit. */
    static Set<String> parseUsers(String value) {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (value != null) {
            for (String id : value.split(",")) {
                if (!id.isBlank()) {
                    out.add(id.strip());
                }
            }
        }
        return out;
    }

    /** True when this person may use this agent: it has no user list, or they are on it. */
    public boolean allowed(String server, String slackUserId) {
        Set<String> users = allowedUsers.get(server);
        return users == null || (slackUserId != null && users.contains(slackUserId));
    }

    static List<McpClient> clientsFor(String servers, Environment env, com.zer0.agents.Agents registry) {
        if (servers != null && !servers.isBlank()) {
            return parse(servers, env);
        }
        List<McpClient> out = new ArrayList<>();
        for (com.zer0.agents.Agents.Agent a : registry.all()) {
            String token = env.getProperty("ZER0_MCP_TOKEN_" + envName(a.name()), "").strip();
            if (a.hasMcp() && !token.isEmpty()) {
                out.add(new McpClient(a.name(), a.mcp(), token));
            } else if (a.hasMcp()) {
                log.info("Agent {} is in the registry but ZER0_MCP_TOKEN_{} is not set: not called", a.name(),
                        envName(a.name()));
            }
        }
        return out;
    }

    /** Parses "tools0=https://x/mcp,sales0=https://y/mcp"; each token comes from ZER0_MCP_TOKEN_<NAME>. */
    static List<McpClient> parse(String servers, Environment env) {
        List<McpClient> out = new ArrayList<>();
        if (servers == null || servers.isBlank()) {
            return out;
        }
        for (String entry : servers.split(",")) {
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                log.warn("Ignoring ZER0_MCP_SERVERS entry without name=url");
                continue;
            }
            String name = entry.substring(0, eq).strip().toLowerCase(Locale.ROOT);
            String url = entry.substring(eq + 1).strip();
            if (!name.matches("[a-z0-9][a-z0-9_-]{0,30}") || !(url.startsWith("https://") || url.startsWith("http://"))) {
                log.warn("Ignoring ZER0_MCP_SERVERS entry '{}': name must be [a-z0-9_-], url http(s)", name);
                continue;
            }
            String token = env.getProperty("ZER0_MCP_TOKEN_" + envName(name), "");
            out.add(new McpClient(name, url, token));
        }
        return out;
    }

    public List<String> servers() {
        return List.copyOf(clients.keySet());
    }

    /** The agents this person may use. */
    public List<String> servers(String slackUserId) {
        return clients.keySet().stream().filter(name -> allowed(name, slackUserId)).toList();
    }

    /** The tools the model may call for this person: those of the agents they may use. */
    public List<ModelTool> modelTools(String slackUserId) {
        return modelTools().stream().filter(t -> allowed(t.server(), slackUserId)).toList();
    }

    /** The tools of these agents only. */
    public List<ModelTool> modelToolsOf(Set<String> agents) {
        return modelTools().stream().filter(t -> agents.contains(t.server())).toList();
    }

    /** Every tool the model may call, across all agents that answered. An agent that is down offers none. */
    public List<ModelTool> modelTools() {
        List<ModelTool> out = new ArrayList<>();
        for (McpClient client : clients.values()) {
            for (McpClient.Tool tool : tools(client)) {
                if (codeOnly.contains(tool.name())) {
                    continue;
                }
                out.add(toModelTool(client.name(), tool));
            }
        }
        return out;
    }

    static ModelTool toModelTool(String server, McpClient.Tool tool) {
        JsonObject schema = tool.inputSchema();
        Map<String, Object> properties = new LinkedHashMap<>();
        Set<String> injected = new java.util.HashSet<>();
        if (schema.get("properties") instanceof JsonObject props) {
            for (var e : props.entrySet()) {
                if (INJECTED.contains(e.getKey())) {
                    injected.add(e.getKey());
                } else {
                    properties.put(e.getKey(), GSON.fromJson(e.getValue(), new TypeToken<Map<String, Object>>() {}.getType()));
                }
            }
        }
        List<String> required = new ArrayList<>();
        if (schema.get("required") != null && schema.get("required").isJsonArray()) {
            for (JsonElement r : schema.getAsJsonArray("required")) {
                if (r.isJsonPrimitive() && !INJECTED.contains(r.getAsString())) {
                    required.add(r.getAsString());
                }
            }
        }
        String qualified = (server + "__" + tool.name()).replaceAll("[^A-Za-z0-9_-]", "_");
        if (qualified.length() > 64) {
            qualified = qualified.substring(0, 64);
        }
        String description = "[" + server + "] " + (tool.description() == null ? "" : tool.description());
        return new ModelTool(qualified, server, tool.name(),
                new ToolSpec(qualified, description, properties, required, false), Set.copyOf(injected),
                tool.readOnly());
    }

    public Optional<ModelTool> find(String qualifiedName) {
        return modelTools().stream().filter(t -> t.qualifiedName().equals(qualifiedName)).findFirst();
    }

    /** Calls a tool the model chose, with Zer0's own values in every injected argument. */
    public McpClient.Result call(ModelTool tool, Map<String, Object> modelArguments, CallContext context) {
        return client(tool.server()).callTool(tool.tool(), finalArguments(tool, modelArguments, context),
                context == null ? null : context.identityFor(tool.server()));
    }

    /**
     * The arguments a call would be sent with: the model's, minus anything it put in an injected argument, plus
     * Zer0's own values for those. A tool that needs confirmation stores exactly this and runs it later.
     */
    public JsonObject finalArguments(ModelTool tool, Map<String, Object> modelArguments, CallContext context) {
        JsonObject args = modelArguments == null ? new JsonObject() : GSON.toJsonTree(modelArguments).getAsJsonObject();
        for (String key : INJECTED) {
            args.remove(key);
        }
        if (tool.injected().contains("audience")) {
            args.add("audience", context.audience() == null ? sharedOnly() : context.audience());
        }
        if (tool.injected().contains("conversation") && context.conversation() != null) {
            args.add("conversation", context.conversation());
        }
        if (tool.injected().contains("asker_slack_id") && context.askerSlackId() != null) {
            args.addProperty("asker_slack_id", context.askerSlackId());
        }
        return args;
    }

    /** A call made by Zer0's code (feedback, corrections), not by the model. */
    public McpClient.Result callDirect(String server, String tool, JsonObject arguments) {
        return callDirect(server, tool, arguments, null);
    }

    /** A call made by Zer0's code on someone's behalf, with their X-Zer0-Identity token (may be null). */
    public McpClient.Result callDirect(String server, String tool, JsonObject arguments, String identity) {
        return client(server).callTool(tool, arguments, identity);
    }

    public List<ServerStatus> status() {
        List<ServerStatus> out = new ArrayList<>();
        for (McpClient client : clients.values()) {
            List<McpClient.Tool> tools = tools(client);
            Cached cached = cache.get(client.name());
            if (cached != null && cached.error() != null && tools.isEmpty()) {
                out.add(new ServerStatus(client.name(), false, cached.error()));
            } else {
                out.add(new ServerStatus(client.name(), true, tools.size() + " tools"));
            }
        }
        return out;
    }

    private McpClient client(String server) {
        McpClient client = clients.get(server);
        if (client == null) {
            throw new McpClient.McpException("no agent called " + server + " is configured", null);
        }
        return client;
    }

    /** The server's tools, from a cache refreshed every 10 minutes (30 s after a failure). Never throws. */
    private List<McpClient.Tool> tools(McpClient client) {
        Instant now = clock.instant();
        Cached cached = cache.get(client.name());
        if (cached != null) {
            Duration age = Duration.between(cached.loadedAt(), now);
            if (age.compareTo(cached.error() == null ? REFRESH : RETRY_AFTER_FAILURE) < 0) {
                return cached.tools();
            }
        }
        try {
            List<McpClient.Tool> tools = client.listTools();
            cache.put(client.name(), new Cached(List.copyOf(tools), now, null));
            return tools;
        } catch (RuntimeException e) {
            log.warn("Agent {} did not list its tools: {}", client.name(), e.getMessage());
            // Keep serving the last good list, if there is one.
            List<McpClient.Tool> last = cached == null ? List.of() : cached.tools();
            cache.put(client.name(), new Cached(last, now, e.getMessage()));
            return last;
        }
    }

    static JsonObject sharedOnly() {
        JsonObject audience = new JsonObject();
        audience.add("members", new com.google.gson.JsonArray());
        return audience;
    }
}
