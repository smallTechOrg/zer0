package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.zer0.support.IdentityData;
import java.net.URI;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The website served by the app (a fixture export in src/test/resources/site-fixture): GitHub Pages URL rules, 404
 * page, assets, cache headers, app routes still winning, and which responses get the app's no-framing headers.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "zer0.site.location=classpath:/site-fixture/")
class StaticSiteTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("X-Forwarded-Proto", "https")).andReturn().getResponse();
    }

    MockHttpServletResponse call(String path) throws Exception {
        return call(get(path));
    }

    void assertSitePage(MockHttpServletResponse r, int status, String marker) throws Exception {
        assertThat(r.getStatus()).isEqualTo(status);
        assertThat(r.getContentType()).startsWith("text/html");
        assertThat(r.getContentAsString()).contains(marker);
    }

    @Test
    void cleanUrlsLikeGitHubPages() throws Exception {
        assertSitePage(call("/"), 200, "fixture-home");
        assertSitePage(call("/index.html"), 200, "fixture-home");
        assertSitePage(call("/about"), 200, "fixture-about");
        assertSitePage(call("/about.html"), 200, "fixture-about");
        assertSitePage(call("/about/"), 200, "fixture-about");
        assertSitePage(call("/embed"), 200, "fixture-embed");
        // A page and a directory of the same name (dashboard.html and dashboard/d.html).
        assertSitePage(call("/dashboard"), 200, "fixture-dashboard</h1>");
        assertSitePage(call("/dashboard/d"), 200, "fixture-dashboard-d");
        // A directory with an index: redirected to the slash form, then served.
        MockHttpServletResponse docs = call("/docs");
        assertThat(docs.getStatus()).isEqualTo(301);
        assertThat(docs.getHeader("Location")).isEqualTo("/docs/");
        assertSitePage(call("/docs/"), 200, "fixture-docs-index");
        // Encoded names (the Search Console file with a space).
        MockHttpServletResponse google = call(get(URI.create("/google6770a8f1244f6a6a%20(1).html")));
        assertThat(google.getStatus()).isEqualTo(200);
        assertThat(google.getContentAsString()).contains("google-site-verification");
        // HEAD is answered like GET (the servlet container drops the body; MockMvc does not).
        MockHttpServletResponse headAbout = call(head("/about"));
        assertThat(headAbout.getStatus()).isEqualTo(200);
        assertThat(headAbout.getContentType()).startsWith("text/html");
    }

    @Test
    void unknownPathsGetThe404PageWithStatus404() throws Exception {
        for (String path : new String[] {"/nope", "/nope/", "/about/x", "/_next/static/missing.js", "/../pom.xml",
                "/%2e%2e/application.yml", "/login/"}) {
            MockHttpServletResponse r = call(path);
            assertThat(r.getStatus()).as(path).isEqualTo(404);
            assertThat(r.getContentAsString()).as(path).contains("fixture-404");
            assertThat(r.getHeader("Cache-Control")).as(path).isEqualTo("no-cache");
        }
    }

    @Test
    void assetsWithTypesAndCaching() throws Exception {
        MockHttpServletResponse chunk = call("/_next/static/chunks/x.js");
        assertThat(chunk.getStatus()).isEqualTo(200);
        assertThat(chunk.getContentType()).contains("javascript");
        assertThat(chunk.getContentAsString()).contains("fixture chunk");
        assertThat(chunk.getHeader("Cache-Control")).isEqualTo("max-age=31536000, public, immutable");

        MockHttpServletResponse embedJs = call("/embed.js");
        assertThat(embedJs.getStatus()).isEqualTo(200);
        assertThat(embedJs.getContentType()).contains("javascript");
        assertThat(embedJs.getHeader("Cache-Control")).isEqualTo("max-age=600, public");

        MockHttpServletResponse robots = call("/robots.txt");
        assertThat(robots.getContentType()).startsWith("text/plain");

        assertThat(call("/about").getHeader("Cache-Control")).isEqualTo("max-age=60, public");

        // Conditional GET: unchanged files answer 304.
        String lastModified = chunk.getHeader("Last-Modified");
        assertThat(lastModified).isNotBlank();
        assertThat(call(get("/_next/static/chunks/x.js").header("If-Modified-Since", lastModified)).getStatus())
                .isEqualTo(304);
    }

    @Test
    void appRoutesStillWin() throws Exception {
        MockHttpServletResponse health = call("/health");
        assertThat(health.getStatus()).isEqualTo(200);
        assertThat(health.getContentAsString()).doesNotContain("fixture-");

        MockHttpServletResponse discovery = call("/.well-known/openid-configuration");
        assertThat(discovery.getStatus()).isEqualTo(200);
        assertThat(discovery.getContentAsString()).contains("authorization_endpoint");

        assertThat(call("/.well-known/jwks.json").getContentAsString()).contains("\"keys\"");

        for (String path : new String[] {"/login", "/me", "/admin", "/admin/turns", "/oauth2/authorize",
                "/link/slack", "/auth/google/callback", "/logout"}) {
            MockHttpServletResponse r = call(path);
            assertThat(r.getContentAsString()).as(path).doesNotContain("fixture-");
            assertThat(r.getStatus()).as(path).isNotEqualTo(404);
            assertThat(r.getHeader("X-Frame-Options")).as(path).isEqualTo("DENY");
        }
        // POST-only endpoints are still the app's (a GET on them gets the site's 404, as any unknown GET does).
        for (String path : new String[] {"/slack/events", "/slack/interactions", "/oauth2/token"}) {
            MockHttpServletResponse r = call(post(path));
            assertThat(r.getContentAsString()).as(path).doesNotContain("fixture-");
            assertThat(r.getHeader("X-Frame-Options")).as(path).isEqualTo("DENY");
        }
    }

    @Test
    void homeSendsSignedInPeopleToMe() throws Exception {
        String user = IdentityData.user(jdbc, "someone@smalltech.in");
        IdentityData.Browser browser = IdentityData.signIn(jdbc, user);
        MockHttpServletResponse r = call(get("/").cookie(browser.cookie()));
        assertThat(r.getStatus()).isEqualTo(302);
        assertThat(r.getHeader("Location")).isEqualTo("/me");
    }

    @Test
    void headerRules() throws Exception {
        // The website, /embed included: only nosniff and HSTS, like GitHub Pages. No framing rules, no CSP.
        for (String path : new String[] {"/", "/embed", "/embed.js", "/about", "/_next/static/chunks/x.js", "/nope"}) {
            MockHttpServletResponse r = call(path);
            assertThat(r.getHeader("X-Content-Type-Options")).as(path).isEqualTo("nosniff");
            assertThat(r.getHeader("Strict-Transport-Security")).as(path).isEqualTo("max-age=31536000");
            assertThat(r.getHeader("X-Frame-Options")).as(path).isNull();
            assertThat(r.getHeader("Content-Security-Policy")).as(path).isNull();
            assertThat(r.getHeader("Referrer-Policy")).as(path).isNull();
        }
        // The app's pages keep their own strict CSP and no framing.
        String user = IdentityData.user(jdbc, "someone@smalltech.in");
        MockHttpServletResponse link = call(get("/me").cookie(IdentityData.signIn(jdbc, user).cookie()));
        assertThat(link.getStatus()).isEqualTo(200);
        assertThat(link.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(link.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(link.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(link.getHeader("Content-Security-Policy")).contains("frame-ancestors 'none'");
    }
}
