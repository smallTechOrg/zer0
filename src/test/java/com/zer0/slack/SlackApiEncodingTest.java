package com.zer0.slack;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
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
}
