package com.zer0.memory;

import java.util.Locale;
import java.util.Set;

/**
 * Which stored channel messages are noise (spec/slack-teammate.md › "Channel memory"): messages from bots and apps
 * (Trello, Linear, GitHub notifications, Zer0 itself, Slackbot) and Slack's system messages (join, leave, topic, ...).
 * Noise is stored but left out of context and briefs. A reply also sent to the channel ({@code thread_broadcast}) and
 * a message with a file are normal messages.
 */
public final class NoiseFilter {

    /** Subtypes of a person's normal message. Every other subtype is a system or app message. */
    static final Set<String> HUMAN_SUBTYPES = Set.of("thread_broadcast", "file_share", "me_message");

    private NoiseFilter() {}

    /** True when the message is from a bot or app, or a system message. */
    public static boolean isNoise(String userId, String botId, String subtype) {
        if (botId != null && !botId.isBlank()) {
            return true;
        }
        if ("USLACKBOT".equals(userId)) {
            return true;
        }
        if (subtype != null && !subtype.isBlank() && !HUMAN_SUBTYPES.contains(subtype.strip().toLowerCase(Locale.ROOT))) {
            return true;
        }
        return userId == null || userId.isBlank();
    }
}
