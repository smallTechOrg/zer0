package com.zer0.agents;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zer0's one list of agents (spec/agent-standard.md section 1), read once from {@code agents.json}: the classpath
 * file by default, or the file named by ZER0_AGENTS_FILE ({@code none} = no agents, used by tests).
 */
public final class Agents {

    private static final Logger log = LoggerFactory.getLogger(Agents.class);
    private static final Gson GSON = new Gson();

    /** One agent. {@code mcp} is null when it has no MCP server for Zer0 (yet). */
    public record Agent(String name, String title, String url, String mcp, String health, List<String> redirectUris,
            List<String> codeOnlyTools, List<String> offersScopes) {

        /** The agent's public health check (spec/agent-standard.md section 4). */
        public String healthUrl() {
            return health != null ? health : url + "/health";
        }

        public boolean hasMcp() {
            return mcp != null;
        }
    }

    private final List<Agent> agents;

    public Agents(List<Agent> agents) {
        this.agents = List.copyOf(agents);
    }

    /** No agents at all. */
    public static Agents none() {
        return new Agents(List.of());
    }

    /** Loads {@code file}: blank = the classpath agents.json, {@code none} = no agents, else a path. */
    public static Agents load(String file) {
        String where = file == null || file.isBlank() ? "classpath:agents.json" : file.strip();
        if (where.equals("none")) {
            return none();
        }
        try (InputStream in = where.startsWith("classpath:")
                ? Agents.class.getClassLoader().getResourceAsStream(where.substring("classpath:".length()))
                : Files.newInputStream(Path.of(where))) {
            if (in == null) {
                throw new IllegalStateException("agents file not found: " + where);
            }
            Agents out = parse(GSON.fromJson(new InputStreamReader(in, StandardCharsets.UTF_8), JsonObject.class));
            log.info("Agent registry {}: {}", where, out.names());
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read agents file " + where, e);
        }
    }

    /** Parses the file's JSON. A malformed entry stops Zer0 from starting: the registry must be right. */
    static Agents parse(JsonObject root) {
        List<Agent> out = new ArrayList<>();
        JsonArray list = root == null ? null : root.getAsJsonArray("agents");
        if (list == null) {
            throw new IllegalStateException("agents file has no \"agents\" list");
        }
        for (JsonElement e : list) {
            JsonObject o = e.getAsJsonObject();
            String name = string(o, "name");
            if (name == null || !name.matches("[a-z0-9][a-z0-9_-]{0,30}")) {
                throw new IllegalStateException("agent name must be [a-z0-9_-]: " + name);
            }
            String url = trimSlash(string(o, "url"));
            if (url == null || !url.startsWith("https://")) {
                throw new IllegalStateException("agent " + name + ": url must be https");
            }
            if (out.stream().anyMatch(a -> a.name().equals(name))) {
                throw new IllegalStateException("agent " + name + " is listed twice");
            }
            out.add(new Agent(name.toLowerCase(Locale.ROOT), Optional.ofNullable(string(o, "title")).orElse(name), url,
                    string(o, "mcp"), string(o, "health"), strings(o, "redirect_uris"), strings(o, "code_only_tools"),
                    strings(o, "offers_scopes")));
        }
        return new Agents(out);
    }

    public List<Agent> all() {
        return agents;
    }

    public List<String> names() {
        return agents.stream().map(Agent::name).toList();
    }

    public Optional<Agent> find(String name) {
        return agents.stream().filter(a -> a.name().equals(name)).findFirst();
    }

    /** Sign-in redirect URIs per agent, for agents that have any. */
    public Map<String, List<String>> redirectUris() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        agents.stream().filter(a -> !a.redirectUris().isEmpty()).forEach(a -> out.put(a.name(), a.redirectUris()));
        return out;
    }

    /** Scopes each agent offers to other agents (agent links), for agents that offer any. */
    public Map<String, List<String>> offeredScopes() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        agents.stream().filter(a -> !a.offersScopes().isEmpty()).forEach(a -> out.put(a.name(), a.offersScopes()));
        return out;
    }

    /** Tools of any agent that only other agents may call. */
    public List<String> codeOnlyTools() {
        return agents.stream().flatMap(a -> a.codeOnlyTools().stream()).distinct().toList();
    }

    private static String string(JsonObject o, String key) {
        JsonElement v = o.get(key);
        return v == null || v.isJsonNull() ? null : v.getAsString().strip();
    }

    private static List<String> strings(JsonObject o, String key) {
        JsonElement v = o.get(key);
        if (v == null || v.isJsonNull()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        v.getAsJsonArray().forEach(x -> out.add(x.getAsString().strip()));
        return List.copyOf(out);
    }

    private static String trimSlash(String url) {
        if (url == null) {
            return null;
        }
        String u = url;
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }
}
