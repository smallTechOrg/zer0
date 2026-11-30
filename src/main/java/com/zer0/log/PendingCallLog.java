package com.zer0.log;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.Zer0Agent.Proposal;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Actions waiting for (or past) a person's Confirm click. Claiming is one atomic UPDATE, so a call runs once. */
@Repository
public class PendingCallLog {

    public static final String EXPIRY = "1 hour";

    public record Pending(long id, long turnId, String requestedBy, String server, String tool, JsonObject arguments,
            String summary, String status) {}

    private final JdbcClient jdbc;

    public PendingCallLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(long turnId, String requestedBy, Proposal p) {
        return jdbc.sql("""
                        INSERT INTO pending_call (turn_id, requested_by, server, tool, arguments, summary)
                        VALUES (:t, :u, :s, :tool, CAST(:args AS jsonb), :sum) RETURNING id
                        """)
                .param("t", turnId).param("u", requestedBy).param("s", p.server()).param("tool", p.tool())
                .param("args", p.arguments().toString()).param("sum", p.summary())
                .query(Long.class).single();
    }

    public Optional<Pending> find(long id) {
        return jdbc.sql("""
                        SELECT id, turn_id, requested_by, server, tool, arguments::text AS args, summary, status
                        FROM pending_call WHERE id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> new Pending(rs.getLong("id"), rs.getLong("turn_id"), rs.getString("requested_by"),
                        rs.getString("server"), rs.getString("tool"),
                        JsonParser.parseString(rs.getString("args")).getAsJsonObject(), rs.getString("summary"),
                        rs.getString("status")))
                .optional();
    }

    /** Moves a PENDING, not yet expired call to {@code to} (RUNNING or CANCELLED). True for exactly one caller. */
    public boolean claim(long id, String to) {
        return jdbc.sql("""
                        UPDATE pending_call SET status = :to, decided_at = now()
                        WHERE id = :id AND status = 'PENDING' AND created_at > now() - CAST(:expiry AS interval)
                        RETURNING id
                        """)
                .param("id", id).param("to", to).param("expiry", EXPIRY).query(Long.class).optional().isPresent();
    }

    /** Marks a call that waited too long. True when this call did it. */
    public boolean expire(long id) {
        return jdbc.sql("""
                        UPDATE pending_call SET status = 'EXPIRED', decided_at = now()
                        WHERE id = :id AND status = 'PENDING' AND created_at <= now() - CAST(:expiry AS interval)
                        """)
                .param("id", id).param("expiry", EXPIRY).update() == 1;
    }

    public void finish(long id, boolean ok, String resultUrl, String error) {
        jdbc.sql("UPDATE pending_call SET status = :s, result_url = :u, error = :e WHERE id = :id")
                .param("s", ok ? "DONE" : "FAILED").param("u", resultUrl).param("e", error).param("id", id).update();
    }
}
