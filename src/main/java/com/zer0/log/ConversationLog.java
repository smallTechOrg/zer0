package com.zer0.log;

import com.google.gson.Gson;
import com.zer0.agent.Zer0Agent;
import com.zer0.agent.Zer0Agent.Exchange;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Threads Zer0 replied in and every turn (question, reply, tools, cost): the team's prompts are logged here. */
@Repository
public class ConversationLog {

    private static final Gson GSON = new Gson();

    /** A logged turn, for feedback. */
    public record Turn(long id, long conversationId, List<Zer0Agent.AgentInteraction> interactions, String question,
            String reply) {}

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
