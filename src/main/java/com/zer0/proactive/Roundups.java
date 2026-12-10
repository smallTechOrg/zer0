package com.zer0.proactive;

import com.zer0.proactive.TrackedItems.Item;
import com.zer0.slack.SlackApi;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The weekly roundup (spec/slack-teammate.md › "Nudges"): the one top-level message Zer0 posts unasked. Per channel
 * that is On: at most once every 6 days, only in working hours at a lull (no message from a person in the channel for
 * 2 hours), listing at most 8 stale or urgent items that may be nudged (once a week, twice at most; not in a quiet
 * thread), each linked to its original thread. Nothing that matters: no roundup. Listing an item counts as nudging it.
 * Templates only, no model.
 */
@Component
public class Roundups {

    private static final Logger log = LoggerFactory.getLogger(Roundups.class);

    /** No message from a person for this long = a lull. */
    public static final Duration LULL = Duration.ofHours(2);
    /** At most one roundup per channel in this time. */
    public static final Duration EVERY = Duration.ofDays(6);
    public static final int MAX_ITEMS = 8;

    /** What one {@link #postDue()} did: roundups posted, and channels with open items looked at. */
    public record Result(int posted, int considered) {}

    private final JdbcClient jdbc;
    private final TrackedItems items;
    private final Nudges nudges;
    private final SlackApi slack;
    private final Clock clock;

    @Autowired
    public Roundups(JdbcClient jdbc, TrackedItems items, Nudges nudges, SlackApi slack) {
        this(jdbc, items, nudges, slack, Clock.systemUTC());
    }

    public Roundups(JdbcClient jdbc, TrackedItems items, Nudges nudges, SlackApi slack, Clock clock) {
        this.jdbc = jdbc;
        this.items = items;
        this.nudges = nudges;
        this.slack = slack;
        this.clock = clock;
    }

    /** Posts the roundups that are due now. Does nothing outside working hours. */
    public Result postDue() {
        Instant now = clock.instant();
        if (!Nudges.workingHours(now)) {
            return new Result(0, 0);
        }
        int posted = 0;
        int considered = 0;
        for (String channel : items.channelsWithOpenItems()) {
            considered++;
            if (!nudges.canPostIn(channel, null) || !weeklyDue(channel, now) || !lull(channel, now)) {
                continue;
            }
            List<Item> list = candidates(channel, now);
            if (list.isEmpty()) {
                continue; // nothing matters: no roundup
            }
            String text = text(channel, list);
            try {
                String ts = slack.postMessage(channel, null, text, null);
                jdbc.sql("""
                        INSERT INTO channel_roundup (channel_id, last_posted_at) VALUES (?, ?)
                        ON CONFLICT (channel_id) DO UPDATE SET last_posted_at = EXCLUDED.last_posted_at""")
                        .param(channel).param(OffsetDateTime.now(clock)).update();
                list.forEach(i -> items.recordNudge(i.id()));
                nudges.record("roundup", channel, null, null, list.size(), text, ts);
                posted++;
                log.info("roundup_posted channel={} items={}", channel, list.size());
            } catch (RuntimeException e) {
                log.warn("roundup_post_failed channel={} error={}", channel, e.toString());
            }
        }
        return new Result(posted, considered);
    }

    /** No roundup in this channel within the last 6 days. */
    public boolean weeklyDue(String channelId, Instant now) {
        return jdbc.sql("SELECT last_posted_at FROM channel_roundup WHERE channel_id = ?").param(channelId)
                .query(OffsetDateTime.class).optional()
                .map(last -> !last.toInstant().plus(EVERY).isAfter(now)).orElse(true);
    }

    /** No message from a person in the channel for 2 hours. */
    public boolean lull(String channelId, Instant now) {
        return jdbc.sql("SELECT count(*) FROM slack_message WHERE channel_id = ? AND NOT noise AND created_at > ?")
                .param(channelId).param(OffsetDateTime.ofInstant(now.minus(LULL), java.time.ZoneOffset.UTC))
                .query(Long.class).single() == 0;
    }

    /** The items worth listing: stale or urgent, recently checked, nudgeable, not in a quiet thread; at most 8. */
    public List<Item> candidates(String channelId, Instant now) {
        List<Item> out = new ArrayList<>();
        for (Item i : items.open(channelId)) {
            if (out.size() >= MAX_ITEMS) {
                break;
            }
            if (TrackedItems.GDOC.equals(i.kind()) || !(i.flag("stale") || i.flag("urgent"))
                    || !Nudges.fresh(i, now) || !Nudges.eligible(i, now) || i.text("line") == null
                    || !nudges.canPostIn(channelId, i.threadTs())) {
                continue;
            }
            out.add(i);
        }
        return out;
    }

    /** The roundup message: a heading and one line per item with its owner and a link to its thread. */
    public String text(String channelId, List<Item> list) {
        StringBuilder b = new StringBuilder("Weekly roundup: ").append(list.size())
                .append(list.size() == 1 ? " open item here may need a look." : " open items here may need a look.");
        String base = workspaceUrl();
        for (Item i : list) {
            String mention = Nudges.slackUserId(i.text("mention"));
            b.append("\n• ").append(mention == null ? "" : "<@" + mention + "> ").append(i.text("line"));
            String link = threadLink(base, channelId, i.threadTs());
            if (link != null) {
                b.append(" (<").append(link).append("|thread>)");
            }
        }
        return b.toString();
    }

    private String workspaceUrl() {
        try {
            return slack.workspaceUrl();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String threadLink(String base, String channelId, String ts) {
        if (ts == null || !ts.matches("\\d{1,12}\\.\\d{1,8}")) {
            return null;
        }
        String link;
        if (base != null) {
            link = base + "archives/" + channelId + "/p" + ts.replace(".", "");
        } else {
            try {
                link = slack.permalink(channelId, ts);
            } catch (RuntimeException e) {
                return null;
            }
        }
        // Only a plain https URL becomes a link: nothing that could close the link or start a new one.
        return link != null && link.matches("https://[^\\s<>|]+") ? link : null;
    }
}
