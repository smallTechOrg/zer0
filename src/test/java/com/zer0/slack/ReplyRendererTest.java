package com.zer0.slack;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.zer0.agent.Zer0Agent;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReplyRendererTest {

    @Test
    void sourceTitlesAreEscapedAndLinksCannotBreakOut() {
        var blocks = ReplyRenderer.render("Answer", List.of(new Zer0Agent.Source("<!channel> & co | x",
                "https://x.example/a|b>c"), new Zer0Agent.Source("No link", null)), 9);

        String json = blocks.toString();
        assertThat(json).contains("&lt;!channel&gt; &amp; co ¦ x").doesNotContain("<!channel>")
                .contains("https://x.example/a%7Cb%3Ec").contains("No link").contains("\"value\":\"9\"");
    }

    @Test
    void longRepliesAreSplitIntoSectionsUnderSlacksLimit() {
        String text = ("word ".repeat(700) + "\n").repeat(3);
        var blocks = ReplyRenderer.render(text, List.of(), 1);

        assertThat(blocks.size()).isGreaterThan(2);
        blocks.forEach(b -> {
            if (b.getAsJsonObject().get("type").getAsString().equals("section")) {
                assertThat(b.getAsJsonObject().getAsJsonObject("text").get("text").getAsString().length())
                        .isLessThanOrEqualTo(ReplyRenderer.SECTION_LIMIT);
            }
        });
    }

    @Test
    void aBatchGetsOneConfirmAllAndCancelPairValuedWithTheTurnAndAStaleWarningIsShown() {
        var blocks = ReplyRenderer.render("Ok", List.of(), 3, "Source may be <old> & stale",
                List.of(new ReplyRenderer.Pending(55, "*Copy* “Plan”"), new ReplyRenderer.Pending(56, "*Copy* “Budget”"),
                        new ReplyRenderer.Pending(57, "*Copy* “Notes”")));

        String json = blocks.toString();
        assertThat(json).contains("⚠️ Source may be &lt;old&gt; &amp; stale").contains("1. *Copy* “Plan”")
                .contains("3. *Copy* “Notes”").contains("\"text\":\"Confirm all (3)\"")
                .contains("\"style\":\"primary\"").contains("zer0_feedback_up");
        List<JsonObject> buttons = buttons(blocks);
        assertThat(buttons).extracting(b -> b.get("action_id").getAsString())
                .containsExactly("zer0_confirm_all", "zer0_cancel_all", "zer0_feedback_up", "zer0_feedback_down");
        assertThat(buttons).allSatisfy(b -> assertThat(b.get("value").getAsString()).isEqualTo("3"));
        assertThat(json).doesNotContain("\"value\":\"55\"").doesNotContain("zer0_pending_");
    }

    @Test
    void aBatchOfOneIsJustConfirmAndNoBatchShowsNoButtons() {
        String one = ReplyRenderer.render("Ok", List.of(), 4, null,
                List.of(new ReplyRenderer.Pending(1, "*Create Google Doc* “Acme notes”"))).toString();
        assertThat(one).contains("\"text\":\"Confirm\"").doesNotContain("Confirm all").doesNotContain("1. ");

        String none = ReplyRenderer.render("Ok", List.of(), 4, null, List.of()).toString();
        assertThat(none).doesNotContain("zer0_confirm").doesNotContain("zer0_batch");
    }

    @Test
    void doneLinesLinkWhatWasDoneAndNameWhatFailed() {
        var blocks = ReplyRenderer.render("Filed it.", List.of(), 5, null, List.of(), List.of(
                new Zer0Agent.Done("tools0", "linear_create_issue", "https://linear.example/SMA-12", "SMA-12", null),
                new Zer0Agent.Done("tools0", "comment_google_doc", "https://docs.example/c|1", "commented on <Plan v2>",
                        null),
                new Zer0Agent.Done("tools0", "trello_create_card", null, "card “Call Acme”", "Board <Sales> not found")));

        String json = blocks.toString();
        assertThat(json).contains("Done: <https://linear.example/SMA-12|SMA-12>, "
                + "<https://docs.example/c%7C1|commented on &lt;Plan v2&gt;>.")
                .contains("❌ Couldn't card “Call Acme”: Board &lt;Sales&gt; not found").contains("zer0_done");
        assertThat(ReplyRenderer.doneLines(List.of())).isEmpty();
        // A label-less, link-less success still says something.
        assertThat(ReplyRenderer.doneLines(List.of(new Zer0Agent.Done("tools0", "linear_comment", null, null, null))))
                .isEqualTo("Done: linear comment.");
    }

    @Test
    void batchStateReplacesTheButtonsInPlaceAndKeepsTheAnswerAndFeedback() {
        var card = ReplyRenderer.render("Copying three files.", List.of(new Zer0Agent.Source("Drive", "https://d.example")),
                8, null, List.of(new ReplyRenderer.Pending(1, "a"), new ReplyRenderer.Pending(2, "b")));

        var progress = ReplyRenderer.batchState(card, "Copying 2/2…");
        var done = ReplyRenderer.batchState(progress, "✅ a\n✅ b\nConfirmed by <@U2>.");

        String json = done.toString();
        assertThat(json).contains("Copying three files.").contains("https://d.example").contains("zer0_feedback_up")
                .contains("✅ a\\n✅ b\\nConfirmed by <@U2>.").doesNotContain("Copying 2/2")
                .doesNotContain("zer0_confirm_all").doesNotContain("1. a");
        List<String> ids = new java.util.ArrayList<>();
        done.forEach(b -> ids.add(b.getAsJsonObject().has("block_id") ? b.getAsJsonObject().get("block_id").getAsString()
                : b.getAsJsonObject().get("type").getAsString()));
        // answer, sources, the state where the buttons were, then feedback
        assertThat(ids).containsExactly("section", "context", "zer0_batch_state", "zer0_feedback");
    }

    @Test
    void anOldCardLosesOnlyThePressedActionsButtonsAndSummary() {
        // The Phase 2 layout: per action a summary section and an actions block "zer0_pending_<id>".
        JsonArray old = com.google.gson.JsonParser.parseString("""
                [{"type":"section","block_id":"a1","text":{"type":"mrkdwn","text":"Answer"}},
                 {"type":"section","block_id":"s1","text":{"type":"mrkdwn","text":"*Create* one"}},
                 {"type":"actions","block_id":"zer0_pending_11","elements":[]},
                 {"type":"section","block_id":"s2","text":{"type":"mrkdwn","text":"*Create* two"}},
                 {"type":"actions","block_id":"zer0_pending_12","elements":[]},
                 {"type":"actions","block_id":"zer0_feedback","elements":[]}]""").getAsJsonArray();

        String json = ReplyRenderer.pendingState(old, 11, "✅ one").toString();

        assertThat(json).contains("Answer").doesNotContain("*Create* one").doesNotContain("zer0_pending_11")
                .contains("✅ one").contains("*Create* two").contains("zer0_pending_12").contains("zer0_result_11");
    }

    private static List<JsonObject> buttons(JsonArray blocks) {
        List<JsonObject> out = new java.util.ArrayList<>();
        blocks.forEach(b -> {
            if (b.getAsJsonObject().get("type").getAsString().equals("actions")) {
                b.getAsJsonObject().getAsJsonArray("elements").forEach(e -> out.add(e.getAsJsonObject()));
            }
        });
        return out;
    }
}
