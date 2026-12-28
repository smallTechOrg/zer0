package com.zer0.slack;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The action a notification's button runs ({@code agent_notify_action}, V18): stored by Zer0 when it delivers the
 * notification, claimed atomically by the first click so it runs once, and re-opened when the agent refused it.
 */
@Component
public class NotifyActions {

    public record Row(long id, String agent, String tenant, String recipientSub, String mentionUser, String tool,
            JsonObject args, String status) {}

    private final JdbcClient jdbc;

    public NotifyActions(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long create(String agent, String tenant, String recipientSub, String mentionUser, String tool,
            JsonObject args) {
        return jdbc.sql("""
                INSERT INTO agent_notify_action (agent, tenant, recipient_sub, mention_user, tool, args)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb)) RETURNING id""")
                .param(agent).param(tenant).param(recipientSub).param(mentionUser).param(tool).param(args.toString())
                .query(Long.class).single();
    }

    public Optional<Row> find(long id) {
        return jdbc.sql("""
                SELECT id, agent, tenant, recipient_sub, mention_user, tool, args::text, status FROM agent_notify_action
                WHERE id = ?""").param(id)
                .query((rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), JsonParser.parseString(rs.getString(7)).getAsJsonObject(),
                        rs.getString(8)))
                .optional();
    }

    /** PENDING to RUNNING for {@code user}; false when another click already took it (or it is done). */
    public boolean claim(long id, String user) {
        return jdbc.sql("UPDATE agent_notify_action SET status = 'RUNNING', decided_by = ? WHERE id = ? "
                + "AND status = 'PENDING'").param(user).param(id).update() == 1;
    }

    /** The agent refused or could not be reached: the button works again. */
    public void reopen(long id) {
        jdbc.sql("UPDATE agent_notify_action SET status = 'PENDING', decided_by = NULL WHERE id = ? AND status = 'RUNNING'")
                .param(id).update();
    }

    public void done(long id) {
        jdbc.sql("UPDATE agent_notify_action SET status = 'DONE' WHERE id = ?").param(id).update();
    }

    public void delete(long id) {
        jdbc.sql("DELETE FROM agent_notify_action WHERE id = ?").param(id).update();
    }

    public void prune() {
        jdbc.sql("DELETE FROM agent_notify_action WHERE created_at < now() - interval '30 days'").update();
    }
}
