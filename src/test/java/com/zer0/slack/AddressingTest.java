package com.zer0.slack;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.slack.Addressing.Action;
import com.zer0.slack.Addressing.Decision;
import com.zer0.slack.Addressing.Input;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The addressing rules of spec/slack-teammate.md › "When Zer0 replies", one test per rule and the Dec 2 cases. */
class AddressingTest {

    static final String BOT = "UZER0";

    /** A message in a thread Zer0 has posted in, channel on, thread not quiet. */
    static Input inZer0Thread(String text) {
        return new Input("message", false, BOT, text, true, true, false, "on", false);
    }

    static Input topLevel(String text) {
        return new Input("message", false, BOT, text, false, false, false, "on", false);
    }

    static Input mention(String text, boolean inThread) {
        return new Input("app_mention", false, BOT, text, inThread, inThread, false, "on", false);
    }

    static Decision decide(Input in) {
        return Addressing.decide(in);
    }

    // DMs

    @Test
    void everyDmMessageGetsAReply() {
        Decision d = decide(new Input("message", true, BOT, "are you working?", false, false, false, "on", false));
        assertThat(d.action()).isEqualTo(Action.REPLY);
        assertThat(d.rule()).isEqualTo("dm");
        assertThat(d.mentioned()).isFalse();
    }

    @Test
    void aDmIsNeverSilencedByAQuietChannelModeOrOff() {
        assertThat(decide(new Input("message", true, BOT, "thanks", true, true, false, "off", true)).action())
                .isEqualTo(Action.REPLY);
    }

    @Test
    void aQuietCommandInADmIsRecognisedWithRuleDmSoTheHandlerOnlyAnswersTheDmNote() {
        Decision d = decide(new Input("message", true, BOT, "be quiet", false, false, false, "on", false));
        assertThat(d.action()).isEqualTo(Action.QUIET);
        assertThat(d.rule()).isEqualTo("dm");
    }

    // r1: nothing to decide on

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void anEmptyMessageIsSilent(String text) {
        Decision d = decide(inZer0Thread(text));
        assertThat(d.action()).isEqualTo(Action.SILENT);
        assertThat(d.rule()).isEqualTo("r1");
    }

    @Test
    void aNullTextIsSilentNotACrash() {
        assertThat(decide(inZer0Thread(null)).action()).isEqualTo(Action.SILENT);
        assertThat(decide(new Input(null, false, null, null, false, false, false, null, false)).action())
                .isEqualTo(Action.SILENT);
    }

    // r2: Off

    @Test
    void offChannelIsOffAndMarksAMentionForThePrivateNote() {
        Decision tagged = decide(new Input("app_mention", false, BOT, "<@UZER0> refund window?", false, false, false,
                "off", false));
        assertThat(tagged.action()).isEqualTo(Action.OFF);
        assertThat(tagged.mentioned()).isTrue();
        assertThat(tagged.rule()).isEqualTo("r2");

        Decision untagged = decide(new Input("message", false, BOT, "and annual?", true, true, true, "off", false));
        assertThat(untagged.action()).isEqualTo(Action.OFF);
        assertThat(untagged.mentioned()).isFalse();
    }

    @Test
    void aQuietCommandByNameInAnOffChannelAlsoGetsThePrivateNote() {
        Decision d = decide(new Input("message", false, BOT, "Zer0, quiet here", true, true, false, "off", false));
        assertThat(d.action()).isEqualTo(Action.OFF);
        assertThat(d.mentioned()).isTrue();
    }

    @Test
    void channelModeIsCaseInsensitive() {
        assertThat(decide(new Input("message", false, BOT, "hi all", false, false, false, "OFF", false)).action())
                .isEqualTo(Action.OFF);
    }

    // r3: quiet commands

    @Test
    void quietByNameInAThreadQuietsTheThread() {
        Decision d = decide(inZer0Thread("Zer0, quiet here"));
        assertThat(d.action()).isEqualTo(Action.QUIET);
        assertThat(d.channelScope()).isFalse();
        assertThat(d.rule()).isEqualTo("r3");
    }

    @Test
    void quietByMentionAtTopLevelQuietsTheChannel() {
        Decision d = decide(mention("<@UZER0> stop chiming in", false));
        assertThat(d.action()).isEqualTo(Action.QUIET);
        assertThat(d.channelScope()).isTrue();
        assertThat(d.mentioned()).isTrue();
    }

    @Test
    void quietInAThreadThatSaysChannelQuietsTheChannel() {
        Decision d = decide(inZer0Thread("zer0: quiet in this channel please"));
        assertThat(d.action()).isEqualTo(Action.QUIET);
        assertThat(d.channelScope()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Zer0, be quiet", "ZER0 STAY QUIET.", "hey zer0, quiet in this thread", "@Zer0 quiet here!",
            "docs0, please be quiet", "zero: stop chiming in"})
    void quietCommandVariants(String text) {
        assertThat(decide(inZer0Thread(text)).action()).isEqualTo(Action.QUIET);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Zer0, speak up here", "<@UZER0> you can chime in", "zer0 you can chime in here",
            "Zer0, unquiet"})
    void unquietCommandVariants(String text) {
        Decision d = decide(inZer0Thread(text));
        assertThat(d.action()).isEqualTo(Action.UNQUIET);
        assertThat(d.rule()).isEqualTo("r3");
    }

    @Test
    void anUnaddressedQuietPhraseIsNotACommand() {
        Decision d = decide(inZer0Thread("be quiet, Vartika is presenting"));
        assertThat(d.action()).isEqualTo(Action.JUDGE);
    }

    @Test
    void aQuestionThatMentionsQuietIsNotACommand() {
        Decision d = decide(inZer0Thread("Zer0, why did you stay quiet yesterday when Sai asked about refunds?"));
        assertThat(d.action()).isEqualTo(Action.REPLY);
        assertThat(d.rule()).isEqualTo("r6");
    }

    // r4: leading mention

    @Test
    void aLeadingMentionIsAReply() {
        Decision d = decide(mention("<@UZER0> how long do monthly customers have for a refund?", false));
        assertThat(d.action()).isEqualTo(Action.REPLY);
        assertThat(d.mentioned()).isTrue();
        assertThat(d.rule()).isEqualTo("r4");
    }

    @Test
    void aLeadingMentionWithALabelIsAReply() {
        assertThat(decide(mention("<@UZER0|zer0> are you connected?", false)).action()).isEqualTo(Action.REPLY);
    }

    @Test
    void aLeadingMentionInAQuietThreadIsStillAReply() {
        Input in = new Input("app_mention", false, BOT, "<@UZER0> what about annual plans?", true, true, false, "quiet",
                true);
        assertThat(decide(in).action()).isEqualTo(Action.REPLY);
    }

    @Test
    void aBareMentionAtTopLevelGetsTheHint() {
        Decision d = decide(mention("  <@UZER0>  ", false));
        assertThat(d.action()).isEqualTo(Action.HINT);
        assertThat(d.rule()).isEqualTo("r4");
    }

    @Test
    void aBareMentionInAThreadGetsAReply() {
        assertThat(decide(mention("<@UZER0>", true)).action()).isEqualTo(Action.REPLY);
    }

    // r5: mention elsewhere

    @ParameterizedTest
    @ValueSource(strings = {"FYI <@UZER0>", "fyi: <@UZER0> see above", "cc <@UZER0>", "CC: <@UZER0>",
            "looping in <@UZER0>", "+ <@UZER0>", "+<@UZER0>", "the numbers are in the sheet cc <@UZER0>"})
    void anFyiTagIsEyesOnly(String text) {
        Decision d = decide(mention(text, true));
        assertThat(d.action()).isEqualTo(Action.EYES);
        assertThat(d.mentioned()).isTrue();
        assertThat(d.rule()).isEqualTo("r5");
    }

    @Test
    void aPassingTagThatIsNotAnFyiIsJudged() {
        Decision d = decide(mention("<@UVAR> the numbers are in the sheet <@UZER0>", true));
        assertThat(d.action()).isEqualTo(Action.JUDGE);
        assertThat(d.mentioned()).isTrue();
        assertThat(d.rule()).isEqualTo("r5");
    }

    @Test
    void aPassingTagOutsideZer0sThreadsIsStillJudged() {
        assertThat(decide(mention("can someone ask <@UZER0> about this", false)).action()).isEqualTo(Action.JUDGE);
    }

    @Test
    void wordsStartingWithCcOrFyiAreNotFyiTags() {
        assertThat(decide(mention("ccleaner broke again, <@UZER0> any docs?", true)).action())
                .isEqualTo(Action.JUDGE);
    }

    // r6: name at the start

    @ParameterizedTest
    @ValueSource(strings = {"Zer0, what's the refund window?", "zer0 refund window", "@Zer0 refund window?",
            "docs0: refund window", "zero, refund window?", "Zero: refund window", "hey Zer0 refund window",
            "hi, zer0, refund window", "ok zer0 thanks, and annual?"})
    void nameAtTheStartIsAReply(String text) {
        Decision d = decide(topLevel(text));
        assertThat(d.action()).isEqualTo(Action.REPLY);
        assertThat(d.rule()).isEqualTo("r6");
        assertThat(d.mentioned()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"zero chance this ships today", "Zer0's answer was wrong", "zer0x is a product",
            "I asked Zer0 earlier"})
    void nameNotAsAnAddressIsNotAReply(String text) {
        assertThat(decide(topLevel(text)).action()).isEqualTo(Action.SILENT);
    }

    // r7: another person tagged

    @Test
    void taggingSomeoneElseIsSilentEvenInZer0sThread() {
        Decision d = decide(new Input("message", false, BOT, "FYI <@UVAR>", true, true, true, "on", false));
        assertThat(d.action()).isEqualTo(Action.SILENT);
        assertThat(d.rule()).isEqualTo("r7");
    }

    // r8: outside Zer0's threads

    @Test
    void aTopLevelMessageIsSilent() {
        Decision d = decide(topLevel("what's the refund window?"));
        assertThat(d.action()).isEqualTo(Action.SILENT);
        assertThat(d.rule()).isEqualTo("r8");
    }

    @Test
    void aThreadZer0HasNotPostedInIsSilent() {
        Decision d = decide(new Input("message", false, BOT, "what's the refund window?", true, false, false, "on",
                false));
        assertThat(d.action()).isEqualTo(Action.SILENT);
        assertThat(d.rule()).isEqualTo("r8");
    }

    // r9: a question right after Zer0's reply to the same person

    @Test
    void aQuestionRightAfterZer0sReplyToTheSenderIsAReplyWithoutJudging() {
        Decision d = decide(new Input("message", false, BOT, "and for annual plans?", true, true, true, "on", false));
        assertThat(d.action()).isEqualTo(Action.REPLY);
        assertThat(d.rule()).isEqualTo("r9");
    }

    @Test
    void r9AppliesEvenInAQuietThreadBecauseItIsAsked() {
        Decision d = decide(new Input("message", false, BOT, "and for annual plans? ", true, true, true, "quiet", true));
        assertThat(d.action()).isEqualTo(Action.REPLY);
    }

    @Test
    void aStatementRightAfterZer0sReplyIsJudged() {
        Decision d = decide(new Input("message", false, BOT, "what about annual plans then", true, true, true, "on",
                false));
        assertThat(d.action()).isEqualTo(Action.JUDGE);
        assertThat(d.rule()).isEqualTo("r11");
        assertThat(d.mentioned()).isFalse();
    }

    // r10: quiet

    @Test
    void aQuietThreadIsSilentWithoutJudging() {
        Decision d = decide(new Input("message", false, BOT, "what about annual plans then", true, true, false, "on",
                true));
        assertThat(d.action()).isEqualTo(Action.SILENT);
        assertThat(d.rule()).isEqualTo("r10");
    }

    @Test
    void aQuietChannelIsSilentWithoutJudging() {
        Decision d = decide(new Input("message", false, BOT, "what about annual plans then", true, true, false,
                "quiet", false));
        assertThat(d.action()).isEqualTo(Action.SILENT);
        assertThat(d.rule()).isEqualTo("r10");
    }

    // r11 and the Dec 2 cases

    @Test
    void thanksSaiInZer0sThreadIsJudgedNotAnswered() {
        Decision d = decide(inZer0Thread("Thanks Sai"));
        assertThat(d.action()).isEqualTo(Action.JUDGE);
        assertThat(d.rule()).isEqualTo("r11");
    }

    @Test
    void thisTooIsJudged() {
        assertThat(decide(inZer0Thread("This too. Not bad I would say")).action()).isEqualTo(Action.JUDGE);
    }

    @Test
    void aMissingChannelModeMeansOn() {
        Decision d = decide(new Input("message", false, BOT, "Thanks Sai", true, true, false, null, false));
        assertThat(d.action()).isEqualTo(Action.JUDGE);
    }
}
