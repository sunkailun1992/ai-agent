package com.kellen.agent.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 服务间熔断加的三个键：模型无返回的时限、取附件的连接与读超时。没配或留空时取设计稿的值，配了照用；超出范围时启动失败，消息里只有键名。
 */
class AgentPropertiesTimeoutTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Test
    void unsetKeysTakeTheDesignedDefaults() {
        runner.run(context -> {
            AgentProperties properties = context.getBean(AgentProperties.class);
            assertThat(properties.modelIdleTimeout()).isEqualTo(Duration.ofSeconds(180))
                    .isEqualTo(AgentProperties.DEFAULT_MODEL_IDLE_TIMEOUT);
            assertThat(properties.attachment().connectTimeout()).isEqualTo(Duration.ofSeconds(5));
            assertThat(properties.attachment().readTimeout()).isEqualTo(Duration.ofSeconds(15));
            assertThat(properties.attachment()).isEqualTo(AgentProperties.AttachmentProperties.DEFAULTS);
        });
    }

    @Test
    void configuredValuesAreUsed() {
        runner.withPropertyValues("ai.agent.model-idle-timeout=300s", "ai.agent.attachment.connect-timeout=2s",
                "ai.agent.attachment.read-timeout=30s").run(context -> {
            AgentProperties properties = context.getBean(AgentProperties.class);
            assertThat(properties.modelIdleTimeout()).isEqualTo(Duration.ofSeconds(300));
            assertThat(properties.attachment().connectTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(properties.attachment().readTimeout()).isEqualTo(Duration.ofSeconds(30));
        });
    }

    /** Nacos 里写了键、值留空：和没配一样用缺省值，不会变成 0 或不限。 */
    @Test
    void blankValuesTakeTheDesignedDefaults() {
        runner.withPropertyValues("ai.agent.model-idle-timeout=", "ai.agent.attachment.connect-timeout=",
                "ai.agent.attachment.read-timeout=").run(context -> {
            AgentProperties properties = context.getBean(AgentProperties.class);
            assertThat(properties.modelIdleTimeout()).isEqualTo(AgentProperties.DEFAULT_MODEL_IDLE_TIMEOUT);
            assertThat(properties.attachment()).isEqualTo(AgentProperties.AttachmentProperties.DEFAULTS);
        });
    }

    /** 附件超时按整毫秒交给连接，0 是不限：不足 1 毫秒或超出 int 毫秒数的值不能悄悄变成不限。 */
    @ParameterizedTest
    @CsvSource({
            "ai.agent.model-idle-timeout=0s,           ai.agent.model-idle-timeout",
            "ai.agent.model-idle-timeout=-1s,          ai.agent.model-idle-timeout",
            "ai.agent.attachment.connect-timeout=0ms,  ai.agent.attachment.connect-timeout",
            "ai.agent.attachment.read-timeout=500us,   ai.agent.attachment.read-timeout",
            "ai.agent.attachment.read-timeout=25d,     ai.agent.attachment.read-timeout"
    })
    void invalidValuesStopTheStartNamingOnlyTheKey(String property, String key) {
        runner.withPropertyValues(property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith(key + " ");
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AgentProperties.class)
    static class Config {
    }
}
