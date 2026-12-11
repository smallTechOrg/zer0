package com.zer0.config;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** Every Zer0 setting, bound from {@code zer0.*} (environment variables ZER0_*). */
@ConfigurationProperties(prefix = "zer0")
public record Zer0Properties(Model model, BigDecimal monthlyBudgetUsd, Slack slack, Mcp mcp, String adminToken,
        Identity identity, Actions actions, Memory memory) {

    @ConstructorBinding
    public Zer0Properties {}

    /** The Phase 7 shape, without channel-memory settings (they then take their defaults). */
    public Zer0Properties(Model model, BigDecimal monthlyBudgetUsd, Slack slack, Mcp mcp, String adminToken,
            Identity identity, Actions actions) {
        this(model, monthlyBudgetUsd, slack, mcp, adminToken, identity, actions, null);
    }

    /** The Phase 6 shape, without action settings (they then take their defaults). */
    public Zer0Properties(Model model, BigDecimal monthlyBudgetUsd, Slack slack, Mcp mcp, String adminToken,
            Identity identity) {
        this(model, monthlyBudgetUsd, slack, mcp, adminToken, identity, null, null);
    }

    /**
     * Channel memory (spec/slack-teammate.md › "Channel memory", "Budgets"; Phase 8).
     * {@code messageRetentionDays} is ZER0_MESSAGE_RETENTION_DAYS: stored channel messages older than this many days
     * are deleted at the tick; 0 (the default) keeps them forever. {@code backgroundBudgetUsd} is
     * ZER0_BACKGROUND_BUDGET_USD (default 50): the monthly cap on background model work (briefs; later proactive
     * checks and roundups), separate from the answering cap; 0 or less turns background work off. {@code tickToken}
     * is ZER0_TICK_TOKEN, the bearer of {@code POST /internal/tick}; empty disables the endpoint (404).
     */
    public record Memory(Integer messageRetentionDays, BigDecimal backgroundBudgetUsd, String tickToken) {

        public static final BigDecimal DEFAULT_BACKGROUND_BUDGET_USD = new BigDecimal("50");
        public static final Memory DEFAULT = new Memory(0, DEFAULT_BACKGROUND_BUDGET_USD, "");

        /** Days to keep stored messages; 0 = forever (negative values count as 0). */
        public int retentionDays() {
            return messageRetentionDays == null ? 0 : Math.max(0, messageRetentionDays);
        }

        /** The background cap in USD; unset = 50. */
        public BigDecimal backgroundBudget() {
            return backgroundBudgetUsd == null ? DEFAULT_BACKGROUND_BUDGET_USD : backgroundBudgetUsd;
        }

        public boolean tickEnabled() {
            return hasText(tickToken);
        }
    }

    public Memory memory() {
        return memory != null ? memory : Memory.DEFAULT;
    }

    /**
     * Actions (spec/agent.md › "Actions (Phase 7)"). {@code noConfirmTools} is ZER0_NO_CONFIRM_TOOLS: qualified tool
     * names (agent__tool), comma separated, that run without Confirm as small writes. Null (unset) = the default
     * list; an empty value = none (every write needs Confirm).
     */
    public record Actions(String noConfirmTools) {

        public static final String DEFAULT_NO_CONFIRM_TOOLS = "tools0__linear_create_issue,tools0__trello_create_card,"
                + "tools0__comment_google_doc,tools0__linear_update_issue,tools0__linear_comment,"
                + "tools0__trello_update_card,tools0__trello_comment,tools0__github_comment,tools0__github_create_issue";

        public static final Actions DEFAULT = new Actions(DEFAULT_NO_CONFIRM_TOOLS);

        /**
         * The qualified names, in order, without blanks or duplicates. Drive tools (tool part starting {@code drive_})
         * are dropped: copies and other Drive writes always need Confirm (spec/agent.md › "Actions (Phase 7)").
         */
        public java.util.Set<String> noConfirm() {
            String value = noConfirmTools == null ? DEFAULT_NO_CONFIRM_TOOLS : noConfirmTools;
            java.util.Set<String> out = new java.util.LinkedHashSet<>();
            for (String name : value.split(",")) {
                String n = name.strip();
                if (!n.isEmpty() && !driveTool(n)) {
                    out.add(n);
                }
            }
            return java.util.Collections.unmodifiableSet(out);
        }

        private static boolean driveTool(String qualified) {
            int sep = qualified.indexOf("__");
            String tool = sep < 0 ? qualified : qualified.substring(sep + 2);
            return tool.startsWith("drive_");
        }
    }

    public Actions actions() {
        return actions != null ? actions : Actions.DEFAULT;
    }

    public record Model(String anthropicApiKey, String anthropicModel, String baseUrl, String model, String apiKey,
            BigDecimal inputPricePerMtok, BigDecimal outputPricePerMtok, int maxSteps) {

        /** True when an OpenAI-compatible endpoint is configured; it then wins over Anthropic. */
        public boolean openAiCompatible() {
            return hasText(baseUrl) && hasText(model);
        }

        public boolean configured() {
            return openAiCompatible() || hasText(anthropicApiKey);
        }

        public String activeModel() {
            return openAiCompatible() ? model : anthropicModel;
        }

        public BigDecimal cost(long inputTokens, long outputTokens) {
            BigDecimal in = inputPricePerMtok == null ? BigDecimal.ZERO : inputPricePerMtok;
            BigDecimal out = outputPricePerMtok == null ? BigDecimal.ZERO : outputPricePerMtok;
            return BigDecimal.valueOf(inputTokens).multiply(in).add(BigDecimal.valueOf(outputTokens).multiply(out))
                    .divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP);
        }
    }

    public record Slack(String botToken, String signingSecret, int holdOpenSeconds, String apiBase) {

        public boolean configured() {
            return hasText(botToken) && hasText(signingSecret);
        }

        public Duration holdOpen() {
            return Duration.ofSeconds(Math.max(1, holdOpenSeconds));
        }
    }

    public record Mcp(String servers) {}

    /**
     * Zer0 as the identity hub (spec/identity.md). {@code publicUrl} is the issuer and the base of every link Zer0
     * gives out; {@code signingKey} a PKCS#8 RSA private key in PEM (an ephemeral one is generated when empty).
     */
    public record Identity(String publicUrl, String defaultTenant, String bootstrapOwners, String signingKey,
            String signingKeyId, String oidcClients, Google google, String operators, String agentLinkScopes,
            Duration delegationTtlSignin, Duration delegationTtlIdentity) {

        /** Contract v1.1: a delegation from an agent's sign-in (ID token) lives this long; default 12 h. */
        public Duration delegationTtlFromSignIn() {
            return positive(delegationTtlSignin, Duration.ofHours(12));
        }

        /** Contract v1.1: a delegation from an MCP identity token lives this long; default 30 min. */
        public Duration delegationTtlFromIdentity() {
            return positive(delegationTtlIdentity, Duration.ofMinutes(30));
        }

        private static Duration positive(Duration d, Duration fallback) {
            return d == null || d.isNegative() || d.isZero() ? fallback : d;
        }

        /**
         * ZER0_AGENT_LINK_SCOPES ({@code agent=scope scope;agent2=...}): the scopes each target agent offers on the
         * agent-links page, in order; empty = taken from the agent registry. Malformed entries are skipped.
         */
        public java.util.Map<String, java.util.List<String>> offeredScopes() {
            String value = agentLinkScopes == null ? "" : agentLinkScopes;
            java.util.Map<String, java.util.List<String>> out = new java.util.LinkedHashMap<>();
            for (String entry : value.split(";")) {
                int eq = entry.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String agent = entry.substring(0, eq).strip().toLowerCase(java.util.Locale.ROOT);
                java.util.List<String> scopes = java.util.Arrays.stream(entry.substring(eq + 1).split("[\\s,]+"))
                        .map(String::strip).filter(s -> s.matches("[a-z0-9_-]+:[A-Za-z0-9_.-]+")).distinct().toList();
                if (agent.matches("[a-z0-9][a-z0-9_-]{0,30}") && !scopes.isEmpty()) {
                    out.put(agent, scopes);
                }
            }
            return out;
        }

        /** The issuer: the public URL without a trailing slash. */
        public String issuer() {
            String url = hasText(publicUrl) ? publicUrl.strip() : "http://localhost:8090";
            while (url.endsWith("/")) {
                url = url.substring(0, url.length() - 1);
            }
            return url;
        }

        public String tenant() {
            return hasText(defaultTenant) ? defaultTenant.strip().toLowerCase(java.util.Locale.ROOT) : "smalltech";
        }

        /** ZER0_BOOTSTRAP_OWNERS as lower-case emails. */
        public java.util.Set<String> bootstrapOwnerEmails() {
            return emails(bootstrapOwners);
        }

        /** ZER0_OPERATORS as lower-case emails: they run Zer0 (auto-join domains, OIDC clients). */
        public java.util.Set<String> operatorEmails() {
            return emails(operators);
        }

        private static java.util.Set<String> emails(String list) {
            java.util.Set<String> out = new java.util.LinkedHashSet<>();
            if (list != null) {
                for (String e : list.split(",")) {
                    if (!e.isBlank()) {
                        out.add(e.strip().toLowerCase(java.util.Locale.ROOT));
                    }
                }
            }
            return out;
        }

        public boolean googleConfigured() {
            return google != null && google.configured();
        }
    }

    /** Google as Zer0's own sign-in. The endpoints default to Google's and are overridden only in tests. */
    public record Google(String clientId, String clientSecret, String issuer, String authorizationUri,
            String tokenUri, String jwksUri) {

        public boolean configured() {
            return hasText(clientId) && hasText(clientSecret);
        }
    }

    public Identity identity() {
        return identity != null ? identity : new Identity(null, null, null, null, null, null, null, null, null, null, null);
    }

    /** True when ZER0_ADMIN_TOKEN is set; without it the /admin endpoints answer 401 to everyone. */
    public boolean adminEnabled() {
        return hasText(adminToken);
    }

    public boolean capped() {
        return monthlyBudgetUsd != null && monthlyBudgetUsd.signum() > 0;
    }

    static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
