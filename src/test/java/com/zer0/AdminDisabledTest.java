package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.config.Zer0Properties;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** Without ZER0_ADMIN_TOKEN the admin endpoints are closed to everyone, whatever is sent. */
@SpringBootTest(properties = "zer0.admin-token=")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AdminDisabledTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    Zer0Properties props;

    @Test
    void everyRequestIsRefusedWhenNoTokenIsConfigured() throws Exception {
        assertThat(props.adminEnabled()).isFalse();
        for (String path : List.of("/admin/turns", "/admin/feedback/summary")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            for (String auth : List.of("Bearer ", "Bearer", "Bearer null", "Bearer test-admin-token-5f1c", "")) {
                mvc.perform(get(path).header("Authorization", auth)).andExpect(status().isUnauthorized());
            }
        }
    }
}
