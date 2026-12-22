package com.zer0.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

class ProposalSummaryTest {

    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    @Test
    void startRepoChangeQuotesTheRequestInTheRepo() {
        assertThat(ProposalSummary.of("start_repo_change",
                json("{\"repo\":\"acme-org/greeter\",\"request\":\"Change the heading\"}")))
                .isEqualTo("*Change a repo with code0* in acme-org/greeter: “Change the heading”");
    }

    @Test
    void approveNamesTheChangeAndThePlanVersion() {
        assertThat(ProposalSummary.of("approve_repo_change",
                json("{\"change_id\":\"b_aaaaaaaaaa\",\"plan_version\":2}")))
                .isEqualTo("*Approve code0's plan*: change b_aaaaaaaaaa, plan version 2");
    }

    @Test
    void publishAndStartBuild() {
        assertThat(ProposalSummary.of("publish_repo_change", json("{\"change_id\":\"b_aaaaaaaaaa\"}")))
                .isEqualTo("*Open code0's pull request*: change b_aaaaaaaaaa");
        assertThat(ProposalSummary.of("start_build", json("{\"idea\":\"A tiny expense tracker\"}")))
                .isEqualTo("*Start a code0 build*: “A tiny expense tracker”");
    }

    @Test
    void valuesAreEscapedAsTheRendererEscapes() {
        assertThat(ProposalSummary.of("start_repo_change", json("{\"repo\":\"a/b\",\"request\":\"x < y & z\"}")))
                .isEqualTo("*Change a repo with code0* in a/b: “x &lt; y &amp; z”");
    }

    @Test
    void aLongRequestIsClippedTo120() {
        String summary = ProposalSummary.of("start_repo_change",
                json("{\"repo\":\"a/b\",\"request\":\"" + "x".repeat(500) + "\"}"));
        assertThat(summary).isEqualTo("*Change a repo with code0* in a/b: “" + "x".repeat(119) + "…”");
    }
}
