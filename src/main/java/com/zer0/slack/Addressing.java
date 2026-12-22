package com.zer0.slack;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Is a Slack message for Zer0? The rules of spec/slack-teammate.md › "When Zer0 replies", as pure code (no I/O). The
 * handler skips bot, self and system messages (rule 1) before calling {@link #decide}; what the rules cannot settle
 * comes back as {@link Action#JUDGE} for {@code AddressClassifier}.
 *
 * <p>How the handler reads a decision:
 * <ul>
 *   <li>{@code REPLY}: answer. {@code SILENT}: nothing. {@code EYES}: the 👀 reaction only.</li>
 *   <li>{@code QUIET} / {@code UNQUIET}: set the thread ({@code channelScope} false) or the channel quiet flag and
 *       acknowledge in one line. With rule {@code "dm"} (a quiet command in a DM) change nothing and answer "I only
 *       reply in DMs when you write to me."</li>
 *   <li>{@code OFF}: the channel is switched off by an admin; post nothing. When {@code mentioned} is true (an
 *       @mention, or a quiet command addressed to Zer0 by name) the sender gets the private note.</li>
 *   <li>{@code HINT}: a bare @mention at top level; post the one-line hint.</li>
 *   <li>{@code JUDGE}: ask {@code AddressClassifier} with {@code mentioned}; its verdict is reply / silent / eyes.</li>
 * </ul>
 */
public final class Addressing {

    private Addressing() {}

    public enum Action { REPLY, SILENT, EYES, QUIET, UNQUIET, OFF, HINT, JUDGE }

    /**
     * @param eventType {@code app_mention} or {@code message}
     * @param zer0Thread Zer0 has posted in this thread
     * @param followsZer0ReplyToSender the previous thread message is Zer0's reply to this sender
     * @param channelMode {@code on}, {@code quiet} or {@code off}; null means on
     */
    public record Input(String eventType, boolean dm, String botUserId, String rawText, boolean inThread,
            boolean zer0Thread, boolean followsZer0ReplyToSender, String channelMode, boolean threadQuiet) {}

    /**
     * @param channelScope for QUIET / UNQUIET: the channel, else the thread
     * @param mentioned Zer0 was @mentioned (for OFF: the sender gets the private note)
     * @param rule "dm" or "r1".."r11", for logs
     */
    public record Decision(Action action, boolean channelScope, boolean mentioned, String rule) {}

    /** Any user mention: {@code <@U123>} or {@code <@U123|name>}. */
    private static final Pattern USER_MENTION = Pattern.compile("<@([A-Z0-9]+)(?:\\|[^>]*)?>");
    private static final String GREETING = "(?:(?:hey|hi|hello|ok|okay)[,!.]?\\s+)?";
    /** Zer0's name typed at the start: Zer0, @Zer0, docs0 (word end), or zero followed by "," or ":". */
    private static final Pattern NAME_AT_START = Pattern.compile(
            "^" + GREETING + "(?:@?(?:zer0|docs0)(?![\\w'’])|zero\\s*(?=[,:]))[\\s,:!.\\-]*",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** "FYI", "cc", "fyi:", "looping in", "+" at the start (whole words). */
    private static final Pattern FYI_START = Pattern.compile("^(?:fyi\\b|cc\\b|looping in\\b|\\+)",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> QUIET = List.of("quiet here", "be quiet", "stay quiet", "quiet in this thread",
            "quiet in this channel", "stop chiming in");
    private static final List<String> UNQUIET = List.of("speak up here", "you can chime in", "unquiet");
    /** A command is short: the command and a few words like "please", "here", "for now". */
    private static final int MAX_COMMAND_WORDS = 7;

    public static Decision decide(Input in) {
        String text = in.rawText() == null ? "" : in.rawText().strip();
        String bot = in.botUserId();
        boolean mentioned = mentions(text, bot) || ("app_mention".equals(in.eventType()) && bot == null);
        if (text.isEmpty()) {
            return new Decision(Action.SILENT, false, mentioned, "r1");
        }
        String leadingMention = stripLeadingMention(text, bot);
        boolean leading = leadingMention != null;
        String nameRest = leading ? null : stripName(text);
        // What is left after "@Zer0" or "Zer0," at the start; null when the message does not start by addressing Zer0.
        String addressedRest = leading ? leadingMention : nameRest;

        if (in.dm()) {
            Action command = command(addressedRest != null ? addressedRest : text);
            if (command != null) {
                return new Decision(command, false, mentioned, "dm");
            }
            return new Decision(Action.REPLY, false, mentioned, "dm");
        }

        String mode = in.channelMode() == null ? "on" : in.channelMode().strip().toLowerCase(Locale.ROOT);
        Action command = addressedRest == null ? null : command(addressedRest);
        if ("off".equals(mode)) {
            return new Decision(Action.OFF, false, mentioned || command != null, "r2");
        }
        if (command != null) {
            boolean channelScope = !in.inThread() || addressedRest.toLowerCase(Locale.ROOT).contains("channel");
            return new Decision(command, channelScope, mentioned, "r3");
        }
        if (leading) {
            if (leadingMention.isBlank()) {
                // A bare tag in a thread asks Zer0 to answer the thread (SMA-247); at the top level, the hint.
                return new Decision(in.inThread() ? Action.REPLY : Action.HINT, false, true, "r4");
            }
            return new Decision(Action.REPLY, false, true, "r4");
        }
        if (mentioned) {
            return new Decision(isFyi(text, bot) ? Action.EYES : Action.JUDGE, false, true, "r5");
        }
        if (nameRest != null) {
            return new Decision(Action.REPLY, false, false, "r6");
        }
        if (USER_MENTION.matcher(text).find()) {
            return new Decision(Action.SILENT, false, false, "r7");
        }
        if (!in.inThread() || !in.zer0Thread()) {
            return new Decision(Action.SILENT, false, false, "r8");
        }
        if (in.followsZer0ReplyToSender() && text.endsWith("?")) {
            return new Decision(Action.REPLY, false, false, "r9");
        }
        if (in.threadQuiet() || "quiet".equals(mode)) {
            return new Decision(Action.SILENT, false, false, "r10");
        }
        return new Decision(Action.JUDGE, false, false, "r11");
    }

    private static boolean mentions(String text, String bot) {
        if (bot == null || bot.isBlank()) {
            return false;
        }
        Matcher m = USER_MENTION.matcher(text);
        while (m.find()) {
            if (m.group(1).equals(bot)) {
                return true;
            }
        }
        return false;
    }

    /** The text after a leading mention of Zer0 (optionally after a greeting), or null when it does not start so. */
    private static String stripLeadingMention(String text, String bot) {
        if (bot == null || bot.isBlank()) {
            return null;
        }
        Matcher m = Pattern.compile("^" + GREETING + "<@" + Pattern.quote(bot) + "(?:\\|[^>]*)?>[\\s,:!.\\-]*",
                Pattern.CASE_INSENSITIVE).matcher(text);
        return m.find() ? text.substring(m.end()).strip() : null;
    }

    /** The text after Zer0's name at the start, or null when the message does not start with it. */
    private static String stripName(String text) {
        Matcher m = NAME_AT_START.matcher(text);
        return m.find() ? text.substring(m.end()).strip() : null;
    }

    private static boolean isFyi(String text, String bot) {
        if (FYI_START.matcher(text).find()) {
            return true;
        }
        return Pattern.compile("\\bcc:?\\s*<@" + Pattern.quote(bot) + "(?:\\|[^>]*)?>[\\s.!]*$",
                Pattern.CASE_INSENSITIVE).matcher(text).find();
    }

    /** QUIET / UNQUIET when the (already addressed) text is a quiet command, else null. */
    static Action command(String rest) {
        String t = rest.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}\\s]", " ").replaceAll("\\s+", " ").strip();
        t = t.replaceFirst("^please ", "");
        if (t.isEmpty() || t.split(" ").length > MAX_COMMAND_WORDS) {
            return null;
        }
        for (String phrase : UNQUIET) {
            if (t.startsWith(phrase)) {
                return Action.UNQUIET;
            }
        }
        for (String phrase : QUIET) {
            if (t.startsWith(phrase)) {
                return Action.QUIET;
            }
        }
        return null;
    }
}
