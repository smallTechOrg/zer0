package com.zer0.slack;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Where Zer0 started a piece of work for a person (spec/identity.md, "Agent notifications"): the Slack channel and
 * thread of the conversation in which one of the agent's start tools ran, keyed by the id the tool returned. Only Zer0
 * writes these rows, from its own conversation; a notification may use one only when its recipient is that asker.
 */
@Component
public class AgentOrigins {

    private static final Logger log = LoggerFactory.getLogger(AgentOrigins.class);
    static final String REF_PATTERN = "[\\x21-\\x7e]{1,100}";
    private static final Pattern REF = Pattern.compile(REF_PATTERN);

    /** The tools that start work, and the field of their structured result that holds its id (code0 R4-B). */
    private static final Map<String, String> START_TOOLS = Map.of(
            "code0:start_repo_change", "change_id",
            "code0:start_build", "build_id");

    /** One recorded origin. {@code threadTs} is "" for a top-level DM. */
    public record Origin(String agent, String ref, String tenant, String slackTeam, String channelId, String threadTs,
            String slackUserId) {}

    private final JdbcClient jdbc;

    public AgentOrigins(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** True when {@code ref} is a usable reference: 1-100 printable ASCII characters without spaces. */
    public static boolean validRef(String ref) {
        return ref != null && REF.matcher(ref).matches();
    }

    /**
     * The id of the work a start tool began, from its structured result ({@code change_id} of start_repo_change,
     * {@code build_id} of start_build), or null for any other tool or a result without a usable id.
     */
    public static String startedRef(String server, String tool, JsonObject structured) {
        String field = START_TOOLS.get(server + ":" + tool);
        if (field == null || structured == null) {
            return null;
        }
        JsonElement e = structured.get(field);
        String ref = e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
        return validRef(ref) ? ref : null;
    }

    /** Remembers (replacing an earlier one of the same work) and drops origins older than 30 days. Never throws. */
    public void record(Origin o) {
        try {
            jdbc.sql("DELETE FROM agent_origin WHERE created_at < now() - interval '30 days'").update();
            jdbc.sql("""
                    INSERT INTO agent_origin (agent, ref, tenant, slack_team, channel_id, thread_ts, slack_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (agent, ref, tenant) DO UPDATE SET slack_team = EXCLUDED.slack_team,
                        channel_id = EXCLUDED.channel_id, thread_ts = EXCLUDED.thread_ts,
                        slack_user_id = EXCLUDED.slack_user_id, created_at = now()""")
                    .param(o.agent()).param(o.ref()).param(o.tenant()).param(o.slackTeam()).param(o.channelId())
                    .param(o.threadTs() == null ? "" : o.threadTs()).param(o.slackUserId()).update();
            log.info("Origin recorded: agent={} tenant={} channel={} thread={}", o.agent(), o.tenant(), o.channelId(),
                    o.threadTs());
        } catch (RuntimeException e) {
            log.warn("Origin not recorded: agent={} tenant={} error={}", o.agent(), o.tenant(), e.toString());
        }
    }

    public Optional<Origin> find(String agent, String ref, String tenant) {
        return jdbc.sql("""
                SELECT agent, ref, tenant, slack_team, channel_id, thread_ts, slack_user_id FROM agent_origin
                WHERE agent = ? AND ref = ? AND tenant = ? AND created_at > now() - interval '30 days'""")
                .param(agent).param(ref).param(tenant)
                .query((rs, i) -> new Origin(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7)))
                .optional();
    }
}
