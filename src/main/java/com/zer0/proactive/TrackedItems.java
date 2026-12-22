package com.zer0.proactive;

import com.google.gson.Gson;
import com.zer0.memory.ChannelBriefs;
import com.zer0.memory.ChannelMessages;
import com.zer0.slack.SlackApi;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Watched items (V12 {@code tracked_item}; spec/slack-teammate.md › "Nudges"): Linear issues, Trello cards, sales0
 * companies and Google files that appeared in a channel thread (people's messages and Zer0's own replies, so the
 * results of Zer0's actions count), and open asks / review requests from the channel brief. No model and no agent
 * call here: references are found by pattern, asks are read from the brief Phase 8 wrote. The first thread an item
 * appears in is its original thread, where nudges go.
 *
 * <p>Owner: whose access the background reads use. For a reference, the person who wrote the message (for one of
 * Zer0's own replies, the person it answered: the newest human message before it in the thread). For an ask, the
 * person asked. An owner that cannot be told from the data is left empty (the item is tracked, never checked).
 */
@Component
public class TrackedItems {

    private static final Logger log = LoggerFactory.getLogger(TrackedItems.class);
    private static final Gson GSON = new Gson();

    public static final String LINEAR = "linear";
    public static final String TRELLO = "trello";
    public static final String SALES0 = "sales0";
    public static final String GDOC = "gdoc";
    public static final String ASK = "ask";
    public static final String REVIEW = "review";
    public static final Set<String> KINDS = Set.of(LINEAR, TRELLO, SALES0, GDOC, ASK, REVIEW);

    /** How far back a channel is scanned the first time (later scans continue from the newest ts seen). */
    public static final Duration FIRST_SCAN = Duration.ofDays(30);
    /** Messages scanned per channel and tick at most (the rest at the next tick). */
    static final int SCAN_BATCH = 500;

    /** One watched item. {@code state} is the last check's snapshot (at least {@code url} when one is known). */
    public record Item(long id, String kind, String ref, String channelId, String threadTs, String ownerSlackId,
            LocalDate due, Map<String, Object> state, OffsetDateTime firstSeen, OffsetDateTime lastChecked,
            OffsetDateTime lastNudgedAt, int nudges, boolean closed) {

        /** A state value as text, or null. */
        public String text(String key) {
            Object v = state == null ? null : state.get(key);
            return v == null ? null : v instanceof Double d && d == Math.rint(d) ? String.valueOf(d.longValue())
                    : String.valueOf(v);
        }

        /** A state flag (false when absent). */
        public boolean flag(String key) {
            return state != null && Boolean.TRUE.equals(state.get(key));
        }
    }

    /** A reference found in a message: its kind, its ref and a link to it. */
    public record Ref(String kind, String ref, String url) {}

    static final Pattern LINEAR_URL = Pattern.compile(
            "https://linear\\.app/[A-Za-z0-9_-]+/issue/([A-Za-z][A-Za-z0-9]{0,9}-\\d{1,7})(?:/[^\\s|>]*)?");
    static final Pattern TRELLO_URL = Pattern.compile("https://trello\\.com/c/([A-Za-z0-9]{6,12})(?:/[^\\s|>]*)?");
    static final Pattern SALES0_URL = Pattern.compile(
            "https?://[A-Za-z0-9.-]*sales0[A-Za-z0-9.-]*(?::\\d+)?/companies/(\\d{1,12})(?![\\d/])");
    static final Pattern GOOGLE_URL = Pattern.compile(
            "https://(?:docs\\.google\\.com/(document|spreadsheets|presentation)/d/|drive\\.google\\.com/file/d/)"
                    + "([A-Za-z0-9_-]{10,})");
    /** Company names that are everyday words or the tools themselves: never matched in messages (Decided). */
    static final java.util.Set<String> COMMON_NAMES = java.util.Set.of("linear", "google", "slack", "notion", "trello",
            "apple", "stripe", "figma", "zoom", "open", "team", "sales", "github", "amazon", "microsoft", "meta",
            "test", "demo", "home", "work", "today", "next", "data", "cloud");
    static final Pattern MENTION = Pattern.compile("<@([UW][A-Z0-9]{2,})(?:\\|[^>]*)?>");
    static final Pattern SLACK_ID = Pattern.compile("^@?([UW][A-Z0-9]{6,})$");
    static final Pattern REVIEW_WORDS = Pattern.compile(
            "\\b(review|reviews|reviewing|PR|pull request|look over|take a look|have a look|sign[- ]?off|approve|"
                    + "approval|feedback on)\\b", Pattern.CASE_INSENSITIVE);

    private final JdbcClient jdbc;
    private final ChannelBriefs briefs;
    private final SlackApi slack;
    private final Clock clock;

    @Autowired
    public TrackedItems(JdbcClient jdbc, ChannelBriefs briefs, SlackApi slack) {
        this(jdbc, briefs, slack, Clock.systemUTC());
    }

    public TrackedItems(JdbcClient jdbc, ChannelBriefs briefs, SlackApi slack, Clock clock) {
        this.jdbc = jdbc;
        this.briefs = briefs;
        this.slack = slack;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- references

    /** The Linear, Trello, sales0 and Google references in a message text, in order, without repeats. */
    public static List<Ref> refsIn(String text) {
        Map<String, Ref> out = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Matcher m = LINEAR_URL.matcher(text);
        while (m.find()) {
            String id = m.group(1).toUpperCase(Locale.ROOT);
            out.putIfAbsent(LINEAR + id, new Ref(LINEAR, id, m.group()));
        }
        m = TRELLO_URL.matcher(text);
        while (m.find()) {
            String url = "https://trello.com/c/" + m.group(1);
            out.putIfAbsent(TRELLO + url, new Ref(TRELLO, url, m.group()));
        }
        m = SALES0_URL.matcher(text);
        while (m.find()) {
            out.putIfAbsent(SALES0 + m.group(1), new Ref(SALES0, m.group(1), m.group()));
        }
        m = GOOGLE_URL.matcher(text);
        while (m.find()) {
            String url = m.group(1) == null ? "https://drive.google.com/file/d/" + m.group(2)
                    : "https://docs.google.com/" + m.group(1) + "/d/" + m.group(2);
            out.putIfAbsent(GDOC + url, new Ref(GDOC, url, url));
        }
        return List.copyOf(out.values());
    }

    /** True when an ask reads like a review request ("review", "PR", "take a look", "approve", ...). */
    public static boolean isReviewRequest(String what) {
        return what != null && REVIEW_WORDS.matcher(what).find();
    }

    /**
     * Starts watching an item (no-op when it is already watched in this channel: the first thread stays). Used by the
     * scan and by any code that knows Zer0 created something in a thread. {@code url} may be null.
     *
     * @return the item, new or existing; empty for an unknown kind or a missing channel, thread or ref
     */
    public Optional<Item> track(String kind, String ref, String url, String channelId, String threadTs,
            String ownerSlackId) {
        if (kind == null || !KINDS.contains(kind) || blank(ref) || blank(channelId) || blank(threadTs)
                || ChannelMessages.isDm(channelId)) {
            return Optional.empty();
        }
        Map<String, Object> state = new LinkedHashMap<>();
        if (url != null) {
            state.put("url", url);
        }
        jdbc.sql("""
                INSERT INTO tracked_item (kind, ref, channel_id, thread_ts, owner_slack_id, state, first_seen)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
                ON CONFLICT (kind, ref, channel_id) DO UPDATE
                SET owner_slack_id = COALESCE(tracked_item.owner_slack_id, EXCLUDED.owner_slack_id)""")
                .param(kind).param(ref).param(channelId).param(threadTs).param(blankToNull(ownerSlackId))
                .param(GSON.toJson(state)).param(OffsetDateTime.now(clock)).update();
        return find(kind, ref, channelId);
    }

    /**
     * Scans the stored messages of every channel for references, from where the last scan stopped (the first time:
     * the last 30 days). People's messages and Zer0's own replies count; other bots' notifications do not. Returns the
     * number of references seen (new or not).
     */
    public int scanMessages() {
        List<String> channels = jdbc.sql("SELECT DISTINCT channel_id FROM slack_message").query(String.class).list();
        String bot = botUserId();
        int seen = 0;
        for (String channel : channels) {
            seen += scanChannel(channel, bot);
        }
        return seen;
    }

    /** {@link #scanMessages()} for one channel. */
    public int scanChannel(String channelId) {
        return scanChannel(channelId, botUserId());
    }

    private record Row(String ts, String threadTs, String userId, String text, boolean noise) {}

    private int scanChannel(String channelId, String botUserId) {
        String cursor = jdbc.sql("SELECT last_ts FROM tracked_scan WHERE channel_id = ?").param(channelId)
                .query(String.class).optional().orElse(null);
        OffsetDateTime from = OffsetDateTime.now(clock).minus(FIRST_SCAN);
        List<Row> rows = jdbc.sql("""
                SELECT ts, thread_ts, user_id, text, noise FROM slack_message
                WHERE channel_id = ? AND (CAST(? AS TEXT) IS NULL OR ts::numeric > CAST(? AS NUMERIC))
                  AND (CAST(? AS TEXT) IS NOT NULL OR created_at >= ?)
                ORDER BY ts::numeric LIMIT ?""")
                .param(channelId).param(cursor).param(cursor).param(cursor).param(from).param(SCAN_BATCH)
                .query((rs, i) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getBoolean(5)))
                .list();
        if (rows.isEmpty()) {
            return 0;
        }
        int seen = 0;
        for (Row r : rows) {
            boolean fromZer0 = botUserId != null && botUserId.equals(r.userId());
            if (r.noise() && !fromZer0) {
                continue;
            }
            List<Ref> refs = refsIn(r.text());
            if (refs.isEmpty()) {
                continue;
            }
            String thread = r.threadTs() == null ? r.ts() : r.threadTs();
            String owner = fromZer0 ? askerBefore(channelId, thread, r.ts(), botUserId) : r.userId();
            for (Ref ref : refs) {
                track(ref.kind(), ref.ref(), ref.url(), channelId, thread, owner);
                seen++;
            }
        }
        String last = rows.getLast().ts();
        jdbc.sql("""
                INSERT INTO tracked_scan (channel_id, last_ts, updated_at) VALUES (?, ?, ?)
                ON CONFLICT (channel_id) DO UPDATE SET last_ts = EXCLUDED.last_ts, updated_at = EXCLUDED.updated_at""")
                .param(channelId).param(last).param(OffsetDateTime.now(clock)).update();
        return seen;
    }

    /** The newest human message before {@code ts} in the thread: the person a Zer0 reply answered. */
    private String askerBefore(String channelId, String threadTs, String ts, String botUserId) {
        return jdbc.sql("""
                SELECT user_id FROM slack_message
                WHERE channel_id = ? AND (ts = ? OR thread_ts = ?) AND NOT noise AND user_id IS NOT NULL
                  AND user_id <> ? AND ts::numeric < CAST(? AS NUMERIC)
                ORDER BY ts::numeric DESC LIMIT 1""")
                .param(channelId).param(threadTs).param(threadTs).param(botUserId).param(ts).query(String.class)
                .optional().orElse(null);
    }

    /**
     * Watches the threads where a sales0 company is named: for each company (id → name), the non-noise messages of
     * the last 30 days that contain the name as a whole word, capitalised as written in sales0. Names under 4
     * characters and {@link #COMMON_NAMES common words and brands} are ignored: they collide with everyday text.
     * Owner: the message's author. Returns the number of items tracked (new or not).
     */
    public int trackCompanyMentions(Map<String, String> companies, Map<String, String> urls) {
        int n = 0;
        OffsetDateTime from = OffsetDateTime.now(clock).minus(FIRST_SCAN);
        for (Map.Entry<String, String> c : companies.entrySet()) {
            String name = c.getValue() == null ? "" : c.getValue().strip();
            if (name.length() < 4 || COMMON_NAMES.contains(name.toLowerCase(java.util.Locale.ROOT))
                    || blank(c.getKey())) {
                continue;
            }
            Pattern word = Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(name) + "(?![\\p{L}\\p{N}])");
            record Mention(String channelId, String ts, String threadTs, String userId, String text) {}
            List<Mention> rows = jdbc.sql("""
                    SELECT channel_id, ts, thread_ts, user_id, text FROM slack_message
                    WHERE NOT noise AND created_at >= ? AND strpos(text, ?) > 0
                    ORDER BY ts::numeric LIMIT 200""")
                    .param(from).param(name)
                    .query((rs, i) -> new Mention(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5)))
                    .list();
            for (Mention r : rows) {
                if (r.text() == null || !word.matcher(r.text()).find()) {
                    continue;
                }
                String thread = r.threadTs() == null ? r.ts() : r.threadTs();
                Optional<Item> item = track(SALES0, c.getKey(), urls == null ? null : urls.get(c.getKey()),
                        r.channelId(), thread, r.userId());
                if (item.isPresent()) {
                    mergeState(item.get().id(), Map.of("name", name));
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * Watches the open asks of every channel brief: an ask with a thread ts Zer0 has stored and a person asked it can
     * tell (a Slack id in "asked", or the one person mentioned in that message) becomes an {@code ask} item, or a
     * {@code review} item when it reads like a review request. Asks that left the brief (answered or done) are closed.
     * Returns the number of open asks tracked.
     */
    public int trackAsks() {
        List<String> channels = jdbc.sql("SELECT channel_id FROM channel_brief WHERE kind = 'channel'")
                .query(String.class).list();
        int n = 0;
        for (String channel : channels) {
            n += trackAsks(channel);
        }
        return n;
    }

    /** {@link #trackAsks()} for one channel. */
    public int trackAsks(String channelId) {
        Optional<ChannelBriefs.Brief> brief = briefs.brief(channelId);
        if (brief.isEmpty()) {
            return 0;
        }
        Set<Long> current = new HashSet<>();
        String bot = botUserId();
        if (brief.get().brief().get("open_asks") instanceof List<?> asks) {
            for (Object o : asks) {
                if (!(o instanceof Map<?, ?> ask) || !(ask.get("thread_ts") instanceof String ts) || blank(ts)) {
                    continue;
                }
                Optional<ChannelMessages.Stored> msg = message(channelId, ts.strip());
                if (msg.isEmpty()) {
                    continue; // a ts the brief made up, or one already purged: never guessed
                }
                String what = ask.get("what") instanceof String w ? w.strip() : "";
                String asker = slackId(ask.get("who")).orElse(msg.get().userId());
                Optional<String> asked = slackId(ask.get("asked")).or(() -> soleMention(msg.get().text(), asker, bot));
                if (asked.isEmpty() || asked.get().equals(asker) || asked.get().equals(bot)) {
                    continue;
                }
                String thread = msg.get().threadTs() == null ? msg.get().ts() : msg.get().threadTs();
                String kind = isReviewRequest(what) ? REVIEW : ASK;
                Optional<Item> item = track(kind, msg.get().ts() + ":" + asked.get(), null, channelId, thread,
                        asked.get());
                if (item.isPresent()) {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("what", what.length() > 200 ? what.substring(0, 199) + "…" : what);
                    s.put("asker", asker);
                    s.put("ask_ts", msg.get().ts());
                    mergeState(item.get().id(), s);
                    current.add(item.get().id());
                }
            }
        }
        OffsetDateTime updated = brief.get().updatedAt();
        for (Item open : open(channelId)) {
            if ((open.kind().equals(ASK) || open.kind().equals(REVIEW)) && !current.contains(open.id())
                    && updated != null && updated.isAfter(open.firstSeen())) {
                close(open.id());
            }
        }
        return current.size();
    }

    private Optional<ChannelMessages.Stored> message(String channelId, String ts) {
        return jdbc.sql("""
                SELECT channel_id, ts, thread_ts, user_id, bot_id, subtype, text, noise, edited_at, created_at
                FROM slack_message WHERE channel_id = ? AND ts = ?""").param(channelId).param(ts)
                .query((rs, i) -> new ChannelMessages.Stored(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getBoolean(8),
                        rs.getObject(9, OffsetDateTime.class), rs.getObject(10, OffsetDateTime.class)))
                .optional();
    }

    /** A Slack user id from a brief field: "<@U123>", "@U123" or "U123ABC". */
    static Optional<String> slackId(Object value) {
        if (!(value instanceof String s) || s.isBlank()) {
            return Optional.empty();
        }
        Matcher m = MENTION.matcher(s);
        if (m.find()) {
            return Optional.of(m.group(1));
        }
        Matcher id = SLACK_ID.matcher(s.strip());
        return id.matches() ? Optional.of(id.group(1)) : Optional.empty();
    }

    /** The one person mentioned in a message (other than the asker and Zer0), if exactly one. */
    static Optional<String> soleMention(String text, String asker, String bot) {
        Set<String> people = new LinkedHashSet<>();
        Matcher m = MENTION.matcher(text == null ? "" : text);
        while (m.find()) {
            String id = m.group(1);
            if (!id.equals(asker) && !id.equals(bot)) {
                people.add(id);
            }
        }
        return people.size() == 1 ? Optional.of(people.iterator().next()) : Optional.empty();
    }

    // ---------------------------------------------------------------- reads and updates

    private static final String SELECT = """
            SELECT id, kind, ref, channel_id, thread_ts, owner_slack_id, due, state::text, first_seen, last_checked,
                   last_nudged_at, nudges, closed FROM tracked_item""";

    @SuppressWarnings("unchecked")
    private Item row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Map<String, Object> state;
        try {
            state = GSON.fromJson(rs.getString(8), Map.class);
        } catch (RuntimeException e) {
            state = null;
        }
        java.sql.Date due = rs.getDate(7);
        return new Item(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), due == null ? null : due.toLocalDate(), state == null ? Map.of() : state,
                rs.getObject(9, OffsetDateTime.class), rs.getObject(10, OffsetDateTime.class),
                rs.getObject(11, OffsetDateTime.class), rs.getInt(12), rs.getBoolean(13));
    }

    public Optional<Item> get(long id) {
        return jdbc.sql(SELECT + " WHERE id = ?").param(id).query(this::row).optional();
    }

    public Optional<Item> find(String kind, String ref, String channelId) {
        return jdbc.sql(SELECT + " WHERE kind = ? AND ref = ? AND channel_id = ?").param(kind).param(ref)
                .param(channelId).query(this::row).optional();
    }

    /** The open items of a channel, oldest first. */
    public List<Item> open(String channelId) {
        return jdbc.sql(SELECT + " WHERE channel_id = ? AND NOT closed ORDER BY id").param(channelId)
                .query(this::row).list();
    }

    /** Every open item of one kind, oldest first. */
    public List<Item> openOfKind(String kind) {
        return jdbc.sql(SELECT + " WHERE kind = ? AND NOT closed ORDER BY id").param(kind).query(this::row).list();
    }

    /** The channels that have open items. */
    public List<String> channelsWithOpenItems() {
        return jdbc.sql("SELECT DISTINCT channel_id FROM tracked_item WHERE NOT closed ORDER BY channel_id")
                .query(String.class).list();
    }

    /**
     * The open items that may still be nudged (fewer than 2 nudges) and were not checked within {@code every},
     * least recently checked first, at most {@code limit}.
     */
    public List<Item> dueForCheck(Duration every, int limit) {
        return jdbc.sql(SELECT + " WHERE NOT closed AND nudges < 2 AND kind <> 'gdoc' "
                + "AND (last_checked IS NULL OR last_checked < ?) ORDER BY last_checked NULLS FIRST, id LIMIT ?")
                .param(OffsetDateTime.now(clock).minus(every)).param(limit).query(this::row).list();
    }

    /** Stores a check: the snapshot is merged into {@code state}, {@code due} replaced, {@code last_checked} = now. */
    public void saveCheck(long id, Map<String, Object> state, LocalDate due, boolean closed) {
        jdbc.sql("""
                UPDATE tracked_item SET state = state || CAST(? AS jsonb), due = ?, closed = closed OR ?,
                    last_checked = ? WHERE id = ?""")
                .param(GSON.toJson(state == null ? Map.of() : state)).param(due).param(closed)
                .param(OffsetDateTime.now(clock)).param(id).update();
    }

    /** Merges values into the item's state. */
    public void mergeState(long id, Map<String, Object> state) {
        jdbc.sql("UPDATE tracked_item SET state = state || CAST(? AS jsonb) WHERE id = ?")
                .param(GSON.toJson(state)).param(id).update();
    }

    /** Marks the item done: it is never checked or nudged again. */
    public void close(long id) {
        jdbc.sql("UPDATE tracked_item SET closed = true WHERE id = ?").param(id).update();
    }

    /** Counts one nudge (or roundup listing) for the item, now. */
    public void recordNudge(long id) {
        jdbc.sql("UPDATE tracked_item SET nudges = nudges + 1, last_nudged_at = ? WHERE id = ?")
                .param(OffsetDateTime.now(clock)).param(id).update();
    }

    /** The Slack workspace of a channel (channel_setting.team_id), if Zer0 knows it. */
    public Optional<String> teamOf(String channelId) {
        return jdbc.sql("SELECT team_id FROM channel_setting WHERE channel_id = ?").param(channelId)
                .query(String.class).optional().filter(t -> !t.isBlank());
    }

    String botUserId() {
        try {
            return slack == null ? null : slack.botUserId();
        } catch (RuntimeException e) {
            log.warn("bot_user_unknown error={}", e.toString());
            return null;
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String blankToNull(String s) {
        return blank(s) ? null : s;
    }

}
