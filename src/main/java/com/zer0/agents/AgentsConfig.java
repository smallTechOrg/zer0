package com.zer0.agents;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The agent registry as a bean: {@code zer0.agents-file} (ZER0_AGENTS_FILE), default the classpath agents.json. */
@Configuration
public class AgentsConfig {

    @Bean
    public Agents agents(@Value("${zer0.agents-file:}") String file) {
        return Agents.load(file);
    }
}
