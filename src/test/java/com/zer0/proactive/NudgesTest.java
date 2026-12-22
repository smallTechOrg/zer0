package com.zer0.proactive;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.zer0.mcp.AgentRegistry;
import com.zer0.proactive.TrackedItems.Item;
import com.zer0.support.FakeMcpServer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Nudges (SMA-191 Phase 9, slice {@code nudges}): rules and templates, no model. Facts from tools0
 * {@code linear_get_issue} / {@code trello_get_card} and sales0 {@code due_follow_ups} called as the item's owner, and
 * from stored threads. Urgent items are nudged in their original thread, mentioning the assignee; at most once a week
 * and twice in total; never in quiet threads or quiet / Off channels. Without tools0's read tools, Linear and Trello
 * items are tracked but not checked, and the rest still works.
 */
class NudgesTest extends ProactiveTestBase {

    static final String SALES_DUE = """
            {"total":1,"truncated":false,"overdue_total":1,"due_today_total":0,
             "overdue":[{"id":3,"company_id":7,"company":"Acme Corp","who":"Acme Corp","kind":"Call",
               "due_on":"2026-12-08","overdue":true,"assignee":"Sai",
               "url":"https://sales0.smalltech.in/companies/7"}],
             "due_today":[]}""";

    List<FakeMcpServer.Call> calls(FakeMcpServer server, String tool) {
        return server.calls.stream().filter(c -> c.tool().equals(tool)).toList();
    }

    static JsonObject card(String title, String list, String due, Instant lastActivity, boolean closed,
            String... memberEmails) {
        JsonObject o = new JsonObject();
        o.addProperty("title", title);
        o.addProperty("url", "https://trello.com/c/" + title.replace(" ", ""));
        o.addProperty("list", list);
        o.addProperty("closed", closed);
        if (due != null) {
            o.addProperty("due", due);
        }
        o.addProperty("due_complete", false);
        JsonArray emails = new JsonArray();
        for (String e : memberEmails) {
            emails.add(e);
        }
        o.add("member_emails", emails);
        o.addProperty("last_activity", lastActivity.toString());
        return o;
    }

    /** The gate case: tools0 without linear_get_issue / trello_get_card. */
    @Test
    void skipsLinearAndTrelloWhenToolsAbsent() {
        tools0.withoutGetTools(true);
        // Both would be urgent if Zer0 could see them; it cannot, so it must not guess.
        tools0.linearIssues.put("SMA-13", issue("SMA-13", "Login on mobile", "In Progress", "started",
                NOW.minus(Duration.ofDays(20)), "2026-12-08", "sai@smalltech.in"));
        tools0.trelloCards.put("https://trello.com/c/Card1234", card("Call Acme", "Doing", "2026-12-08T10:00:00Z",
                NOW.minus(Duration.ofDays(20)), false));
        sales0.dueFollowUps = json(SALES_DUE);

        String bug = ts(Duration.ofDays(3), 1);
        say("C1", bug, null, "USAI", "login bug <https://linear.app/smalltech/issue/SMA-13|SMA-13>, card "
                + "https://trello.com/c/Card1234");
        String acme = ts(Duration.ofDays(2), 2);
        say("C1", acme, null, "USAI", "Acme Corp wants a call back, I'll handle it");
        String ask = ts(Duration.ofDays(6).plusMinutes(1), 3); // Thursday 3 Dec, 14:59 IST
        say("C1", ask, null, "UVAR", "<@USAI> can you send the Q4 numbers?");
        brief("C1", List.of(Map.of("who", "<@UVAR>", "asked", "<@USAI>", "what", "send the Q4 numbers", "when",
                "Thu", "thread_ts", ask)), NOW.minus(Duration.ofHours(1)));

        TrackedItems items = items();
        AgentRegistry agents = agents();
        Nudges nudges = nudges(items, agents);
        assertThat(nudges.offered("tools0", "linear_get_issue")).isFalse();
        assertThat(nudges.offered("tools0", "trello_get_card")).isFalse();
        assertThat(nudges.offered("sales0", "due_follow_ups")).isTrue();

        items.scanMessages();
        items.trackAsks();
        Nudges.CheckResult checked = nudges.checkItems();
        Nudges.PostResult urgent = nudges.postUrgent();
        Roundups.Result roundup = roundups(items, nudges).postDue();

        // The references are still tracked, but never checked: no call, no state, no error.
        Item linear = items.find("linear", "SMA-13", "C1").orElseThrow();
        Item trello = items.find("trello", "https://trello.com/c/Card1234", "C1").orElseThrow();
        for (Item i : List.of(linear, trello)) {
            assertThat(i.closed()).isFalse();
            assertThat(i.lastChecked()).isNull();
            assertThat(i.nudges()).isZero();
        }
        assertThat(calls(tools0, "linear_get_issue")).isEmpty();
        assertThat(calls(tools0, "trello_get_card")).isEmpty();
        assertThat(checked.skipped()).isEqualTo(2);
        assertThat(checked.discovered()).isEqualTo(1);

        // The overdue sales0 follow-up is nudged in its thread, mentioning the assignee, as Sai.
        assertThat(calls(sales0, "due_follow_ups")).isNotEmpty()
                .allSatisfy(c -> assertThat(c.identity()).isNotBlank());
        assertThat(urgent.posted()).isEqualTo(1);
        List<Post> posts = posts();
        assertThat(posts).hasSize(2);
        assertThat(posts.get(0)).isEqualTo(new Post("C1", acme,
                "<@USAI> <https://sales0.smalltech.in/companies/7|Acme Corp>: the follow-up (Call) was due 8 Dec. "
                        + "Still on?"));
        // The unanswered ask is nudged in the weekly roundup (not urgent: no due date).
        assertThat(roundup.posted()).isEqualTo(1);
        assertThat(posts.get(1).threadTs()).isNull();
        assertThat(posts.get(1).text()).startsWith("Weekly roundup: 1 open item here may need a look.")
                .contains("<@USAI> <@UVAR> asked “send the Q4 numbers” 4 working days ago, no reply yet")
                .contains("|thread>)");
        assertThat(posts).noneMatch(p -> p.text().contains("SMA-13") || p.text().contains("trello"));
        assertThat(jdbc.sql("SELECT kind FROM nudge_post ORDER BY id").query(String.class).list())
                .containsExactly("nudge", "roundup");
    }

    @Test
    void linearAndTrelloItemsFollowTheStaleAndUrgentRulesAsTheirOwner() {
        tools0.linearIssues.put("SMA-12", issue("SMA-12", "Fix login", "In Progress", "started",
                NOW.minus(Duration.ofDays(9)), null, null));
        tools0.linearIssues.put("SMA-13", issue("SMA-13", "Login on mobile", "In Progress", "started",
                NOW.minus(Duration.ofDays(1)), "2026-12-08", "sai@smalltech.in"));
        tools0.linearIssues.put("SMA-14", issue("SMA-14", "Old bug", "Done", "completed",
                NOW.minus(Duration.ofDays(30)), "2026-11-01", null));
        tools0.trelloCards.put("https://trello.com/c/CallAcme", card("Call Acme", "Doing", "2026-12-09T12:00:00Z",
                NOW.minus(Duration.ofDays(1)), false, "vartika@smalltech.in"));
        tools0.trelloCards.put("https://trello.com/c/Shipped1", card("Shipped 1", "Done", "2026-12-01T12:00:00Z",
                NOW.minus(Duration.ofDays(9)), false));

        String t1 = ts(Duration.ofDays(5), 1);
        String t2 = ts(Duration.ofDays(4), 2);
        String t3 = ts(Duration.ofDays(4), 3);
        say("C1", t1, null, "USAI", "https://linear.app/smalltech/issue/SMA-12 and "
                + "https://linear.app/smalltech/issue/SMA-14");
        say("C1", t2, null, "USAI", "mobile: <https://linear.app/smalltech/issue/SMA-13|SMA-13>");
        say("C1", t3, null, "USAI", "cards https://trello.com/c/CallAcme https://trello.com/c/Shipped1");
        // An owner who is not linked to Zer0: Zer0 cannot act as them, so the item is skipped.
        say("C1", ts(Duration.ofDays(4), 4), null, "UVAR", "https://linear.app/smalltech/issue/SMA-50");
        // An issue tools0 does not know: a tool error, skipped.
        say("C1", ts(Duration.ofDays(4), 5), null, "USAI", "https://linear.app/smalltech/issue/SMA-404");

        TrackedItems items = items();
        Nudges nudges = nudges(items, agents());
        items.scanMessages();
        Nudges.CheckResult checked = nudges.checkItems();
        assertThat(checked).isEqualTo(new Nudges.CheckResult(5, 2, 2, 0));
        assertThat(calls(tools0, "linear_get_issue")).extracting(c -> c.arguments().get("issue").getAsString())
                .containsExactlyInAnyOrder("SMA-12", "SMA-13", "SMA-14", "SMA-404");
        assertThat(tools0.calls).allSatisfy(c -> assertThat(c.identity()).isNotBlank());

        Item stale = items.find("linear", "SMA-12", "C1").orElseThrow();
        assertThat(stale.flag("stale")).isTrue();
        assertThat(stale.flag("urgent")).isFalse();
        assertThat(Nudges.nudgeText(stale)).isEqualTo("<@USAI> <https://linear.app/smalltech/issue/SMA-12|SMA-12> "
                + "“Fix login” has had no update for 9 days (In Progress). Still on?");
        assertThat(items.find("linear", "SMA-14", "C1").orElseThrow().closed()).isTrue();
        assertThat(items.find("trello", "https://trello.com/c/Shipped1", "C1").orElseThrow().closed()).isTrue();
        assertThat(items.find("linear", "SMA-50", "C1").orElseThrow().lastChecked()).isNull();
        assertThat(items.find("linear", "SMA-404", "C1").orElseThrow().lastChecked()).isNull();

        Nudges.PostResult posted = nudges.postUrgent();
        assertThat(posted.posted()).isEqualTo(2);
        assertThat(posts()).containsExactly(
                new Post("C1", t2, "<@USAI> <https://linear.app/smalltech/issue/SMA-13|SMA-13> “Login on mobile” "
                        + "was due 8 Dec (In Progress). Still on?"),
                // Vartika is not linked, so the owner is mentioned.
                new Post("C1", t3, "<@USAI> <https://trello.com/c/CallAcme|“Call Acme”> is due today (Doing). "
                        + "Still on?"));
        assertThat(items.find("linear", "SMA-13", "C1").orElseThrow().nudges()).isEqualTo(1);
        assertThat(items.find("linear", "SMA-12", "C1").orElseThrow().nudges()).isZero();
    }

    @Test
    void anItemIsNudgedAtMostOnceAWeekAndTwiceInTotal() {
        tools0.linearIssues.put("SMA-13", issue("SMA-13", "Login on mobile", "In Progress", "started",
                NOW.minus(Duration.ofDays(1)), "2026-12-08", null));
        String t = ts(Duration.ofDays(2), 1);
        say("C1", t, null, "USAI", "https://linear.app/smalltech/issue/SMA-13");
        TrackedItems items = items();
        AgentRegistry agents = agents();
        items.scanMessages();
        Nudges nudges = nudges(items, agents);
        nudges.checkItems();
        assertThat(nudges.postUrgent().posted()).isEqualTo(1);
        assertThat(nudges.postUrgent().posted()).isZero();

        // Six days later: still within the week.
        at(NOW.plus(Duration.ofDays(6)));
        nudges = nudges(items = items(), agents);
        nudges.checkItems();
        assertThat(nudges.postUrgent().posted()).isZero();
        // A week later: the second nudge.
        at(NOW.plus(Duration.ofDays(7)));
        nudges = nudges(items = items(), agents);
        nudges.checkItems();
        assertThat(nudges.postUrgent().posted()).isEqualTo(1);
        // Two weeks later: never a third.
        at(NOW.plus(Duration.ofDays(14)));
        nudges = nudges(items = items(), agents);
        nudges.checkItems();
        assertThat(nudges.postUrgent().posted()).isZero();
        assertThat(posts()).hasSize(2).allMatch(p -> t.equals(p.threadTs()));
        assertThat(items.find("linear", "SMA-13", "C1").orElseThrow().nudges()).isEqualTo(2);
    }

    @Test
    void quietThreadsAndQuietOrOffChannelsGetNoNudges() {
        tools0.linearIssues.put("SMA-13", issue("SMA-13", "Login on mobile", "In Progress", "started",
                NOW.minus(Duration.ofDays(1)), "2026-12-09", null));
        String t = ts(Duration.ofDays(2), 1);
        say("C1", t, null, "USAI", "https://linear.app/smalltech/issue/SMA-13");
        TrackedItems items = items();
        Nudges nudges = nudges(items, agents());
        items.scanMessages();
        nudges.checkItems();

        settings.setThreadQuiet("C1", t, true, "UVAR");
        assertThat(nudges.postUrgent()).isEqualTo(new Nudges.PostResult(0, 1));
        settings.setThreadQuiet("C1", t, false, "UVAR");
        settings.setMode("C1", "quiet", "UVAR");
        assertThat(nudges.postUrgent().posted()).isZero();
        settings.setMode("C1", "off", "zer0:admin");
        assertThat(nudges.postUrgent().posted()).isZero();
        assertThat(posts()).isEmpty();

        settings.setMode("C1", "on", "zer0:admin");
        assertThat(nudges.postUrgent().posted()).isEqualTo(1);
        assertThat(posts()).singleElement().extracting(Post::threadTs).isEqualTo(t);
        assertThat(posts().getFirst().text()).contains("is due today");
    }

    static final String PAYLOAD = "<!channel> <https://evil|x>";

    /** Outside text (titles, lists, names) is escaped; only plain https URLs become links. */
    @Test
    void outsideTextCannotPingOrForgeLinks() {
        tools0.linearIssues.put("SMA-13", issue("SMA-13", PAYLOAD, "In <!here> Progress", "started",
                NOW.minus(Duration.ofDays(1)), "2026-12-08", null));
        JsonObject forged = issue("SMA-15", "Forged url", "Todo", "unstarted", NOW.minus(Duration.ofDays(1)),
                "2026-12-08", null);
        forged.addProperty("url", "https://linear.app/smalltech/issue/SMA-15|evil>");
        tools0.linearIssues.put("SMA-15", forged);
        tools0.trelloCards.put("https://trello.com/c/CallAcme", card("Call Acme", PAYLOAD, "2026-12-09T12:00:00Z",
                NOW.minus(Duration.ofDays(1)), false));
        sales0.dueFollowUps = json("""
                {"total":1,"truncated":false,"overdue_total":1,"due_today_total":0,
                 "overdue":[{"id":3,"company_id":7,"company":"<!channel> <https://evil|x>","kind":"<!everyone>",
                   "due_on":"2026-12-08","overdue":true,"assignee":"<!subteam^S1|devs>",
                   "url":"https://sales0.smalltech.in/companies/7>x"}],
                 "due_today":[]}""");
        String t1 = ts(Duration.ofDays(2), 1);
        String t2 = ts(Duration.ofDays(2), 2);
        String t3 = ts(Duration.ofDays(2), 3);
        String t4 = ts(Duration.ofDays(2), 4);
        say("C1", t1, null, "USAI", "https://linear.app/smalltech/issue/SMA-13");
        say("C1", t2, null, "USAI", "https://linear.app/smalltech/issue/SMA-15");
        say("C1", t3, null, "USAI", "https://trello.com/c/CallAcme");
        say("C2", t4, null, "USAI", "https://sales0.smalltech.in/companies/7");
        String ask = ts(Duration.ofDays(6).plusMinutes(1), 5);
        say("C1", ask, null, "UVAR", "<@USAI> can you check this?");
        // The brief's text is already Slack-escaped: escaped once, never twice.
        brief("C1", List.of(Map.of("who", "<@UVAR>", "asked", "<@USAI>", "what",
                "check &lt;!channel&gt; &amp; <https://evil|x>", "when", "Thu", "thread_ts", ask)),
                NOW.minus(Duration.ofHours(1)));

        TrackedItems items = items();
        Nudges nudges = nudges(items, agents());
        items.scanMessages();
        items.trackAsks();
        nudges.checkItems();

        String linear = Nudges.nudgeText(items.find("linear", "SMA-13", "C1").orElseThrow());
        assertThat(linear).isEqualTo("<@USAI> <https://linear.app/smalltech/issue/SMA-13|SMA-13> “&lt;!channel&gt; "
                + "&lt;https://evil|x&gt;” was due 8 Dec (In &lt;!here&gt; Progress). Still on?");
        String forgedText = Nudges.nudgeText(items.find("linear", "SMA-15", "C1").orElseThrow());
        assertThat(forgedText).startsWith("<@USAI> SMA-15 “Forged url”").doesNotContain("<http");
        String trello = Nudges.nudgeText(items.find("trello", "https://trello.com/c/CallAcme", "C1").orElseThrow());
        assertThat(trello).isEqualTo("<@USAI> <https://trello.com/c/CallAcme|“Call Acme”> is due today "
                + "(&lt;!channel&gt; &lt;https://evil|x&gt;). Still on?");
        String sales = Nudges.nudgeText(items.find("sales0", "7", "C2").orElseThrow());
        assertThat(sales).isEqualTo("<@USAI> &lt;!channel&gt; &lt;https://evil|x&gt;: the follow-up "
                + "(&lt;!everyone&gt;) was due 8 Dec, assigned to &lt;!subteam^S1|devs&gt;. Still on?");
        Item asked = items.find("ask", ask + ":USAI", "C1").orElseThrow();
        assertThat(asked.text("line")).isEqualTo("<@UVAR> asked “check &lt;!channel&gt; &amp; "
                + "&lt;https://evil|x&gt;” 4 working days ago, no reply yet");

        assertThat(nudges.postUrgent().posted()).isEqualTo(4);
        assertThat(posts()).hasSize(4).allSatisfy(p -> assertThat(p.text()).doesNotContain("<!")
                .doesNotContain("|x>").doesNotContain("<https://evil").doesNotContain("&amp;lt;"));
        assertThat(posts()).extracting(Post::text).contains(linear, forgedText, trello, sales);
    }

    @Test
    void anAskIsStaleAfterTwoWorkingDaysAndClosedOnceTheAskedPersonReplies() {
        String ask = ts(Duration.ofDays(1).plusMinutes(1), 1); // Tuesday 14:59 IST: one working day so far
        say("C1", ask, null, "UVAR", "<@USAI> please review the pricing PR");
        brief("C1", List.of(Map.of("who", "<@UVAR>", "asked", "<@USAI>", "what", "review the pricing PR", "when",
                "Tue", "thread_ts", ask)), NOW.minus(Duration.ofHours(1)));
        TrackedItems items = items();
        items.trackAsks();
        nudges(items, agents()).checkItems();
        Item review = items.find("review", ask + ":USAI", "C1").orElseThrow();
        assertThat(review.flag("stale")).isFalse();
        assertThat(review.text("working_days")).isEqualTo("1");

        at(NOW.plus(Duration.ofDays(1)));
        items = items();
        nudges(items, agents()).checkItems();
        assertThat(items.find("review", ask + ":USAI", "C1").orElseThrow().flag("stale")).isTrue();

        // Sai replies in the thread: the ask is closed at the next check, and never nudged.
        say("C1", ts(Duration.ofHours(-25), 2), ask, "USAI", "done, looks good");
        at(NOW.plus(Duration.ofDays(1)).plus(Duration.ofHours(5)));
        items = items();
        nudges(items, agents()).checkItems();
        assertThat(items.find("review", ask + ":USAI", "C1").orElseThrow().closed()).isTrue();
        // Asks never go to the tools: no agent was called.
        assertThat(tools0.calls).isEmpty();
    }

    @Test
    void workingHoursAreMondayToFridayFromNineThirtyToSevenInKolkata() {
        assertThat(Nudges.workingHours(NOW)).isTrue(); // Wed 15:00 IST
        assertThat(Nudges.workingHours(Instant.parse("2026-12-09T03:59:00Z"))).isFalse(); // 09:29 IST
        assertThat(Nudges.workingHours(Instant.parse("2026-12-09T04:00:00Z"))).isTrue(); // 09:30 IST
        assertThat(Nudges.workingHours(Instant.parse("2026-12-09T13:29:00Z"))).isTrue(); // 18:59 IST
        assertThat(Nudges.workingHours(Instant.parse("2026-12-09T13:30:00Z"))).isFalse(); // 19:00 IST
        assertThat(Nudges.workingHours(Instant.parse("2026-12-12T06:00:00Z"))).isFalse(); // Saturday
        assertThat(Nudges.workingHours(Instant.parse("2026-12-13T06:00:00Z"))).isFalse(); // Sunday
        // Two working days after a Friday afternoon is Tuesday afternoon.
        Instant friday = Instant.parse("2026-12-11T09:30:00Z");
        assertThat(Nudges.plusWorkingDays(friday, 2)).isEqualTo(Instant.parse("2026-12-15T09:30:00Z"));
        assertThat(Nudges.workingDaysBetween(friday, Instant.parse("2026-12-14T09:29:00Z"))).isZero();
        assertThat(Nudges.workingDaysBetween(friday, Instant.parse("2026-12-15T09:30:00Z"))).isEqualTo(2);
        assertThat(Nudges.date("2026-12-08")).hasToString("2026-12-08");
        assertThat(Nudges.date("2026-12-08T20:00:00Z")).hasToString("2026-12-09"); // 01:30 IST next day
        assertThat(Nudges.date("not a date")).isNull();
        assertThat(Nudges.date(null)).isNull();
    }
}
