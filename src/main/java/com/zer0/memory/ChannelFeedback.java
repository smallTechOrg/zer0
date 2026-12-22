package com.zer0.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Reaction learning (spec/slack-teammate.md › "Channel memory", "Learning"): a reaction someone puts on one of Zer0's
 * messages ({@code reaction_added} with {@code item_user} = Zer0) is kept for the next brief refresh, which turns it
 * into "how the channel likes answers"; removing it ({@code reaction_removed}) takes it back. Reactions on other
 * people's messages, and Zer0's own reactions (its 👀), are not feedback. Replies such as "too long" in Zer0's
 * threads need nothing here: they are stored channel messages, and the brief refresh marks replies in Zer0's threads.
 * Never throws: feedback must not break the event that carried it.
 */
@Component
public class ChannelFeedback {

    private static final Logger log = LoggerFactory.getLogger(ChannelFeedback.class);

    private final ChannelBriefs briefs;

    public ChannelFeedback(ChannelBriefs briefs) {
        this.briefs = briefs;
    }

    /**
     * A reaction was added. {@code itemUser} is the author of the message reacted to, {@code bot} Zer0's bot user id.
     * Returns true when it was recorded as feedback on Zer0's message.
     */
    public boolean added(String channel, String messageTs, String itemUser, String user, String reaction, String bot) {
        if (!onZer0(channel, messageTs, itemUser, user, reaction, bot)) {
            return false;
        }
        try {
            briefs.recordReaction(channel, messageTs, user, reaction, null);
            log.info("reaction_recorded channel={} ts={} reaction={}", channel, messageTs, reaction);
            return true;
        } catch (RuntimeException e) {
            log.warn("Reaction not recorded: channel={} error={}", channel, e.toString());
            return false;
        }
    }

    /** A reaction was removed: forgets it. Returns true when it was one on Zer0's message. */
    public boolean removed(String channel, String messageTs, String itemUser, String user, String reaction, String bot) {
        if (!onZer0(channel, messageTs, itemUser, user, reaction, bot)) {
            return false;
        }
        try {
            briefs.removeReaction(channel, messageTs, user, reaction);
            return true;
        } catch (RuntimeException e) {
            log.warn("Reaction not removed: channel={} error={}", channel, e.toString());
            return false;
        }
    }

    private static boolean onZer0(String channel, String messageTs, String itemUser, String user, String reaction,
            String bot) {
        return bot != null && !bot.isBlank() && bot.equals(itemUser) && user != null && !user.equals(bot)
                && channel != null && messageTs != null && reaction != null && !reaction.isBlank();
    }
}
