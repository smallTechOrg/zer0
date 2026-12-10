package com.zer0.agent;

import com.zer0.config.Zer0Properties;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The runtime model choice (V10 {@code app_setting}; spec/agent.md › "Decided: runtime model choice"): the default
 * model for everything, the optional reasoning model a session switches to after a few tool rounds, and the price of
 * each model. A missing key means the built-in default. Read through a 30-second cache; a change made here clears it
 * at once. Every change writes one line {@code model_setting_change key=.. before=.. after=.. by=..}.
 */
@Component
public class ModelSettings {

    private static final Logger log = LoggerFactory.getLogger(ModelSettings.class);

    public static final String HAIKU = "claude-haiku-5-5";
    public static final String SONNET = "claude-sonnet-5-5";
    public static final String OPUS = "claude-opus-5-5";
    /** The models an operator may choose (Anthropic only, through router0 or the direct Anthropic client). */
    public static final List<String> MODELS = List.of(HAIKU, SONNET, OPUS);
    /** The reasoning model value that turns escalation off. */
    public static final String NONE = "none";

    public static final String KEY_DEFAULT = "model.default";
    public static final String KEY_REASONING = "model.reasoning";
    public static final String KEY_ESCALATE = "model.escalate_after_rounds";
    public static final int DEFAULT_ESCALATE_AFTER_ROUNDS = 2;
    public static final int MAX_ESCALATE_AFTER_ROUNDS = 20;
    static final BigDecimal MAX_PRICE = new BigDecimal("1000");
    static final Duration CACHE_FOR = Duration.ofSeconds(30);

    /**
     * Assumed router0 prices, USD per million tokens (spec/agent.md › "Slack teammate (SMA-191)"); editable on the
     * admin models page.
     */
    public static final Map<String, Price> DEFAULT_PRICES = Map.of(
            HAIKU, new Price(new BigDecimal("1"), new BigDecimal("5")),
            SONNET, new Price(new BigDecimal("3"), new BigDecimal("15")),
            OPUS, new Price(new BigDecimal("5"), new BigDecimal("25")));

    /** USD per million input and output tokens. */
    public record Price(BigDecimal in, BigDecimal out) {

        public BigDecimal cost(long inputTokens, long outputTokens) {
            return BigDecimal.valueOf(inputTokens).multiply(in).add(BigDecimal.valueOf(outputTokens).multiply(out))
                    .divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP);
        }
    }

    /**
     * The settings in force. {@code reasoningModel} is null when escalation is off ("none"). {@code prices} has every
     * model of {@link #MODELS} plus any other priced model.
     */
    public record Snapshot(String defaultModel, String reasoningModel, int escalateAfterRounds,
            Map<String, Price> prices) {

        public Snapshot {
            prices = Map.copyOf(prices);
        }

        /** The model for a session's next call after {@code toolRounds} rounds of tool results. */
        public String modelFor(int toolRounds) {
            return reasoningModel != null && toolRounds >= escalateAfterRounds ? reasoningModel : defaultModel;
        }

        /** The cost of these tokens on {@code model}, or null when the model has no price. */
        public BigDecimal cost(String model, long inputTokens, long outputTokens) {
            Price p = model == null ? null : prices.get(model);
            return p == null ? null : p.cost(inputTokens, outputTokens);
        }

        /** Built-in defaults with {@code defaultModel} as the default model. */
        public static Snapshot defaults(String defaultModel) {
            return new Snapshot(defaultModel, SONNET, DEFAULT_ESCALATE_AFTER_ROUNDS, DEFAULT_PRICES);
        }
    }

    /** One stored setting, for the admin page. */
    public record Stored(String key, String value, String updatedBy, OffsetDateTime updatedAt) {}

    private final JdbcClient jdbc;
    private final String envDefault;
    private final Clock clock;
    private volatile Snapshot cached;
    private volatile Instant cachedAt = Instant.MIN;

    @Autowired
    public ModelSettings(JdbcClient jdbc, Zer0Properties props) {
        this(jdbc, envDefault(props.model().model()), Clock.systemUTC());
    }

    public ModelSettings(JdbcClient jdbc, String envDefault, Clock clock) {
        this.jdbc = jdbc;
        this.envDefault = envDefault;
        this.clock = clock;
    }

    /**
     * The default model before anyone changes it: ZER0_LLM_MODEL when it names a Claude model, otherwise
     * claude-haiku-5-5 (other providers' models are not allowed).
     */
    public static String envDefault(String llmModel) {
        String m = llmModel == null ? "" : llmModel.strip();
        if (m.isEmpty()) {
            return HAIKU;
        }
        if (!m.startsWith("claude-")) {
            log.warn("ZER0_LLM_MODEL is not a Claude model; using {} as the default model", HAIKU);
            return HAIKU;
        }
        return m;
    }

    /** The default model before any change on the admin page. */
    public String envDefault() {
        return envDefault;
    }

    /** The settings in force (at most 30 seconds old). A database failure keeps the last known settings. */
    public Snapshot current() {
        Instant now = clock.instant();
        Snapshot s = cached;
        if (s != null && now.isBefore(cachedAt.plus(CACHE_FOR))) {
            return s;
        }
        try {
            s = load();
        } catch (RuntimeException e) {
            log.warn("Model settings could not be read; using the {}: {}", s == null ? "defaults" : "last known",
                    e.toString());
            s = s == null ? Snapshot.defaults(envDefault) : s;
        }
        cached = s;
        cachedAt = now;
        return s;
    }

    /** Clears the cache: the next {@link #current()} reads the table. */
    public void refresh() {
        cached = null;
        cachedAt = Instant.MIN;
    }

    private Snapshot load() {
        Map<String, String> rows = new LinkedHashMap<>();
        jdbc.sql("SELECT key, value FROM app_setting").query((rs, n) -> rows.put(rs.getString(1), rs.getString(2)))
                .list();
        String defaultModel = envDefault;
        String reasoning = SONNET;
        int escalate = DEFAULT_ESCALATE_AFTER_ROUNDS;
        Map<String, Price> prices = new LinkedHashMap<>(DEFAULT_PRICES);
        // A stored value that is not valid (edited by hand) is ignored, so a bad row never breaks answering.
        if (valid(KEY_DEFAULT, rows.get(KEY_DEFAULT))) {
            defaultModel = rows.get(KEY_DEFAULT);
        }
        if (valid(KEY_REASONING, rows.get(KEY_REASONING))) {
            reasoning = rows.get(KEY_REASONING);
        }
        if (valid(KEY_ESCALATE, rows.get(KEY_ESCALATE))) {
            escalate = Integer.parseInt(rows.get(KEY_ESCALATE).strip());
        }
        for (String model : MODELS) {
            Price base = prices.get(model);
            String in = rows.get(priceKey(model, "in"));
            String out = rows.get(priceKey(model, "out"));
            prices.put(model, new Price(valid(priceKey(model, "in"), in) ? new BigDecimal(in.strip()) : base.in(),
                    valid(priceKey(model, "out"), out) ? new BigDecimal(out.strip()) : base.out()));
        }
        return new Snapshot(defaultModel, NONE.equals(reasoning) ? null : reasoning, escalate, prices);
    }

    public static String priceKey(String model, String direction) {
        return "price." + model + "." + direction;
    }

    /** Every key the admin page may set. */
    public static List<String> keys() {
        List<String> keys = new java.util.ArrayList<>(List.of(KEY_DEFAULT, KEY_REASONING, KEY_ESCALATE));
        for (String m : MODELS) {
            keys.add(priceKey(m, "in"));
            keys.add(priceKey(m, "out"));
        }
        return List.copyOf(keys);
    }

    /** Whether {@code value} is allowed for {@code key}. */
    public static boolean valid(String key, String value) {
        if (key == null || value == null) {
            return false;
        }
        String v = value.strip();
        if (KEY_DEFAULT.equals(key)) {
            return MODELS.contains(v);
        }
        if (KEY_REASONING.equals(key)) {
            return MODELS.contains(v) || NONE.equals(v);
        }
        if (KEY_ESCALATE.equals(key)) {
            try {
                int n = Integer.parseInt(v);
                return n >= 0 && n <= MAX_ESCALATE_AFTER_ROUNDS;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        if (keys().contains(key)) {
            try {
                BigDecimal p = new BigDecimal(v);
                return p.signum() > 0 && p.compareTo(MAX_PRICE) <= 0 && p.scale() <= 6;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    /** The value in force for {@code key}, as the admin page shows it. */
    public static String valueOf(Snapshot s, String key) {
        return switch (key) {
            case KEY_DEFAULT -> s.defaultModel();
            case KEY_REASONING -> s.reasoningModel() == null ? NONE : s.reasoningModel();
            case KEY_ESCALATE -> Integer.toString(s.escalateAfterRounds());
            default -> {
                for (String m : MODELS) {
                    if (key.equals(priceKey(m, "in"))) {
                        yield s.prices().get(m).in().stripTrailingZeros().toPlainString();
                    }
                    if (key.equals(priceKey(m, "out"))) {
                        yield s.prices().get(m).out().stripTrailingZeros().toPlainString();
                    }
                }
                throw new IllegalArgumentException("unknown setting: " + key);
            }
        };
    }

    /** The stored rows (only settings someone changed), by key. */
    public Map<String, Stored> stored() {
        Map<String, Stored> out = new LinkedHashMap<>();
        jdbc.sql("SELECT key, value, updated_by, updated_at FROM app_setting ORDER BY key")
                .query((rs, n) -> new Stored(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class)))
                .list().forEach(s -> out.put(s.key(), s));
        return out;
    }

    /**
     * Saves the given settings, all or none: every value that differs from the one in force must be valid, otherwise
     * nothing is saved and an {@link IllegalArgumentException} names the first bad key. Unchanged values are not
     * written (validation happens before any write). The cache is cleared afterwards, so
     * the next answer uses the new values. Returns the keys that changed.
     */
    public List<String> update(Map<String, String> values, String by) {
        refresh();
        Snapshot now = current();
        Map<String, String> changes = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : values.entrySet()) {
            String key = e.getKey();
            if (!keys().contains(key)) {
                throw new IllegalArgumentException("unknown setting: " + key);
            }
            String value = e.getValue() == null ? null : e.getValue().strip();
            String before = valueOf(now, key);
            if (value != null && same(key, before, value)) {
                continue;
            }
            if (!valid(key, value)) {
                throw new IllegalArgumentException("not a valid value for " + key);
            }
            changes.put(key, value);
        }
        for (Map.Entry<String, String> c : changes.entrySet()) {
            jdbc.sql("""
                    INSERT INTO app_setting (key, value, updated_by, updated_at) VALUES (?, ?, ?, now())
                    ON CONFLICT (key) DO UPDATE
                    SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = now()""")
                    .param(c.getKey()).param(c.getValue()).param(by).update();
            log.info("model_setting_change key={} before={} after={} by={}", c.getKey(), valueOf(now, c.getKey()),
                    c.getValue(), by);
        }
        refresh();
        return List.copyOf(changes.keySet());
    }

    private static boolean same(String key, String before, String value) {
        if (key.startsWith("price.")) {
            try {
                return new BigDecimal(before).compareTo(new BigDecimal(value)) == 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return before.equals(value);
    }
}
