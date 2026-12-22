package com.zer0.log;

import com.google.gson.Gson;
import com.zer0.agent.Zer0Agent;
import com.zer0.agent.Zer0Agent.Exchange;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Threads Zer0 replied in and every turn (question, reply, tools, cost): the team's prompts are logged here. */
@Repository
public class ConversationLog {

    private static final Gson GSON = new Gson();

    /** A logged turn, for feedback. */
    public record Turn(long id, long conversationId, List<Zer0Agent.AgentInteraction> interactions, String question,
            String reply) {}

    /** One tool call of a logged turn; {@code agent} is the part of the name before "__", or null. */
    public record LoggedTool(String agent, String name, boolean error, long durationMs) {}

    /** One person's 👍/👎 on a turn. */
    public record Rating(String userId, String rating, String time) {}

    /** A turn as the owner sees it at /admin/turns. */
    public record LoggedTurn(long id, String time, String askerSlackId, String channelKind, String question,
            String reply, boolean replyTruncated, String outcome, List<LoggedTool> tools, long inputTokens,
            long outputTokens, BigDecimal costUsd, BigDecimal agentCostUsd, long durationMs, String error,
            List<Rating> ratings) {}

    /** 👍 and 👎 counts. */
    public record Counts(long up, long down) {}

    /** Ratings given in a period: all of them, and per agent called in the rated turn. */
    public record FeedbackSummary(long up, long down, Map<String, Counts> byAgent) {}

    /** The {@code byAgent} key for rated turns that called no agent. */
    public static final String NO_AGENT = "(no agent)";

    private record StoredTool(String tool, boolean error, long durationMs) {}

    private final JdbcClient jdbc;

    public ConversationLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long conversation(String channelId, String threadTs, boolean dm, Boolean channelPrivate) {
        return jdbc.sql("""
                        INSERT INTO conversation (channel_id, thread_ts, is_dm, channel_private)
                        VALUES (:c, :t, :dm, :p)
                        ON CONFLICT (channel_id, thread_ts) DO UPDATE SET
                            channel_private = coalesce(EXCLUDED.channel_private, conversation.channel_private)
                        RETURNING id
                        """)
                .param("c", channelId).param("t", threadTs).param("dm", dm)
                .param("p", channelPrivate, java.sql.Types.BOOLEAN)
                .query(Long.class).single();
    }

    /** The thread's earlier replied turns, oldest first, at most {@code limit}. */
    public List<Exchange> history(long conversationId, int limit) {
        List<Exchange> newestFirst = jdbc.sql("""
                        SELECT question, reply FROM turn
                        WHERE conversation_id = :c AND outcome = 'REPLIED'
                        ORDER BY id DESC LIMIT :limit
                        """)
                .param("c", conversationId).param("limit", limit)
                .query((rs, n) -> new Exchange(rs.getString("question"), rs.getString("reply")))
                .list();
        List<Exchange> out = new ArrayList<>(newestFirst);
        Collections.reverse(out);
        return out;
    }

    public long insert(long conversationId, String slackUserId, String question, Zer0Agent.Reply reply) {
        return jdbc.sql("""
                        INSERT INTO turn (conversation_id, slack_user_id, question, reply, outcome, tool_calls,
                                          agent_interactions, input_tokens, output_tokens, cost_usd, agent_cost_usd,
                                          duration_ms, error)
                        VALUES (:c, :u, :q, :r, :o, CAST(:tools AS jsonb), CAST(:ai AS jsonb), :in, :out, :cost,
                                :agentCost, :ms, :err)
                        RETURNING id
                        """)
                .param("c", conversationId).param("u", slackUserId).param("q", question)
                .param("r", reply.text()).param("o", reply.outcome().name())
                .param("tools", GSON.toJson(reply.tools())).param("ai", GSON.toJson(reply.interactions()))
                .param("in", reply.inputTokens()).param("out", reply.outputTokens())
                .param("cost", reply.costUsd()).param("agentCost", reply.agentCostUsd())
                .param("ms", 0L).param("err", reply.error())
                .query(Long.class).single();
    }

    /** A question Zer0 did not send to the model (over budget, no model): logged all the same. */
    public long insertRefused(long conversationId, String slackUserId, String question, String reason) {
        return jdbc.sql("""
                        INSERT INTO turn (conversation_id, slack_user_id, question, reply, outcome, error)
                        VALUES (:c, :u, :q, :r, 'REFUSED', :r) RETURNING id
                        """)
                .param("c", conversationId).param("u", slackUserId).param("q", question).param("r", reason)
                .query(Long.class).single();
    }

    public void setReplyTs(long turnId, String ts) {
        jdbc.sql("UPDATE turn SET reply_ts = :ts WHERE id = :id").param("ts", ts).param("id", turnId).update();
    }

    public void setDuration(long turnId, long ms) {
        jdbc.sql("UPDATE turn SET duration_ms = :ms WHERE id = :id").param("ms", ms).param("id", turnId).update();
    }

    public Optional<Turn> turn(long turnId) {
        return jdbc.sql("SELECT id, conversation_id, agent_interactions::text AS ai FROM turn WHERE id = :id")
                .param("id", turnId)
                .query((rs, n) -> new Turn(rs.getLong("id"), rs.getLong("conversation_id"),
                        List.of(GSON.fromJson(rs.getString("ai"), Zer0Agent.AgentInteraction[].class)), null, null))
                .optional();
    }

    /** Records (or changes) one person's rating of a reply. Returns false when the turn does not exist. */
    public boolean feedback(long turnId, String slackUserId, String rating) {
        return jdbc.sql("""
                        INSERT INTO feedback (turn_id, slack_user_id, rating)
                        SELECT :t, :u, :r WHERE EXISTS (SELECT 1 FROM turn WHERE id = :t)
                        ON CONFLICT (turn_id, slack_user_id) DO UPDATE SET rating = EXCLUDED.rating, created_at = now()
                        """)
                .param("t", turnId).param("u", slackUserId).param("r", rating).update() == 1;
    }

    /** The thread's newest replied turn that an agent logged an interaction for, or empty. */
    public Optional<Turn> latestAgentTurn(String channelId, String threadTs) {
        return jdbc.sql("""
                        SELECT t.id, t.conversation_id, t.agent_interactions::text AS ai, t.question, t.reply
                        FROM turn t JOIN conversation c ON c.id = t.conversation_id
                        WHERE c.channel_id = :c AND c.thread_ts = :t AND t.outcome = 'REPLIED'
                          AND jsonb_array_length(t.agent_interactions) > 0
                        ORDER BY t.id DESC LIMIT 1
                        """)
                .param("c", channelId).param("t", threadTs)
                .query((rs, n) -> new Turn(rs.getLong("id"), rs.getLong("conversation_id"),
                        List.of(GSON.fromJson(rs.getString("ai"), Zer0Agent.AgentInteraction[].class)),
                        rs.getString("question"), rs.getString("reply")))
                .optional();
    }

    /** Adds model cost (e.g. the correction classifier's) to a turn, so the monthly budget sees it. */
    public void addCost(long turnId, long inputTokens, long outputTokens, BigDecimal costUsd) {
        jdbc.sql("""
                        UPDATE turn SET input_tokens = input_tokens + :i, output_tokens = output_tokens + :o,
                                        cost_usd = cost_usd + :c WHERE id = :id
                        """)
                .param("i", inputTokens).param("o", outputTokens).param("c", costUsd).param("id", turnId).update();
    }

    /** A message that was a correction of an earlier answer: logged as its own turn, carrying the classifier's cost. */
    public long insertCorrection(long conversationId, String slackUserId, String text, String ack, long inputTokens,
            long outputTokens, BigDecimal costUsd) {
        return jdbc.sql("""
                        INSERT INTO turn (conversation_id, slack_user_id, question, reply, outcome, input_tokens,
                                          output_tokens, cost_usd)
                        VALUES (:c, :u, :q, :r, 'CORRECTION', :i, :o, :cost) RETURNING id
                        """)
                .param("c", conversationId).param("u", slackUserId).param("q", text).param("r", ack)
                .param("i", inputTokens).param("o", outputTokens).param("cost", costUsd)
                .query(Long.class).single();
    }

    /** Decision outcomes that end without an answer (spec/slack-teammate.md › "When Zer0 replies"). */
    public static final java.util.Set<String> DECISIONS = java.util.Set.of("SILENT", "EYES", "QUIET", "OFF");

    /**
     * A message in Zer0's reach that it did not answer (silent, 👀, quiet/unquiet, Off): logged as a turn with the
     * judgement's tokens and cost, so the owner can audit manners and the monthly budget counts the judgement.
     */
    public long insertDecision(long conversationId, String slackUserId, String text, String outcome, long inputTokens,
            long outputTokens, BigDecimal costUsd) {
        if (outcome == null || !DECISIONS.contains(outcome)) {
            throw new IllegalArgumentException("outcome must be one of SILENT, EYES, QUIET, OFF");
        }
        return jdbc.sql("""
                        INSERT INTO turn (conversation_id, slack_user_id, question, outcome, input_tokens,
                                          output_tokens, cost_usd)
                        VALUES (:c, :u, :q, :o, :i, :out, :cost) RETURNING id
                        """)
                .param("c", conversationId).param("u", slackUserId).param("q", text == null ? "" : text)
                .param("o", outcome).param("i", inputTokens).param("out", outputTokens)
                .param("cost", costUsd == null ? BigDecimal.ZERO : costUsd)
                .query(Long.class).single();
    }

    /** The outcome of an unasked thread reply (Phase 9; {@code ProactiveReplies.TURN_OUTCOME}). */
    public static final String PROACTIVE = "PROACTIVE";

    /**
     * An unasked reply Zer0 posted in a thread (spec/slack-teammate.md › "Proactive input (Phase 9)"): the person's
     * message as the question, Zer0's reply and where it was posted ({@code reply_ts}), the read-only look-up's tool
     * calls for the audit. Cost and tokens are 0: the model spend is in {@code background_spend}, so it never counts
     * against the monthly answering budget. The proactive limits count these rows.
     */
    public long insertProactive(long conversationId, String slackUserId, String text, String reply, String replyTs,
            List<Zer0Agent.ToolUse> tools) {
        if (reply == null || reply.isBlank()) {
            throw new IllegalArgumentException("a proactive turn needs its reply");
        }
        return jdbc.sql("""
                        INSERT INTO turn (conversation_id, slack_user_id, question, reply, outcome, tool_calls,
                                          reply_ts, input_tokens, output_tokens, cost_usd)
                        VALUES (:c, :u, :q, :r, :o, CAST(:tools AS jsonb), :ts, 0, 0, 0) RETURNING id
                        """)
                .param("c", conversationId).param("u", slackUserId).param("q", text == null ? "" : text)
                .param("r", reply).param("o", PROACTIVE).param("tools", GSON.toJson(tools == null ? List.of() : tools))
                .param("ts", replyTs)
                .query(Long.class).single();
    }

    /**
     * A notification Zer0 delivered by DM, kept as a REPLIED turn of that DM so the agent sees it (history and DM
     * brief) when the person answers it ("approve it"). No user asked: {@code slack_user_id} is null and the question
     * says Zer0 started it; cost and tokens are 0.
     */
    public long insertNotification(long conversationId, String question, String reply, String replyTs) {
        return jdbc.sql("""
                        INSERT INTO turn (conversation_id, slack_user_id, question, reply, outcome, reply_ts)
                        VALUES (:c, NULL, :q, :r, 'REPLIED', :ts) RETURNING id
                        """)
                .param("c", conversationId).param("q", question).param("r", reply).param("ts", replyTs)
                .query(Long.class).single();
    }

    /** Who asked the question of the thread's newest replied turn, or empty when Zer0 has not answered there. */
    public Optional<String> lastReplyAsker(String channelId, String threadTs) {
        return jdbc.sql("""
                        SELECT t.slack_user_id FROM turn t JOIN conversation c ON c.id = t.conversation_id
                        WHERE c.channel_id = :c AND c.thread_ts = :t AND t.outcome = 'REPLIED'
                          AND t.slack_user_id IS NOT NULL
                        ORDER BY t.id DESC LIMIT 1
                        """)
                .param("c", channelId).param("t", threadTs)
                .query(String.class).optional();
    }

    /**
     * Recent turns, newest first. {@code rating} is "up", "down", "none" (no rating yet) or null for all;
     * {@code since} may be null. Replies longer than {@code maxReplyChars} are cut.
     */
    public List<LoggedTurn> recentTurns(int limit, String rating, OffsetDateTime since, int maxReplyChars) {
        String where = "WHERE true";
        if (since != null) {
            where += " AND t.created_at >= :since";
        }
        if ("none".equals(rating)) {
            where += " AND NOT EXISTS (SELECT 1 FROM feedback f WHERE f.turn_id = t.id)";
        } else if (rating != null) {
            where += " AND EXISTS (SELECT 1 FROM feedback f WHERE f.turn_id = t.id AND f.rating = :rating)";
        }
        JdbcClient.StatementSpec sql = jdbc.sql("""
                        SELECT t.id, t.created_at, t.slack_user_id, c.is_dm, c.channel_private, t.question,
                               left(t.reply, :max) AS reply, coalesce(char_length(t.reply) > :max, false) AS truncated,
                               t.outcome, t.tool_calls::text AS tools, t.input_tokens, t.output_tokens, t.cost_usd,
                               t.agent_cost_usd, t.duration_ms, t.error,
                               (SELECT coalesce(json_agg(json_build_object('userId', f.slack_user_id, 'rating',
                                           f.rating, 'time', f.created_at) ORDER BY f.created_at, f.slack_user_id),
                                       '[]')::text
                                FROM feedback f WHERE f.turn_id = t.id) AS ratings
                        FROM turn t JOIN conversation c ON c.id = t.conversation_id
                        """ + where + " ORDER BY t.id DESC LIMIT :limit")
                .param("max", maxReplyChars).param("limit", limit);
        if (since != null) {
            sql = sql.param("since", since);
        }
        if (rating != null && !"none".equals(rating)) {
            sql = sql.param("rating", rating);
        }
        return sql.query((rs, n) -> {
            Boolean priv = (Boolean) rs.getObject("channel_private");
            String kind = rs.getBoolean("is_dm") ? "dm" : priv == null ? "unknown" : priv ? "private" : "public";
            List<LoggedTool> tools = new ArrayList<>();
            for (StoredTool t : GSON.fromJson(rs.getString("tools"), StoredTool[].class)) {
                String name = t.tool() == null ? "" : t.tool();
                int sep = name.indexOf("__");
                tools.add(new LoggedTool(sep > 0 ? name.substring(0, sep) : null, name, t.error(), t.durationMs()));
            }
            return new LoggedTurn(rs.getLong("id"), rs.getObject("created_at", OffsetDateTime.class).toInstant().toString(),
                    rs.getString("slack_user_id"), kind, rs.getString("question"), rs.getString("reply"),
                    rs.getBoolean("truncated"), rs.getString("outcome"), tools, rs.getLong("input_tokens"),
                    rs.getLong("output_tokens"), rs.getBigDecimal("cost_usd"), rs.getBigDecimal("agent_cost_usd"),
                    rs.getLong("duration_ms"), rs.getString("error"),
                    List.of(GSON.fromJson(rs.getString("ratings"), Rating[].class)));
        }).list();
    }

    /** 👍/👎 given in the last {@code days} days: overall and per agent called in the rated turn. */
    public FeedbackSummary feedbackSummary(int days) {
        OffsetDateTime from = OffsetDateTime.now(ZoneOffset.UTC).minusDays(days);
        long[] total = new long[2];
        jdbc.sql("SELECT rating, count(*) AS n FROM feedback WHERE created_at >= :from GROUP BY rating")
                .param("from", from)
                .query(rs -> {
                    total["up".equals(rs.getString("rating")) ? 0 : 1] = rs.getLong("n");
                });
        Map<String, long[]> agents = new TreeMap<>();
        jdbc.sql("""
                        SELECT a.agent, f.rating, count(*) AS n
                        FROM feedback f JOIN turn t ON t.id = f.turn_id
                        CROSS JOIN LATERAL (
                            SELECT DISTINCT split_part(e ->> 'tool', '__', 1) AS agent
                            FROM jsonb_array_elements(t.tool_calls) e WHERE strpos(e ->> 'tool', '__') > 1
                            UNION ALL
                            SELECT :none WHERE NOT EXISTS (
                                SELECT 1 FROM jsonb_array_elements(t.tool_calls) e WHERE strpos(e ->> 'tool', '__') > 1)
                        ) a
                        WHERE f.created_at >= :from
                        GROUP BY a.agent, f.rating
                        """)
                .param("from", from).param("none", NO_AGENT)
                .query(rs -> {
                    agents.computeIfAbsent(rs.getString("agent"), k -> new long[2])[
                            "up".equals(rs.getString("rating")) ? 0 : 1] = rs.getLong("n");
                });
        Map<String, Counts> byAgent = new LinkedHashMap<>();
        agents.forEach((agent, n) -> byAgent.put(agent, new Counts(n[0], n[1])));
        return new FeedbackSummary(total[0], total[1], byAgent);
    }

    /** Zer0's own model spend this calendar month (UTC), in USD. */
    public BigDecimal spentThisMonth() {
        return jdbc.sql("SELECT coalesce(sum(cost_usd), 0) FROM turn WHERE created_at >= :start")
                .param("start", LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1).atStartOfDay().atOffset(ZoneOffset.UTC))
                .query(BigDecimal.class).single();
    }

    public boolean exists(String channelId, String threadTs) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM conversation WHERE channel_id = :c AND thread_ts = :t)")
                .param("c", channelId).param("t", threadTs).query(Boolean.class).single();
    }
}
