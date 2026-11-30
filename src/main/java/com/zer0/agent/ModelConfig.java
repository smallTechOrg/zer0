package com.zer0.agent;

import com.zer0.config.Zer0Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Zer0's model: an OpenAI-compatible endpoint (e.g. router0) when ZER0_LLM_BASE_URL is set, otherwise Anthropic. */
@Configuration
class ModelConfig {

    private static final Logger log = LoggerFactory.getLogger(ModelConfig.class);

    @Bean
    LlmClient llmClient(Zer0Properties props) {
        Zer0Properties.Model m = props.model();
        if (m.openAiCompatible()) {
            log.info("Model: {} via an OpenAI-compatible endpoint", m.model());
            return new OpenAiCompatibleLlmClient(m.baseUrl(), m.model(), m.apiKey());
        }
        log.info("Model: {} via Anthropic", m.anthropicModel());
        return new AnthropicLlmClient(m.anthropicApiKey(), m.anthropicModel());
    }
}
