package com.zer0.slack;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Per-channel manners (V8 {@code channel_setting}, {@code quiet_thread}): the channel's mode (on / quiet / off), quiet
 * threads, and whether Zer0 has introduced itself. A channel without a row is "on". Every mode change writes one line
 * {@code channel_mode_change channel=.. before=.. after=.. by=..}.
 */
@Component
public class ChannelSettings {

    private static final Logger log = LoggerFactory.getLogger(ChannelSettings.class);

    public static final String ON = "on";
    public static final String QUIET = "quiet";
    public static final String OFF = "off";
    public static final Set<String> MODES = Set.of(ON, QUIET, OFF);

    /** A channel as the admin page shows it. {@code setBy} / {@code setAt} are null until someone changed the mode. */
    public record Channel(String id, String name, String mode, String setBy, OffsetDateTime setAt) {}

    private final JdbcClient jdbc;

    public ChannelSettings(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The channel's mode: "on" when there is no row. */
    public String mode(String channelId) {
        if (channelId == null) {
            return ON;
        }
        return jdbc.sql("SELECT mode FROM channel_setting WHERE channel_id = ?").param(channelId).query(String.class)
                .optional().orElse(ON);
    }

    /** Records that Zer0 heard from (or joined) the channel: creates the row if missing, keeps the name current. */
    public void touch(String channelId, String teamId, String name) {
        if (channelId == null || channelId.isBlank()) {
            return;
        }
        jdbc.sql("""
                INSERT INTO channel_setting (channel_id, team_id, name) VALUES (?, ?, ?)
                ON CONFLICT (channel_id) DO UPDATE
                SET team_id = COALESCE(EXCLUDED.team_id, channel_setting.team_id),
                    name = COALESCE(EXCLUDED.name, channel_setting.name)""")
                .param(channelId).param(blankToNull(teamId)).param(blankToNull(name)).update();
    }

    /**
     * Sets the channel's mode ("on", "quiet" or "off"); {@code setBy} is a Slack user id or {@code zer0:<user id>}.
     * Creates the row if missing.
     *
     * @throws IllegalArgumentException for any other mode
     */
    @Transactional
    public void setMode(String channelId, String mode, String setBy) {
        if (channelId == null || channelId.isBlank() || mode == null || !MODES.contains(mode)) {
            throw new IllegalArgumentException("mode must be one of on, quiet, off");
        }
        String before = jdbc.sql("SELECT mode FROM channel_setting WHERE channel_id = ? FOR UPDATE").param(channelId)
                .query(String.class).optional().orElse("none");
        jdbc.sql("""
                INSERT INTO channel_setting (channel_id, mode, mode_set_by, mode_set_at) VALUES (?, ?, ?, now())
                ON CONFLICT (channel_id) DO UPDATE
                SET mode = EXCLUDED.mode, mode_set_by = EXCLUDED.mode_set_by, mode_set_at = EXCLUDED.mode_set_at""")
                .param(channelId).param(mode).param(setBy).update();
        log.info("channel_mode_change channel={} before={} after={} by={}", channelId, before, mode, setBy);
    }

    /** True when someone asked Zer0 to stay quiet in this thread. */
    public boolean threadQuiet(String channelId, String threadTs) {
        if (channelId == null || threadTs == null) {
            return false;
        }
        return jdbc.sql("SELECT count(*) FROM quiet_thread WHERE channel_id = ? AND thread_ts = ?").param(channelId)
                .param(threadTs).query(Long.class).single() > 0;
    }

    /** Quiets (adds the row) or unquiets (deletes it) a thread. */
    public void setThreadQuiet(String channelId, String threadTs, boolean quiet, String setBy) {
        if (channelId == null || threadTs == null) {
            return;
        }
        if (quiet) {
            jdbc.sql("""
                    INSERT INTO quiet_thread (channel_id, thread_ts, set_by) VALUES (?, ?, ?)
                    ON CONFLICT (channel_id, thread_ts) DO NOTHING""").param(channelId).param(threadTs).param(setBy)
                    .update();
        } else {
            jdbc.sql("DELETE FROM quiet_thread WHERE channel_id = ? AND thread_ts = ?").param(channelId).param(threadTs)
                    .update();
        }
        log.info("thread_quiet_change channel={} thread={} quiet={} by={}", channelId, threadTs, quiet, setBy);
    }

    /** Marks the channel as introduced. True only the first time (the caller then posts the intro). */
    public boolean markIntroduced(String channelId, String teamId) {
        if (channelId == null || channelId.isBlank()) {
            return false;
        }
        return jdbc.sql("""
                INSERT INTO channel_setting (channel_id, team_id, introduced_at) VALUES (?, ?, now())
                ON CONFLICT (channel_id) DO UPDATE
                SET introduced_at = now(), team_id = COALESCE(channel_setting.team_id, EXCLUDED.team_id)
                WHERE channel_setting.introduced_at IS NULL
                RETURNING channel_id""").param(channelId).param(blankToNull(teamId)).query(String.class).optional()
                .isPresent();
    }

    private static final String COLUMNS = "s.channel_id, s.name, s.mode, s.mode_set_by, s.mode_set_at";
    private static final String ORDER = " ORDER BY lower(COALESCE(s.name, s.channel_id)), s.channel_id";

    private static Channel channel(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Channel(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, OffsetDateTime.class));
    }

    /** The channels of one Slack workspace, by name. */
    public List<Channel> channels(String teamId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM channel_setting s WHERE s.team_id = ?" + ORDER).param(teamId)
                .query((rs, i) -> channel(rs)).list();
    }

    /** The channels of every Slack workspace that belongs to the tenant ({@code slack_workspace}), by name. */
    public List<Channel> tenantChannels(String tenant) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM channel_setting s JOIN slack_workspace w ON w.team_id = s.team_id "
                + "WHERE w.tenant = ?" + ORDER).param(tenant).query((rs, i) -> channel(rs)).list();
    }

    /** One channel of the tenant, if Zer0 knows it there. */
    public Optional<Channel> tenantChannel(String tenant, String channelId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM channel_setting s JOIN slack_workspace w ON w.team_id = s.team_id "
                + "WHERE w.tenant = ? AND s.channel_id = ?").param(tenant).param(channelId)
                .query((rs, i) -> channel(rs)).optional();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
