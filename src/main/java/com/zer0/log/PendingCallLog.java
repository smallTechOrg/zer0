package com.zer0.log;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.Zer0Agent.Proposal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Actions waiting for (or past) a teammate's Confirm click. The proposals of one answer form one batch: every row of
 * one {@code turn_id}, in {@code position} order. Claiming is one atomic UPDATE, so a call runs once.
 */
@Repository
public class PendingCallLog {

    public static final String EXPIRY = "1 hour";

    public record Pending(long id, long turnId, String requestedBy, String server, String tool, JsonObject arguments,
            String summary, String status, String decidedBy, Integer position) {}

    /** Where a batch's card is: the reply message of its turn ({@code replyTs} may be null) and the turn's text. */
    public record Card(String channelId, String replyTs, String reply) {}

    private static final String COLUMNS = """
            id, turn_id, requested_by, server, tool, arguments::text AS args, summary, status, decided_by, position
            """;

    private final JdbcClient jdbc;

    public PendingCallLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** A proposal of the batch of {@code turnId}, at {@code position} (0-based) in it. */
    public long insert(long turnId, String requestedBy, Proposal p, int position) {
        return jdbc.sql("""
                        INSERT INTO pending_call (turn_id, requested_by, server, tool, arguments, summary, position)
                        VALUES (:t, :u, :s, :tool, CAST(:args AS jsonb), :sum, :pos) RETURNING id
                        """)
                .param("t", turnId).param("u", requestedBy).param("s", p.server()).param("tool", p.tool())
                .param("args", p.arguments().toString()).param("sum", p.summary()).param("pos", position)
                .query(Long.class).single();
    }

    public Optional<Pending> find(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM pending_call WHERE id = :id")
                .param("id", id).query(PendingCallLog::row).optional();
    }

    /** Every call of the batch of {@code turnId}, whatever its status, in batch order. */
    public List<Pending> batch(long turnId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM pending_call WHERE turn_id = :t ORDER BY position NULLS LAST, id")
                .param("t", turnId).query(PendingCallLog::row).list();
    }

    /**
     * Claims every PENDING, not yet expired call of the batch for {@code user}: RUNNING, {@code decided_by} set. The
     * rows are locked in batch order first, so of two clicks at once exactly one gets them; the other gets nothing.
     * Returns the claimed calls in batch order (empty: nothing left to claim).
     */
    public List<Pending> claimBatch(long turnId, String user) {
        return claimBatch(turnId, user, "RUNNING");
    }

    /** As {@link #claimBatch(long, String)}, moving the calls to {@code to} (RUNNING or CANCELLED). */
    public List<Pending> claimBatch(long turnId, String user, String to) {
        return jdbc.sql("""
                        WITH batch AS (
                            SELECT id FROM pending_call
                            WHERE turn_id = :t AND status = 'PENDING' AND created_at > now() - CAST(:expiry AS interval)
                            ORDER BY position NULLS LAST, id
                            FOR UPDATE
                        ), claimed AS (
                            UPDATE pending_call p SET status = :to, decided_by = :u, decided_at = now()
                            FROM batch WHERE p.id = batch.id AND p.status = 'PENDING'
                            RETURNING p.id, p.turn_id, p.requested_by, p.server, p.tool, p.arguments::text AS args,
                                      p.summary, p.status, p.decided_by, p.position
                        )
                        SELECT * FROM claimed ORDER BY position NULLS LAST, id
                        """)
                .param("t", turnId).param("u", user).param("to", to).param("expiry", EXPIRY)
                .query(PendingCallLog::row).list();
    }

    /** Moves one PENDING, not yet expired call to {@code to} for {@code user} (a button of a card from before V9). */
    public boolean claim(long id, String user, String to) {
        return jdbc.sql("""
                        UPDATE pending_call SET status = :to, decided_by = :u, decided_at = now()
                        WHERE id = :id AND status = 'PENDING' AND created_at > now() - CAST(:expiry AS interval)
                        RETURNING id
                        """)
                .param("id", id).param("u", user).param("to", to).param("expiry", EXPIRY)
                .query(Long.class).optional().isPresent();
    }

    /** Marks a call that waited too long. True when this call did it. */
    public boolean expire(long id) {
        return jdbc.sql("""
                        UPDATE pending_call SET status = 'EXPIRED', decided_at = now()
                        WHERE id = :id AND status = 'PENDING' AND created_at <= now() - CAST(:expiry AS interval)
                        """)
                .param("id", id).param("expiry", EXPIRY).update() == 1;
    }

    /** Marks the batch's calls that waited too long. Returns how many this call marked. */
    public int expireBatch(long turnId) {
        return jdbc.sql("""
                        UPDATE pending_call SET status = 'EXPIRED', decided_at = now()
                        WHERE turn_id = :t AND status = 'PENDING' AND created_at <= now() - CAST(:expiry AS interval)
                        """)
                .param("t", turnId).param("expiry", EXPIRY).update();
    }

    public void finish(long id, boolean ok, String resultUrl, String error) {
        jdbc.sql("UPDATE pending_call SET status = :s, result_url = :u, error = :e WHERE id = :id")
                .param("s", ok ? "DONE" : "FAILED").param("u", resultUrl).param("e", error).param("id", id).update();
    }

    /** The card of a batch: the channel and reply message of its turn. */
    public Optional<Card> card(long turnId) {
        return jdbc.sql("""
                        SELECT c.channel_id, t.reply_ts, t.reply FROM turn t JOIN conversation c ON c.id = t.conversation_id
                        WHERE t.id = :t
                        """)
                .param("t", turnId)
                .query((rs, n) -> new Card(rs.getString("channel_id"), rs.getString("reply_ts"), rs.getString("reply")))
                .optional();
    }

    private static Pending row(ResultSet rs, int n) throws SQLException {
        int position = rs.getInt("position");
        return new Pending(rs.getLong("id"), rs.getLong("turn_id"), rs.getString("requested_by"),
                rs.getString("server"), rs.getString("tool"),
                JsonParser.parseString(rs.getString("args")).getAsJsonObject(), rs.getString("summary"),
                rs.getString("status"), rs.getString("decided_by"), rs.wasNull() ? null : position);
    }
}
