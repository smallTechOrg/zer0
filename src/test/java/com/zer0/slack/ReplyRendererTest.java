package com.zer0.slack;

import static org.assertj.core.api.Assertions.assertThat;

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
    void pendingActionsGetASummaryAndConfirmCancelButtonsAndAStaleWarningIsShown() {
        var blocks = ReplyRenderer.render("Ok", List.of(), 3, "Source may be <old> & stale",
                List.of(new ReplyRenderer.Pending(55, "*Create Linear issue* in Engineering: “Fix login”")));

        String json = blocks.toString();
        assertThat(json).contains("⚠️ Source may be &lt;old&gt; &amp; stale").contains("Create Linear issue")
                .contains("\"action_id\":\"zer0_confirm\"").contains("\"action_id\":\"zer0_cancel\"")
                .contains("\"style\":\"primary\"").contains("\"value\":\"55\"").contains("zer0_feedback_up");
    }
}
