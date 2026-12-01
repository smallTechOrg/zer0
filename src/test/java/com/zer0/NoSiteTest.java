package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** Without the website (local runs, tests): "/" is the short sign-in page and unknown paths a plain 404. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class NoSiteTest {

    @Autowired
    MockMvc mvc;

    @Test
    void homeAndUnknownPaths() throws Exception {
        MockHttpServletResponse home = mvc.perform(get("/")).andReturn().getResponse();
        assertThat(home.getStatus()).isEqualTo(200);
        assertThat(home.getContentAsString()).contains("/login");
        assertThat(home.getHeader("Content-Security-Policy")).contains("frame-ancestors 'none'");

        MockHttpServletResponse unknown = mvc.perform(get("/about")).andReturn().getResponse();
        assertThat(unknown.getStatus()).isEqualTo(404);
        assertThat(unknown.getContentAsString()).isEqualTo("Not found\n");
    }
}
