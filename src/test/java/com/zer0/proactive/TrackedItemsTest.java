package com.zer0.proactive;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.proactive.TrackedItems.Item;
import com.zer0.proactive.TrackedItems.Ref;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Watched items (SMA-191 Phase 9, slice {@code tracking}): references from people's messages and Zer0's own replies,
 * in their original thread with an owner; asks and review requests from the channel brief; nothing guessed.
 */
class TrackedItemsTest extends ProactiveTestBase {

    @Test
    void referencesAreFoundInSlackFormattedTextWithoutRepeatsOrGuesses() {
        List<Ref> refs = TrackedItems.refsIn("see <https://linear.app/smalltech/issue/sma-12/fix-login|SMA-12> and "
                + "https://linear.app/smalltech/issue/SMA-12 again, the card <https://trello.com/c/AbC123xy/7-call-acme|"
                + "Call Acme>, <https://sales0.smalltech.in/companies/7|Acme Corp>, "
                + "https://docs.google.com/document/d/1PricingDoc2027aBcDeFgHiJkLmNoP/edit and "
                + "https://drive.google.com/file/d/1FileIdAbcdefghij/view");
        assertThat(refs).containsExactly(
                new Ref("linear", "SMA-12", "https://linear.app/smalltech/issue/sma-12/fix-login"),
                new Ref("trello", "https://trello.com/c/AbC123xy", "https://trello.com/c/AbC123xy/7-call-acme"),
                new Ref("sales0", "7", "https://sales0.smalltech.in/companies/7"),
                new Ref("gdoc", "https://docs.google.com/document/d/1PricingDoc2027aBcDeFgHiJkLmNoP",
                        "https://docs.google.com/document/d/1PricingDoc2027aBcDeFgHiJkLmNoP"),
                new Ref("gdoc", "https://drive.google.com/file/d/1FileIdAbcdefghij",
                        "https://drive.google.com/file/d/1FileIdAbcdefghij"));
        // Bare identifiers and look-alike links are not references: never guessed.
        assertThat(TrackedItems.refsIn("SMA-12 is like COVID-19 and UTF-8; https://linear.app/x/team/SMA "
                + "https://trello.com/b/Board123/sales https://evil.example/companies/7")).isEmpty();
        assertThat(TrackedItems.refsIn(null)).isEmpty();
        assertThat(TrackedItems.refsIn("  ")).isEmpty();

        assertThat(TrackedItems.isReviewRequest("can you review the pricing PR")).isTrue();
        assertThat(TrackedItems.isReviewRequest("take a look at the deck")).isTrue();
        assertThat(TrackedItems.isReviewRequest("send the November invoices")).isFalse();
    }

    @Test
    void aScanTracksReferencesInTheirThreadWithTheirOwnerAndZer0sOwnResults() {
        String root = ts(Duration.ofDays(3), 1);
        say("C1", root, null, "USAI", "login is broken again <https://linear.app/smalltech/issue/SMA-12|SMA-12>");
        say("C1", ts(Duration.ofDays(3), 2), root, "UVAR", "card for it: https://trello.com/c/Card1234");
        say("C1", ts(Duration.ofDays(3), 3), root, "UVAR", "@Zer0 create an issue for the mobile part");
        zer0Says("C1", ts(Duration.ofDays(3), 4), root,
                "Done: <https://linear.app/smalltech/issue/ENG-301|ENG-301>");
        // A Trello app notification: noise, not a person's reference.
        messages.store(new com.zer0.memory.ChannelMessages.Message("C1", ts(Duration.ofDays(3), 5), null, null,
                "BTRELLO", "bot_message", "Card moved: https://trello.com/c/Noise999"));
        // Older than the first scan window (30 days): left alone.
        say("C1", ts(Duration.ofDays(40), 6), null, "USAI", "https://linear.app/smalltech/issue/OLD-1");

        TrackedItems items = items();
        assertThat(items.scanMessages()).isEqualTo(3);
        List<Item> open = items.open("C1");
        assertThat(open).extracting(Item::kind, Item::ref, Item::threadTs, Item::ownerSlackId).containsExactly(
                org.assertj.core.groups.Tuple.tuple("linear", "SMA-12", root, "USAI"),
                org.assertj.core.groups.Tuple.tuple("trello", "https://trello.com/c/Card1234", root, "UVAR"),
                // Zer0's result: owned by the person it answered.
                org.assertj.core.groups.Tuple.tuple("linear", "ENG-301", root, "UVAR"));
        assertThat(open.getFirst().text("url")).isEqualTo("https://linear.app/smalltech/issue/SMA-12");
        assertThat(open.getFirst().nudges()).isZero();
        assertThat(open.getFirst().closed()).isFalse();

        // Scanning again adds nothing; a later message is picked up; the same issue in another thread keeps the first.
        assertThat(items.scanMessages()).isZero();
        String other = ts(Duration.ofHours(5), 7);
        say("C1", other, null, "UANA", "SMA-12 again? https://linear.app/smalltech/issue/SMA-12 and "
                + "https://linear.app/smalltech/issue/SMA-40");
        assertThat(items.scanMessages()).isEqualTo(2);
        assertThat(items.find("linear", "SMA-12", "C1").orElseThrow().threadTs()).isEqualTo(root);
        assertThat(items.find("linear", "SMA-40", "C1").orElseThrow().threadTs()).isEqualTo(other);
        // Another channel is its own watch.
        say("C2", ts(Duration.ofHours(4), 8), null, "USAI", "https://linear.app/smalltech/issue/SMA-12");
        items.scanMessages();
        assertThat(items.find("linear", "SMA-12", "C2")).isPresent();
        assertThat(jdbc.sql("SELECT count(*) FROM tracked_item").query(Long.class).single()).isEqualTo(5);
    }

    @Test
    void asksFromTheBriefBecomeItemsAndAreClosedWhenTheyLeaveIt() {
        String review = ts(Duration.ofDays(4), 1);
        String deck = ts(Duration.ofDays(3), 2);
        String reply = ts(Duration.ofDays(3), 3);
        String vague = ts(Duration.ofDays(2), 4);
        say("C1", review, null, "UVAR", "<@USAI> can you review the pricing PR?");
        say("C1", deck, null, "UANA", "need the deck");
        say("C1", reply, deck, "UANA", "<@USAI> could you send it by Friday?");
        say("C1", vague, null, "UANA", "someone please check the numbers");
        brief("C1", List.of(
                Map.of("who", "<@UVAR>", "asked", "<@USAI>", "what", "review the pricing PR", "when", "Fri",
                        "thread_ts", review),
                // "asked" is a name: the one person mentioned in that message is the one asked.
                Map.of("who", "Ana", "asked", "Sai", "what", "send the deck", "when", "Mon", "thread_ts", reply),
                // A thread ts Zer0 never stored (made up by the model): skipped.
                Map.of("who", "Ana", "asked", "<@USAI>", "what", "ghost", "when", "Mon", "thread_ts", "999.000001"),
                // Nobody named and nobody mentioned: skipped, never guessed.
                Map.of("who", "Ana", "asked", "someone", "what", "check the numbers", "when", "Tue",
                        "thread_ts", vague)),
                NOW.minus(Duration.ofDays(1)));

        TrackedItems items = items();
        assertThat(items.trackAsks()).isEqualTo(2);
        Item r = items.find("review", review + ":USAI", "C1").orElseThrow();
        assertThat(r.threadTs()).isEqualTo(review);
        assertThat(r.ownerSlackId()).isEqualTo("USAI");
        assertThat(r.text("asker")).isEqualTo("UVAR");
        assertThat(r.text("what")).isEqualTo("review the pricing PR");
        Item a = items.find("ask", reply + ":USAI", "C1").orElseThrow();
        assertThat(a.threadTs()).isEqualTo(deck); // a reply's ask lives in its thread
        assertThat(a.text("asker")).isEqualTo("UANA");
        assertThat(jdbc.sql("SELECT count(*) FROM tracked_item").query(Long.class).single()).isEqualTo(2);

        // Tracking again changes nothing.
        assertThat(items.trackAsks()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM tracked_item").query(Long.class).single()).isEqualTo(2);

        // The next brief no longer lists the review (answered): it is closed; the deck ask stays open.
        brief("C1", List.of(Map.of("who", "Ana", "asked", "Sai", "what", "send the deck", "when", "Mon",
                "thread_ts", reply)), NOW.plus(Duration.ofMinutes(1)));
        items.trackAsks();
        assertThat(items.find("review", review + ":USAI", "C1").orElseThrow().closed()).isTrue();
        assertThat(items.find("ask", reply + ":USAI", "C1").orElseThrow().closed()).isFalse();
    }

    @Test
    void companyNamesMatchOnlyAsWrittenAndNeverCommonWords() {
        String t1 = ts(Duration.ofDays(2), 1);
        String t2 = ts(Duration.ofDays(2), 2);
        String t3 = ts(Duration.ofDays(2), 3);
        String t4 = ts(Duration.ofDays(2), 4);
        say("C1", t1, null, "USAI", "Acme Corp wants a call back");
        say("C1", t2, null, "USAI", "the acme corp deal is just an example"); // not capitalised as in sales0
        say("C1", t3, null, "USAI", "file it in Linear, ping the Sales team on Slack, IBM and Zoom too");
        say("C1", t4, null, "USAI", "Acme Corporation is a different company"); // not a whole word
        Map<String, String> companies = new java.util.LinkedHashMap<>();
        companies.put("7", "Acme Corp");
        companies.put("8", "Linear");
        companies.put("9", "Sales");
        companies.put("10", "slack");
        companies.put("11", "IBM"); // under 4 characters
        companies.put("12", "Zoom");
        TrackedItems items = items();
        assertThat(items.trackCompanyMentions(companies, Map.of())).isEqualTo(1);
        assertThat(items.open("C1")).singleElement().extracting(Item::ref, Item::threadTs).containsExactly("7", t1);
    }

    @Test
    void trackRefusesWhatCannotBeWatched() {
        TrackedItems items = items();
        assertThat(items.track("jira", "X-1", null, "C1", "1.1", "USAI")).isEmpty();
        assertThat(items.track("linear", " ", null, "C1", "1.1", "USAI")).isEmpty();
        assertThat(items.track("linear", "SMA-1", null, "DSAI", "1.1", "USAI")).isEmpty();
        assertThat(items.track("linear", "SMA-1", null, "C1", null, "USAI")).isEmpty();
        assertThat(items.trackAsks("C9")).isZero();
        // An owner learnt later fills an empty one, never replaces one.
        Item first = items.track("linear", "SMA-1", "https://linear.app/x/issue/SMA-1", "C1", "1.1", null)
                .orElseThrow();
        assertThat(first.ownerSlackId()).isNull();
        assertThat(items.track("linear", "SMA-1", null, "C1", "2.2", "UVAR").orElseThrow().ownerSlackId())
                .isEqualTo("UVAR");
        assertThat(items.track("linear", "SMA-1", null, "C1", "3.3", "USAI").orElseThrow())
                .extracting(Item::ownerSlackId, Item::threadTs).containsExactly("UVAR", "1.1");
        // When Slack cannot say who Zer0 is, its replies are not recognised (bot noise, skipped) and the scan goes on.
        zer0Says("C1", ts(Duration.ofHours(1), 9), null, "Done: https://linear.app/smalltech/issue/SMA-77");
        say("C1", ts(Duration.ofHours(1), 10), null, "UANA", "https://linear.app/smalltech/issue/SMA-78");
        assertThat(new TrackedItems(jdbc, briefs, null, clock).scanMessages()).isEqualTo(1);
        assertThat(items.find("linear", "SMA-77", "C1")).isEmpty();
        assertThat(items.find("linear", "SMA-78", "C1")).isPresent();
    }
}
