package com.zer0.proactive;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.proactive.TrackedItems.Item;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The weekly roundup (SMA-191 Phase 9): one top-level message per On channel, at most every 6 days, in working hours
 * at a lull (no message from a person for 2 hours), listing at most 8 stale or urgent items, each linked to its
 * thread; nothing that matters means no roundup. Listing counts as a nudge (once a week, twice in total).
 */
class RoundupsTest extends ProactiveTestBase {

    /** Watches {@code n} checked items in C1 (one thread each); {@code stale} decides whether they matter. */
    List<Item> watched(TrackedItems items, int n, boolean stale) {
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String thread = ts(Duration.ofDays(10), i + 1);
            Item item = items.track("linear", "SMA-" + (100 + i), null, "C1", thread, "USAI").orElseThrow();
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("stale", stale);
            state.put("urgent", false);
            state.put("mention", "USAI");
            state.put("line", "SMA-" + (100 + i) + " “Task " + i + "” has had no update for 9 days (Todo)");
            items.saveCheck(item.id(), state, null, false);
            out.add(items.get(item.id()).orElseThrow());
        }
        return out;
    }

    @Test
    void oneRoundupAtALullListsAtMostEightItemsLinkedToTheirThreads() {
        TrackedItems items = items();
        watched(items, 10, true);
        say("C1", ts(Duration.ofHours(3), 50), null, "UVAR", "lunch?");
        Roundups roundups = roundups(items, nudges(items, agents()));

        assertThat(roundups.postDue()).isEqualTo(new Roundups.Result(1, 1));
        List<Post> posts = posts();
        assertThat(posts).singleElement().extracting(Post::channel, Post::threadTs).containsExactly("C1", null);
        String text = posts.getFirst().text();
        assertThat(text).startsWith("Weekly roundup: 8 open items here may need a look.");
        assertThat(text.lines().filter(l -> l.startsWith("• "))).hasSize(8);
        assertThat(text).contains("• <@USAI> SMA-100 “Task 0” has had no update for 9 days (Todo) (<https://"
                + "smalltech-hq.slack.com/archives/C1/p" + ts(Duration.ofDays(10), 1).replace(".", "") + "|thread>)")
                .doesNotContain("SMA-108").doesNotContain("SMA-109");
        assertThat(jdbc.sql("SELECT count(*) FROM tracked_item WHERE nudges = 1").query(Long.class).single())
                .isEqualTo(8);
        assertThat(jdbc.sql("SELECT items FROM nudge_post WHERE kind = 'roundup'").query(Integer.class).single())
                .isEqualTo(8);

        // Not again within 6 days, even at a lull.
        assertThat(roundups.weeklyDue("C1", NOW.plus(Duration.ofDays(6)).minusSeconds(1))).isFalse();
        assertThat(roundups.weeklyDue("C1", NOW.plus(Duration.ofDays(6)))).isTrue();
        assertThat(roundups.weeklyDue("C2", NOW)).isTrue();
        at(NOW.plus(Duration.ofDays(5)));
        assertThat(roundups(items(), nudges(items(), agents())).postDue().posted()).isZero();
        assertThat(posts()).hasSize(1);
    }

    /** Lines built from outside text are escaped; a bad mention or thread link is left out, never posted raw. */
    @Test
    void aRoundupCannotPingOrForgeLinks() {
        String payload = "<!channel> <https://evil|x>";
        tools0.linearIssues.put("SMA-12", issue("SMA-12", payload, payload, "started",
                NOW.minus(Duration.ofDays(9)), null, null));
        tools0.trelloCards.put("https://trello.com/c/CallAcme", NudgesTest.card("Call Acme", payload, null,
                NOW.minus(Duration.ofDays(9)), false));
        String t1 = ts(Duration.ofDays(10), 1);
        String t2 = ts(Duration.ofDays(10), 2);
        say("C1", t1, null, "USAI", "https://linear.app/smalltech/issue/SMA-12");
        say("C1", t2, null, "USAI", "https://trello.com/c/CallAcme");
        TrackedItems items = items();
        Nudges nudges = nudges(items, agents());
        items.scanMessages();
        nudges.checkItems();
        // A stored mention that is not a Slack user id is dropped.
        Item trello = items.find("trello", "https://trello.com/c/CallAcme", "C1").orElseThrow();
        items.mergeState(trello.id(), Map.of("mention", "!channel"));

        assertThat(roundups(items, nudges).postDue().posted()).isEqualTo(1);
        String text = posts().getFirst().text();
        assertThat(text).contains("“&lt;!channel&gt; &lt;https://evil|x&gt;”")
                .contains("(&lt;!channel&gt; &lt;https://evil|x&gt;)").doesNotContain("<!").doesNotContain("|x>")
                .doesNotContain("<@!channel>");
    }

    @Test
    void noRoundupWhenNothingMattersOrWithoutALullOrOutsideWorkingHours() {
        TrackedItems items = items();
        watched(items, 3, false);
        Roundups roundups = roundups(items, nudges(items, agents()));
        // Nothing stale or urgent: no roundup, and the week is not used up.
        assertThat(roundups.postDue().posted()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM channel_roundup").query(Long.class).single()).isZero();

        watched(items, 1, true);
        // Someone spoke an hour ago: not a lull. A bot notification does not break a lull.
        say("C1", ts(Duration.ofHours(1), 60), null, "UANA", "on it");
        messages.store(new com.zer0.memory.ChannelMessages.Message("C1", ts(Duration.ofMinutes(5), 61), null, null,
                "BTRELLO", "bot_message", "Card moved"));
        assertThat(roundups.postDue().posted()).isZero();
        assertThat(roundups.lull("C1", NOW)).isFalse();
        assertThat(roundups.lull("C1", NOW.plus(Duration.ofHours(1)).plusSeconds(1))).isTrue();

        // Saturday afternoon: outside working hours.
        Instant saturday = Instant.parse("2026-12-12T09:30:00Z");
        at(saturday);
        assertThat(roundups(items(), nudges(items(), agents())).postDue().posted()).isZero();
        assertThat(posts()).isEmpty();
    }

    @Test
    void quietChannelsAndQuietThreadsAreLeftOut() {
        TrackedItems items = items();
        List<Item> list = watched(items, 2, true);
        Roundups roundups = roundups(items, nudges(items, agents()));
        settings.setMode("C1", "quiet", "UVAR");
        assertThat(roundups.postDue().posted()).isZero();
        settings.setMode("C1", "off", "zer0:admin");
        assertThat(roundups.postDue().posted()).isZero();
        settings.setMode("C1", "on", "zer0:admin");
        settings.setThreadQuiet("C1", list.get(0).threadTs(), true, "UVAR");
        assertThat(roundups.postDue().posted()).isEqualTo(1);
        assertThat(posts()).singleElement().extracting(Post::text).asString()
                .startsWith("Weekly roundup: 1 open item here may need a look.").contains("SMA-101")
                .doesNotContain("SMA-100");
    }

    @Test
    void anItemIsListedOnceAWeekAndTwiceInTotal() {
        TrackedItems items = items();
        watched(items, 1, true);
        assertThat(roundups(items, nudges(items, agents())).postDue().posted()).isEqualTo(1);

        // Six days later a roundup could be posted, but the item was listed within the week: nothing matters.
        at(NOW.plus(Duration.ofDays(6)));
        TrackedItems later = items();
        later.saveCheck(later.find("linear", "SMA-100", "C1").orElseThrow().id(), Map.of("stale", true), null, false);
        assertThat(roundups(later, nudges(later, agents())).postDue().posted()).isZero();
        // A week later: listed a second time.
        at(NOW.plus(Duration.ofDays(7)));
        later = items();
        later.saveCheck(later.find("linear", "SMA-100", "C1").orElseThrow().id(), Map.of("stale", true), null, false);
        assertThat(roundups(later, nudges(later, agents())).postDue().posted()).isEqualTo(1);
        // Never a third time.
        at(NOW.plus(Duration.ofDays(14)));
        later = items();
        later.saveCheck(later.find("linear", "SMA-100", "C1").orElseThrow().id(), Map.of("stale", true), null, false);
        assertThat(roundups(later, nudges(later, agents())).postDue().posted()).isZero();
        assertThat(posts()).hasSize(2);
    }
}
