package com.zer0.memory;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Stored channel messages (V11 {@code slack_message}; spec/slack-teammate.md › "Channel memory"): every message of the
 * channels and group DMs Zer0 is in, edits applied, deletes removed, bot and system messages marked noise
 * ({@link NoiseFilter}). DMs are never stored here: a channel id starting with "D" (a DM, with Zer0 or, never seen,
 * between people) is refused; DM memory comes from the logged turns. Reads for context and briefs skip noise.
 */
@Component
public class ChannelMessages {

    private static final Logger log = LoggerFactory.getLogger(ChannelMessages.class);
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'");
    /** Longest text kept per message (a pasted log must not fill the table or a prompt). */
    static final int MAX_TEXT = 4000;

    /** A message as Slack reports it. {@code threadTs} is null for a top-level message; {@code subtype} may be null. */
    public record Message(String channelId, String ts, String threadTs, String userId, String botId, String subtype,
            String text) {}

    /** A stored message. {@code createdAt} is the time of {@code ts}. */
    public record Stored(String channelId, String ts, String threadTs, String userId, String botId, String subtype,
            String text, boolean noise, OffsetDateTime editedAt, OffsetDateTime createdAt) {

        /** One context line: {@code [2026-12-09 14:03 UTC] <@U123>: text}. */
        public String line() {
            return "[" + WHEN.format(createdAt.atZoneSameInstant(ZoneOffset.UTC)) + "] <@" + userId + ">: "
                    + (text == null ? "" : text);
        }
    }

    private final JdbcClient jdbc;
    private final Clock clock;

    @Autowired
    public ChannelMessages(JdbcClient jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    public ChannelMessages(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** True for a DM channel id: never stored. */
    public static boolean isDm(String channelId) {
        return channelId == null || channelId.startsWith("D");
    }

    /** The time of a Slack ts ("1733822400.123456"), or null when it is not one. */
    public static Instant instantOf(String ts) {
        if (ts == null || ts.isBlank()) {
            return null;
        }
        try {
            BigDecimal seconds = new BigDecimal(ts.strip());
            if (seconds.signum() < 0) {
                return null;
            }
            long s = seconds.longValue();
            long nanos = seconds.subtract(BigDecimal.valueOf(s)).movePointRight(9).longValue();
            return Instant.ofEpochSecond(s, nanos);
        } catch (NumberFormatException | ArithmeticException | java.time.DateTimeException e) {
            return null;
        }
    }

    /**
     * Stores one message (its first copy wins: Slack's duplicate {@code message} for an @mention, or a re-read at a
     * rejoin, changes nothing). Refused (false): a DM, a missing channel or a ts that is not a Slack timestamp.
     * Returns true when a row was written.
     */
    public boolean store(Message m) {
        if (m == null || isDm(m.channelId())) {
            return false;
        }
        Instant at = instantOf(m.ts());
        if (at == null) {
            return false;
        }
        String threadTs = m.threadTs() == null || m.threadTs().isBlank() || m.threadTs().equals(m.ts()) ? null
                : m.threadTs();
        int rows = jdbc.sql("""
                INSERT INTO slack_message (channel_id, ts, thread_ts, user_id, bot_id, subtype, text, noise, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (channel_id, ts) DO NOTHING""")
                .param(m.channelId()).param(m.ts()).param(threadTs).param(blankToNull(m.userId()))
                .param(blankToNull(m.botId())).param(blankToNull(m.subtype())).param(cut(m.text()))
                .param(NoiseFilter.isNoise(m.userId(), m.botId(), m.subtype()))
                .param(at.atOffset(ZoneOffset.UTC)).update();
        return rows > 0;
    }

    /** Applies an edit ({@code message_changed}): the new text and {@code edited_at}. False when the message is unknown. */
    public boolean edit(String channelId, String ts, String newText) {
        if (isDm(channelId) || ts == null) {
            return false;
        }
        return jdbc.sql("UPDATE slack_message SET text = ?, edited_at = ? WHERE channel_id = ? AND ts = ?")
                .param(cut(newText)).param(OffsetDateTime.now(clock)).param(channelId).param(ts).update() > 0;
    }

    /** Removes a deleted message ({@code message_deleted}). False when it was not stored. */
    public boolean delete(String channelId, String ts) {
        if (channelId == null || ts == null) {
            return false;
        }
        return jdbc.sql("DELETE FROM slack_message WHERE channel_id = ? AND ts = ?").param(channelId).param(ts)
                .update() > 0;
    }

    /** One stored message, noise included. */
    public java.util.Optional<Stored> get(String channelId, String ts) {
        return jdbc.sql(SELECT + " WHERE channel_id = ? AND ts = ?").param(channelId).param(ts).query(this::row)
                .optional();
    }

    /**
     * The newest {@code limit} non-noise messages of a thread (the parent included), oldest first, without the one
     * at {@code excludeTs} (the message being answered; null = none).
     */
    public List<Stored> recentThread(String channelId, String threadTs, String excludeTs, int limit) {
        if (threadTs == null || limit <= 0) {
            return List.of();
        }
        List<Stored> rows = new ArrayList<>(jdbc.sql(SELECT + """
                 WHERE channel_id = ? AND (ts = ? OR thread_ts = ?) AND NOT noise AND ts <> coalesce(?, '')
                 ORDER BY ts::numeric DESC LIMIT ?""")
                .param(channelId).param(threadTs).param(threadTs).param(excludeTs).param(limit).query(this::row).list());
        Collections.reverse(rows);
        return rows;
    }

    /** {@link #recentThread} as context lines ({@link Stored#line()}). At most 20 is what an answer uses. */
    public List<String> recentThreadLines(String channelId, String threadTs, String excludeTs, int limit) {
        return recentThread(channelId, threadTs, excludeTs, limit).stream().map(Stored::line).toList();
    }

    /** The newest {@code limit} non-noise messages of the channel (threads included), oldest first. */
    public List<Stored> recentChannel(String channelId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<Stored> rows = new ArrayList<>(jdbc.sql(SELECT + """
                 WHERE channel_id = ? AND NOT noise ORDER BY ts::numeric DESC LIMIT ?""")
                .param(channelId).param(limit).query(this::row).list());
        Collections.reverse(rows);
        return rows;
    }

    /** {@link #recentChannel} as context lines. */
    public List<String> recentChannelLines(String channelId, int limit) {
        return recentChannel(channelId, limit).stream().map(Stored::line).toList();
    }

    /**
     * The newest {@code limit} non-noise messages after {@code afterTs} (null = from the start), oldest first: older
     * ones are dropped first when there are more.
     */
    public List<Stored> since(String channelId, String afterTs, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<Stored> rows = new ArrayList<>(jdbc.sql(SELECT + """
                 WHERE channel_id = ? AND NOT noise AND (CAST(? AS TEXT) IS NULL OR ts::numeric > CAST(? AS NUMERIC))
                 ORDER BY ts::numeric DESC LIMIT ?""")
                .param(channelId).param(afterTs).param(afterTs).param(limit).query(this::row).list());
        Collections.reverse(rows);
        return rows;
    }

    /**
     * Deletes messages older than {@code days} days (by their Slack time). {@code days <= 0} keeps everything (the
     * default: ZER0_MESSAGE_RETENTION_DAYS=0). Returns the number deleted.
     */
    public int purgeOlderThan(int days) {
        if (days <= 0) {
            return 0;
        }
        OffsetDateTime cutoff = OffsetDateTime.now(clock).minus(Duration.ofDays(days));
        int n = jdbc.sql("DELETE FROM slack_message WHERE created_at < ?").param(cutoff).update();
        if (n > 0) {
            log.info("channel_messages_purged count={} older_than_days={}", n, days);
        }
        return n;
    }

    private static final String SELECT = "SELECT channel_id, ts, thread_ts, user_id, bot_id, subtype, text, noise, "
            + "edited_at, created_at FROM slack_message ";

    private Stored row(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Stored(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getBoolean(8), rs.getObject(9, OffsetDateTime.class),
                rs.getObject(10, OffsetDateTime.class));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String cut(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT) + "…";
    }
}
