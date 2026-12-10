package com.zer0.memory;

import com.zer0.slack.SlackApi;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Reads back the last 30 days of a channel when Zer0 joins it (spec/slack-teammate.md › "Channel memory"), so the
 * brief starts with context: the top-level messages ({@code conversations.history}) and the replies of their threads
 * ({@code conversations.replies}, at most {@link #MAX_THREADS} threads, newest first), stored with
 * {@link ChannelMessages#store} (messages already stored are kept as they are). DMs are never read back. A Slack
 * failure stops the read-back; what was stored stays.
 */
@Component
public class Backfill {

    private static final Logger log = LoggerFactory.getLogger(Backfill.class);
    public static final Duration WINDOW = Duration.ofDays(30);
    /** Most threads whose replies are read back. */
    public static final int MAX_THREADS = 100;

    /** What one read-back did. {@code error} is Slack's error code when it stopped early, else null. */
    public record Result(int read, int stored, int threads, String error) {}

    private final SlackApi slack;
    private final ChannelMessages messages;
    private final Clock clock;

    @Autowired
    public Backfill(SlackApi slack, ChannelMessages messages) {
        this(slack, messages, Clock.systemUTC());
    }

    public Backfill(SlackApi slack, ChannelMessages messages, Clock clock) {
        this.slack = slack;
        this.messages = messages;
        this.clock = clock;
    }

    /**
     * Reads back the last 30 days of {@code channel} and stores them. {@code teamId} is the channel's workspace (for
     * the log line). Never throws for a Slack failure.
     */
    public Result run(String channel, String teamId) {
        if (ChannelMessages.isDm(channel)) {
            return new Result(0, 0, 0, null);
        }
        Instant from = clock.instant().minus(WINDOW);
        String oldest = from.getEpochSecond() + ".000000";
        int read = 0;
        int stored = 0;
        int threads = 0;
        String error = null;
        try {
            var history = slack.channelHistory(channel, oldest);
            for (SlackApi.HistoryMessage m : history) {
                read++;
                if (messages.store(new ChannelMessages.Message(channel, m.ts(), m.threadTs(), m.user(), m.botId(),
                        m.subtype(), m.text()))) {
                    stored++;
                }
            }
            var parents = history.reversed().stream().filter(m -> m.replyCount() > 0).limit(MAX_THREADS).toList();
            for (SlackApi.HistoryMessage parent : parents) {
                threads++;
                for (SlackApi.Message r : slack.threadReplies(channel, parent.ts(), 0)) {
                    if (r.ts().equals(parent.ts())) {
                        continue;
                    }
                    Instant at = ChannelMessages.instantOf(r.ts());
                    if (at == null || at.isBefore(from)) {
                        continue;
                    }
                    read++;
                    if (messages.store(new ChannelMessages.Message(channel, r.ts(), parent.ts(), r.user(), r.botId(),
                            null, r.text()))) {
                        stored++;
                    }
                }
            }
        } catch (SlackApi.SlackException e) {
            error = e.code();
            log.warn("backfill_stopped channel={} team={} error={}", channel, teamId, e.code());
        }
        log.info("backfill channel={} team={} read={} stored={} threads={}", channel, teamId, read, stored, threads);
        return new Result(read, stored, threads, error);
    }
}
