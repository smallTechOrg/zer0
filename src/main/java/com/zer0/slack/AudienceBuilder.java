package com.zer0.slack;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Who will see a reply, built exactly as tools0 built it for Slack: the asker in a DM; every human member of a
 * private channel when there are at least two; nobody (shared knowledge only) in a public channel, a one-person
 * channel, or whenever Slack cannot say. Failures always narrow the audience, never widen access.
 */
@Component
public class AudienceBuilder {

    private static final Logger log = LoggerFactory.getLogger(AudienceBuilder.class);
    static final Duration PRIVACY_TTL = Duration.ofMinutes(5);
    static final Duration USER_TTL = Duration.ofHours(1);
    static final int MAX_LOOKUPS = 300;

    /** One person who will see the reply. */
    public record Member(String slackUserId, String email) {}

    /** The audience and whether the channel is private (null when Slack could not say). */
    public record Result(Set<Member> members, Boolean channelPrivate) {

        public JsonObject toJson() {
            JsonArray array = new JsonArray();
            for (Member m : members) {
                JsonObject o = new JsonObject();
                o.addProperty("slack_user_id", m.slackUserId());
                if (m.email() != null) {
                    o.addProperty("email", m.email());
                }
                array.add(o);
            }
            JsonObject audience = new JsonObject();
            audience.add("members", array);
            return audience;
        }
    }

    private record Timed<T>(T value, long expiresAtNanos) {}

    private final SlackApi slack;
    private final Map<String, Timed<SlackApi.Privacy>> privacy = new ConcurrentHashMap<>();
    private final Map<String, Timed<SlackApi.User>> users = new ConcurrentHashMap<>();

    public AudienceBuilder(SlackApi slack) {
        this.slack = slack;
    }

    public Result build(String channel, String asker, boolean dm) {
        if (dm) {
            return new Result(Set.of(member(asker)), Boolean.TRUE);
        }
        SlackApi.Privacy p = privacy(channel);
        if (p != SlackApi.Privacy.PRIVATE) {
            return new Result(Set.of(), p == null ? null : Boolean.FALSE);
        }
        try {
            Set<String> ids = slack.channelMembers(channel);
            String own = slack.botUserId();
            Set<Member> members = new LinkedHashSet<>();
            int lookups = 0;
            for (String id : ids) {
                if (id == null || id.isBlank() || id.equals(own)) {
                    continue;
                }
                SlackApi.User user = lookups++ < MAX_LOOKUPS ? user(id) : null;
                if (user == null) {
                    // Unknown person: kept by Slack id only, which can only make fewer documents eligible.
                    members.add(new Member(id, null));
                } else if (!user.bot() && !user.deleted()) {
                    members.add(new Member(id, user.email()));
                }
            }
            if (members.size() < 2) {
                // One person in a channel is not a private conversation: others can join later and read the reply.
                return new Result(Set.of(), Boolean.TRUE);
            }
            return new Result(members, Boolean.TRUE);
        } catch (RuntimeException e) {
            log.warn("Channel member lookup failed, answering from shared knowledge only: channel={} error={}",
                    channel, e.getMessage());
            return new Result(Set.of(), Boolean.TRUE);
        }
    }

    private Member member(String userId) {
        SlackApi.User user = user(userId);
        return new Member(userId, user == null ? null : user.email());
    }

    /** The channel's privacy, cached for a few minutes; null when Slack cannot say (not cached). */
    SlackApi.Privacy privacy(String channel) {
        Timed<SlackApi.Privacy> cached = privacy.get(channel);
        long now = System.nanoTime();
        if (cached != null && now - cached.expiresAtNanos() < 0) {
            return cached.value();
        }
        try {
            SlackApi.Privacy value = slack.privacy(channel);
            privacy.put(channel, new Timed<>(value, now + PRIVACY_TTL.toNanos()));
            return value;
        } catch (RuntimeException e) {
            log.warn("Channel privacy lookup failed, answering from shared knowledge only: channel={} error={}",
                    channel, e.getMessage());
            return null;
        }
    }

    SlackApi.User user(String userId) {
        Timed<SlackApi.User> cached = users.get(userId);
        long now = System.nanoTime();
        if (cached != null && now - cached.expiresAtNanos() < 0) {
            return cached.value();
        }
        try {
            SlackApi.User value = slack.user(userId);
            if (users.size() > 5000) {
                users.clear();
            }
            users.put(userId, new Timed<>(value, now + USER_TTL.toNanos()));
            return value;
        } catch (RuntimeException e) {
            return cached == null ? null : cached.value();
        }
    }
}
