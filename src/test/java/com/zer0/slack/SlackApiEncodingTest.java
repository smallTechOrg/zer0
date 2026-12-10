package com.zer0.slack;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.zer0.support.FakeSlackServer;
import java.net.http.HttpClient;
import java.util.List;
import org.junit.jupiter.api.Test;

class SlackApiEncodingTest {

    @Test
    void readMethodsAreFormEncoded() {
        JsonObject body = new JsonObject();
        body.addProperty("user", "U09243Z8EES");
        assertThat(SlackApi.contentType("users.info")).startsWith("application/x-www-form-urlencoded");
        assertThat(SlackApi.encode("users.info", body)).isEqualTo("user=U09243Z8EES");
        assertThat(SlackApi.contentType("conversations.members")).startsWith("application/x-www-form-urlencoded");
        assertThat(SlackApi.contentType("conversations.info")).startsWith("application/x-www-form-urlencoded");
        assertThat(SlackApi.encode("auth.test", new JsonObject())).isEmpty();
    }

    @Test
    void formValuesAreEscapedAndNonStringsSentAsJson() {
        JsonObject body = new JsonObject();
        body.addProperty("channel", "C1");
        body.addProperty("limit", 200);
        body.addProperty("cursor", "a b&c=");
        JsonArray arr = new JsonArray();
        arr.add("x");
        body.add("list", arr);
        assertThat(SlackApi.encode("conversations.members", body))
                .isEqualTo("channel=C1&limit=200&cursor=a+b%26c%3D&list=%5B%22x%22%5D");
    }

    @Test
    void chatMethodsStayJson() {
        JsonObject body = new JsonObject();
        body.addProperty("channel", "C1");
        body.addProperty("text", "hi");
        assertThat(SlackApi.contentType("chat.postMessage")).startsWith("application/json");
        assertThat(SlackApi.encode("chat.postMessage", body)).isEqualTo("{\"channel\":\"C1\",\"text\":\"hi\"}");
        assertThat(SlackApi.contentType("chat.update")).startsWith("application/json");
        assertThat(SlackApi.contentType("chat.postEphemeral")).startsWith("application/json");
    }

    // Phase 6 (channel manners): threadReplies, addReaction, channelName against FakeSlackServer.

    private static SlackApi api(FakeSlackServer slack) {
        return new SlackApi(slack.apiBase(), "xoxb-test", HttpClient.newHttpClient(), seconds -> { });
    }

    @Test
    void newReadAndReactionMethodsAreFormEncoded() {
        assertThat(SlackApi.contentType("conversations.replies")).startsWith("application/x-www-form-urlencoded");
        assertThat(SlackApi.contentType("reactions.add")).startsWith("application/x-www-form-urlencoded");
        JsonObject body = new JsonObject();
        body.addProperty("channel", "C1");
        body.addProperty("timestamp", "1700000000.000100");
        body.addProperty("name", "eyes");
        assertThat(SlackApi.encode("reactions.add", body)).isEqualTo("channel=C1&timestamp=1700000000.000100&name=eyes");
    }

    @Test
    void threadRepliesAreOldestFirstWithTheParentAndFollowPostsAndUpdates() throws Exception {
        try (FakeSlackServer slack = new FakeSlackServer()) {
            SlackApi api = api(slack);
            slack.thread("100.1", new SlackApi.Message("100.1", "USAI", null, "<@UZER0> refund window?"));
            String status = api.postMessage("C1", "100.1", "Thinking…", null);
            api.updateMessage("C1", status, "Monthly customers have 21 days.", null);
            List<SlackApi.Message> all = api.threadReplies("C1", "100.1", 8);
            assertThat(all).containsExactly(
                    new SlackApi.Message("100.1", "USAI", null, "<@UZER0> refund window?"),
                    new SlackApi.Message(status, FakeSlackServer.BOT, FakeSlackServer.BOT_ID,
                            "Monthly customers have 21 days."));
            assertThat(slack.calls("conversations.replies").get(0).body().get("ts").getAsString()).isEqualTo("100.1");
            // A seeded immutable list is copied on the first change.
            slack.threads.put("200.1", List.of(new SlackApi.Message("200.1", "UVAR", null, "a")));
            api.postMessage("C1", "200.1", "b", null);
            api.postMessage("C1", "200.1", "c", null);
            // Only the newest n, still oldest first; n <= 0 means all.
            assertThat(api.threadReplies("C1", "200.1", 2)).extracting(SlackApi.Message::text).containsExactly("b", "c");
            assertThat(api.threadReplies("C1", "200.1", 0)).extracting(SlackApi.Message::text)
                    .containsExactly("a", "b", "c");
            // A top-level post starts a thread of its own.
            String top = api.postMessage("C1", null, "Hi, I'm Zer0.", null);
            assertThat(api.threadReplies("C1", top, 8)).singleElement().extracting(SlackApi.Message::text)
                    .isEqualTo("Hi, I'm Zer0.");
        }
    }

    @Test
    void threadRepliesOfAnUnknownThreadAreEmptyAndSlackErrorsThrow() throws Exception {
        try (FakeSlackServer slack = new FakeSlackServer()) {
            SlackApi api = api(slack);
            assertThat(api.threadReplies("C1", "999.9", 8)).isEmpty();
            slack.errors.put("conversations.replies", "missing_scope");
            assertThatThrownBy(() -> api.threadReplies("C1", "999.9", 8)).isInstanceOf(SlackApi.SlackException.class)
                    .extracting(e -> ((SlackApi.SlackException) e).code()).isEqualTo("missing_scope");
        }
    }

    @Test
    void addReactionIgnoresAlreadyReactedButNotOtherErrors() throws Exception {
        try (FakeSlackServer slack = new FakeSlackServer()) {
            SlackApi api = api(slack);
            api.addReaction("C1", "100.1", "eyes");
            api.addReaction("C1", "100.1", "eyes");
            assertThat(slack.calls("reactions.add")).hasSize(2).allSatisfy(c -> {
                assertThat(c.body().get("channel").getAsString()).isEqualTo("C1");
                assertThat(c.body().get("timestamp").getAsString()).isEqualTo("100.1");
                assertThat(c.body().get("name").getAsString()).isEqualTo("eyes");
            });
            assertThat(slack.reactions).containsExactly("C1/100.1/eyes");
            slack.errors.put("reactions.add", "missing_scope");
            assertThatThrownBy(() -> api.addReaction("C1", "100.2", "eyes"))
                    .isInstanceOf(SlackApi.SlackException.class).hasMessageContaining("missing_scope");
        }
    }

    @Test
    void channelNameIsNullForADmOrWhenSlackRefuses() throws Exception {
        try (FakeSlackServer slack = new FakeSlackServer()) {
            SlackApi api = api(slack);
            slack.channelNames.put("C1", "zer0-test");
            assertThat(api.channelName("C1")).isEqualTo("zer0-test");
            assertThat(api.channelName("CGEN")).isEqualTo("cgen");
            assertThat(api.channelName("D1")).isNull();
            slack.errors.put("conversations.info", "channel_not_found");
            assertThat(api.channelName("C1")).isNull();
        }
    }

    @Test
    void usersInfoReportsDisplayNamesFromTheNamesMap() throws Exception {
        try (FakeSlackServer slack = new FakeSlackServer()) {
            SlackApi api = api(slack);
            slack.names.put("USAI", "Sai");
            assertThat(api.user("USAI").name()).isEqualTo("Sai");
            assertThat(api.user("UVAR").name()).isEqualTo("uvar");
        }
    }

    @Test
    void postEphemeralGoesToOnePersonInTheThread() throws Exception {
        try (FakeSlackServer slack = new FakeSlackServer()) {
            api(slack).postEphemeral("C1", "100.1", "USAI", "An admin has switched me off in this channel.");
            JsonObject body = slack.calls("chat.postEphemeral").get(0).body();
            assertThat(body.get("user").getAsString()).isEqualTo("USAI");
            assertThat(body.get("thread_ts").getAsString()).isEqualTo("100.1");
            assertThat(body.get("text").getAsString()).isEqualTo("An admin has switched me off in this channel.");
            assertThat(slack.threads).isEmpty();
        }
    }
}
