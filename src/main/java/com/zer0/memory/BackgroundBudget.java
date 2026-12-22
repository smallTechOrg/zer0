package com.zer0.memory;

import com.zer0.config.Zer0Properties;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The background budget (spec/slack-teammate.md › "Budgets"): background model work (briefs; from Phase 9 proactive
 * checks and roundups) has its own monthly cap, ZER0_BACKGROUND_BUDGET_USD (default 50), summed from
 * {@code background_spend} for the current UTC month. Once reached, {@link #canSpend()} is false until the next
 * month; answers are not affected (they keep the answering cap on {@code turn.cost_usd}). A cap of 0 or less means no
 * background work at all.
 */
@Component
public class BackgroundBudget {

    public static final String BRIEF = "brief";
    public static final String PROACTIVE = "proactive";
    public static final String ROUNDUP = "roundup";
    static final Set<String> KINDS = Set.of(BRIEF, PROACTIVE, ROUNDUP);

    private final JdbcClient jdbc;
    private final BigDecimal cap;
    private final Clock clock;

    @Autowired
    public BackgroundBudget(JdbcClient jdbc, Zer0Properties props) {
        this(jdbc, props.memory().backgroundBudget(), Clock.systemUTC());
    }

    public BackgroundBudget(JdbcClient jdbc, BigDecimal cap, Clock clock) {
        this.jdbc = jdbc;
        this.cap = cap == null ? Zer0Properties.Memory.DEFAULT_BACKGROUND_BUDGET_USD : cap;
        this.clock = clock;
    }

    /** The monthly cap in USD. */
    public BigDecimal cap() {
        return cap;
    }

    /** True while this month's background spend is below the cap (never when the cap is 0 or less). */
    public boolean canSpend() {
        return cap.signum() > 0 && spentThisMonth().compareTo(cap) < 0;
    }

    /** Background spend in USD since the first of this month, 00:00 UTC. */
    public BigDecimal spentThisMonth() {
        return jdbc.sql("SELECT coalesce(sum(cost_usd), 0) FROM background_spend WHERE created_at >= ?")
                .param(monthStart()).query(BigDecimal.class).single();
    }

    /** Records one background model call. {@code kind} is brief, proactive or roundup; a null cost counts as 0. */
    public void record(String kind, String channelId, String model, long inputTokens, long outputTokens,
            BigDecimal costUsd) {
        if (!KINDS.contains(kind)) {
            throw new IllegalArgumentException("unknown background kind: " + kind);
        }
        jdbc.sql("""
                INSERT INTO background_spend (kind, channel_id, model, input_tokens, output_tokens, cost_usd, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""")
                .param(kind).param(channelId).param(model).param(Math.max(0, inputTokens))
                .param(Math.max(0, outputTokens)).param(costUsd == null ? BigDecimal.ZERO : costUsd.max(BigDecimal.ZERO))
                .param(OffsetDateTime.now(clock)).update();
    }

    private OffsetDateTime monthStart() {
        return LocalDate.now(clock.withZone(ZoneOffset.UTC)).withDayOfMonth(1).atStartOfDay().atOffset(ZoneOffset.UTC);
    }
}
