package com.zer0.agent;

import com.zer0.config.Zer0Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Zer0's model: an OpenAI-compatible endpoint (e.g. router0) when ZER0_LLM_BASE_URL is set, otherwise Anthropic,
 * wrapped in {@link RoutingLlmClient} so the model of each call comes from {@link ModelSettings} (changed at runtime on
 * /admin/models; ZER0_LLM_MODEL only sets the starting default).
 */
@Configuration
class ModelConfig {

    private static final Logger log = LoggerFactory.getLogger(ModelConfig.class);

    @Bean
    LlmClient llmClient(Zer0Properties props, ModelSettings settings) {
        Zer0Properties.Model m = props.model();
        LlmClient base;
        if (m.openAiCompatible()) {
            log.info("Model endpoint: OpenAI-compatible; default model {}", settings.envDefault());
            base = new OpenAiCompatibleLlmClient(m.baseUrl(), settings.envDefault(), m.apiKey());
        } else {
            log.info("Model endpoint: Anthropic; default model {}", settings.envDefault());
            base = new AnthropicLlmClient(m.anthropicApiKey(), settings.envDefault());
        }
        return new RoutingLlmClient(base, settings::current);
    }
}
