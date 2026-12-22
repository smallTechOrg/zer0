package com.zer0.identity;

import com.zer0.config.Zer0Properties;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The agents registered as OIDC clients (client_id = agent name). From the agent registry (agents.json) and
 * ZER0_OIDC_CLIENTS ({@code name=uri[ uri...];name=...}) at start, secrets in ZER0_OIDC_SECRET_&lt;NAME&gt;, and from
 * the admin page.
 * Only a SHA-256 of each secret is stored; a secret generated on the admin page is shown once.
 */
@Component
public class OidcClients {

    private static final Logger log = LoggerFactory.getLogger(OidcClients.class);
    /** Compared against when the client is unknown, so the time taken does not tell whether it exists. */
    private static final byte[] NO_HASH = Secrets.sha256("no client");
    /** The shortest client secret accepted from ZER0_OIDC_SECRET_*. */
    static final int MIN_SECRET_LENGTH = 32;

    public record Client(String clientId, List<String> redirectUris, byte[] secretHash, boolean secretFromEnv,
            OffsetDateTime secretSetAt, String tenant, String managedBy) {

        public boolean hasSecret() {
            return secretHash != null;
        }

        public boolean fromEnv() {
            return "env".equals(managedBy);
        }
    }

    private final JdbcClient jdbc;
    private final Zer0Properties.Identity settings;
    private final Environment env;

    private final com.zer0.agents.Agents registry;

    public OidcClients(JdbcClient jdbc, Zer0Properties props, Environment env, com.zer0.agents.Agents registry) {
        this.registry = registry;
        this.jdbc = jdbc;
        this.settings = props.identity();
        this.env = env;
    }

    /**
     * Applies the agent registry's redirect URIs, then ZER0_OIDC_CLIENTS (adds or overrides, for local runs), and the
     * ZER0_OIDC_SECRET_* values.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void syncFromEnvironment() {
        Map<String, List<String>> configured = new LinkedHashMap<>();
        registry.redirectUris().forEach((name, uris) -> {
            if (uris.stream().allMatch(OidcClients::validRedirectUri)) {
                configured.put(name, uris);
            } else {
                log.warn("Agent registry: {} has an invalid redirect URI and is skipped", name);
            }
        });
        configured.putAll(parse(settings.oidcClients()));
        for (var e : configured.entrySet()) {
            String name = e.getKey();
            String secret = env.getProperty("ZER0_OIDC_SECRET_" + name.toUpperCase(Locale.ROOT).replace('-', '_'), "")
                    .strip();
            if (!secret.isEmpty() && secret.length() < MIN_SECRET_LENGTH) {
                log.warn("OIDC client {}: ZER0_OIDC_SECRET_* is shorter than {} characters and is ignored "
                        + "(use e.g. openssl rand -hex 32)", name, MIN_SECRET_LENGTH);
                secret = "";
            }
            jdbc.sql("""
                    INSERT INTO oidc_client (client_id, redirect_uris, managed_by) VALUES (?, ?, 'env')
                    ON CONFLICT (client_id) DO UPDATE SET redirect_uris = EXCLUDED.redirect_uris, managed_by = 'env'""")
                    .param(name).param(String.join("\n", e.getValue())).update();
            if (!secret.isBlank()) {
                jdbc.sql("""
                        UPDATE oidc_client SET secret_hash = ?, secret_from_env = true,
                            secret_set_at = CASE WHEN secret_hash = ? THEN secret_set_at ELSE now() END
                        WHERE client_id = ?""")
                        .param(Secrets.sha256(secret.strip())).param(Secrets.sha256(secret.strip())).param(name).update();
            } else {
                // A secret that came from the environment and is no longer there is withdrawn.
                jdbc.sql("UPDATE oidc_client SET secret_hash = NULL, secret_from_env = false WHERE client_id = ? "
                        + "AND secret_from_env").param(name).update();
            }
            log.info("OIDC client {}: {} redirect URI(s), secret {}", name, e.getValue().size(),
                    secret.isBlank() ? "managed on the admin page" : "from ZER0_OIDC_SECRET_*");
        }
        // Clients that left the registry and ZER0_OIDC_CLIENTS stay, managed on the admin page from now on.
        List<String> names = new ArrayList<>(configured.keySet());
        for (Client c : all()) {
            if (c.fromEnv() && !names.contains(c.clientId())) {
                jdbc.sql("UPDATE oidc_client SET managed_by = 'admin' WHERE client_id = ?").param(c.clientId()).update();
            }
        }
    }

    /** Parses {@code sales0=https://a/cb https://b/cb;tools0=https://c/cb}. Invalid entries are skipped (logged). */
    static Map<String, List<String>> parse(String value) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (value == null || value.isBlank()) {
            return out;
        }
        for (String entry : value.split(";")) {
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                if (!entry.isBlank()) {
                    log.warn("Ignoring ZER0_OIDC_CLIENTS entry without name=uri");
                }
                continue;
            }
            String name = entry.substring(0, eq).strip().toLowerCase(Locale.ROOT);
            List<String> uris = Arrays.stream(entry.substring(eq + 1).split("[\\s|]+")).filter(s -> !s.isBlank())
                    .map(String::strip).toList();
            List<String> bad = uris.stream().filter(u -> !validRedirectUri(u)).toList();
            if (!Roles.validAgentName(name) || uris.isEmpty() || !bad.isEmpty()) {
                log.warn("Ignoring ZER0_OIDC_CLIENTS entry '{}': name must be [a-z0-9_-] and every redirect URI an "
                        + "absolute https URL without fragment (http only for localhost)", name);
                continue;
            }
            out.put(name, uris);
        }
        return out;
    }

    /** An absolute https URI without fragment or user info; http only for localhost. */
    public static boolean validRedirectUri(String uri) {
        try {
            URI u = new URI(uri);
            if (u.getHost() == null || u.getFragment() != null || u.getRawUserInfo() != null || !u.isAbsolute()) {
                return false;
            }
            String host = u.getHost().toLowerCase(Locale.ROOT);
            boolean local = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
            return "https".equals(u.getScheme()) || ("http".equals(u.getScheme()) && local);
        } catch (Exception e) {
            return false;
        }
    }

    public Optional<Client> find(String clientId) {
        if (clientId == null || !Roles.validAgentName(clientId)) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT * FROM oidc_client WHERE client_id = ?").param(clientId).query((rs, i) -> client(rs))
                .optional();
    }

    public List<Client> all() {
        return jdbc.sql("SELECT * FROM oidc_client ORDER BY client_id").query((rs, i) -> client(rs)).list();
    }

    private static Client client(java.sql.ResultSet rs) throws java.sql.SQLException {
        String uris = rs.getString("redirect_uris");
        return new Client(rs.getString("client_id"),
                uris == null || uris.isBlank() ? List.of() : List.of(uris.split("\n")), rs.getBytes("secret_hash"),
                rs.getBoolean("secret_from_env"), rs.getObject("secret_set_at", OffsetDateTime.class),
                rs.getString("tenant"), rs.getString("managed_by"));
    }

    /** The client when the id and secret match; the comparison takes the same time whether or not it exists. */
    public Optional<Client> authenticate(String clientId, String secret) {
        Optional<Client> client = find(clientId);
        byte[] hash = client.map(Client::secretHash).orElse(null);
        boolean ok = Secrets.matches(hash == null ? NO_HASH : hash, secret);
        return ok && hash != null ? client : Optional.empty();
    }

    /** Adds a client managed on the admin page. */
    public void create(String clientId, List<String> redirectUris) {
        jdbc.sql("INSERT INTO oidc_client (client_id, redirect_uris, managed_by) VALUES (?, ?, 'admin')")
                .param(clientId).param(String.join("\n", redirectUris)).update();
    }

    /** Changes the redirect URIs of a client managed on the admin page (not one from ZER0_OIDC_CLIENTS). */
    public boolean setRedirectUris(String clientId, List<String> redirectUris) {
        return jdbc.sql("UPDATE oidc_client SET redirect_uris = ? WHERE client_id = ? AND managed_by = 'admin'")
                .param(String.join("\n", redirectUris)).param(clientId).update() == 1;
    }

    /**
     * A new random secret for the client, returned once; only its hash is kept. Refused (empty) for a client whose
     * secret comes from ZER0_OIDC_SECRET_*: change that setting instead.
     */
    public Optional<String> rotate(String clientId) {
        String secret = "z0cs_" + Secrets.token(32);
        int n = jdbc.sql("UPDATE oidc_client SET secret_hash = ?, secret_set_at = now() WHERE client_id = ? "
                + "AND NOT secret_from_env").param(Secrets.sha256(secret)).param(clientId).update();
        if (n == 1) {
            log.info("OIDC client {}: secret rotated on the admin page", clientId);
            return Optional.of(secret);
        }
        return Optional.empty();
    }
}
