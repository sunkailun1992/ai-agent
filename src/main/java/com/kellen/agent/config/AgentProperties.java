package com.kellen.agent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Agent 执行层配置。
 *
 * @param provider         默认模型供应商。
 * @param google           Google Gemini 扩展配置。
 * @param deepseek         DeepSeek/OpenAI-compatible 配置。
 * @param qwen             通义千问 DashScope/OpenAI-compatible 配置。
 * @param modelIdleTimeout 模型连续多久没有任何返回（正文、思考内容都算）就结束这次调用，开头等第一块也算；只限两次返回的间隔，
 *                         不限总时长。到时取消模型调用、以 {@link java.util.concurrent.TimeoutException} 结束，指标记 failure。
 *                         默认 180 秒（服务间熔断设计稿），启动时读一次，改了要重启。
 * @param attachment       取附件的连接与读超时。
 */
@ConfigurationProperties(prefix = "ai.agent")
public record AgentProperties(
        @DefaultValue("google") String provider,
        @DefaultValue GoogleProperties google,
        @DefaultValue DeepSeekProperties deepseek,
        @DefaultValue QwenProperties qwen,
        @DefaultValue("180s") Duration modelIdleTimeout,
        @DefaultValue AttachmentProperties attachment
) {

    private static final String PREFIX = "ai.agent.";

    /** 不经配置绑定构造时（测试、直接 new 的调用方）用的模型无返回时限，与 {@code model-idle-timeout} 的缺省值一致。 */
    public static final Duration DEFAULT_MODEL_IDLE_TIMEOUT = Duration.ofSeconds(180);

    /**
     * 校验取值：模型无返回的时限要大于 0。不合法时启动失败，消息里只写键名。
     */
    public AgentProperties {
        if (modelIdleTimeout == null || modelIdleTimeout.isZero() || modelIdleTimeout.isNegative()) {
            throw new IllegalArgumentException(PREFIX + "model-idle-timeout 必须大于 0");
        }
    }

    /**
     * 取附件的超时（服务间熔断设计稿“流式对话”）。附件在组装模型请求时当场整份读进来，对方不答会一直占着线程，所以两段都要有上限。
     * 每个附件的每次连接都用；服务启动时读一次，改了要重启。
     *
     * @param connectTimeout 建连接最多等多久；默认 5 秒
     * @param readTimeout    两次收到数据之间最多等多久（等响应头也算），不是整份附件的总时长；默认 15 秒
     */
    public record AttachmentProperties(
            @DefaultValue("5s") Duration connectTimeout,
            @DefaultValue("15s") Duration readTimeout
    ) {

        /** 超时按整毫秒交给 {@link java.net.URLConnection}，0 表示不限，所以要在 1 毫秒到 int 能表示的毫秒数之间。 */
        private static final Duration MAX = Duration.ofMillis(Integer.MAX_VALUE);

        /** 不经配置绑定构造时用的缺省值，与上面的缺省值一致。 */
        public static final AttachmentProperties DEFAULTS = new AttachmentProperties(Duration.ofSeconds(5), Duration.ofSeconds(15));

        /**
         * 校验取值：两段超时都在 1 毫秒到 {@link Integer#MAX_VALUE} 毫秒之间。不合法时启动失败，消息里只写键名。
         */
        public AttachmentProperties {
            requireMillis(connectTimeout, "connect-timeout");
            requireMillis(readTimeout, "read-timeout");
        }

        private static void requireMillis(Duration value, String key) {
            if (value == null || value.compareTo(Duration.ofMillis(1)) < 0 || value.compareTo(MAX) > 0) {
                throw new IllegalArgumentException(PREFIX + "attachment." + key + " 必须在 1 毫秒到 "
                        + Integer.MAX_VALUE + " 毫秒之间");
            }
        }
    }

    /** 生成参数来源；SERVICE 保留旧服务选项，DEPLOYMENT 由模型网关维护默认值。 */
    public enum GenerationDefaultsSource {
        SERVICE,
        DEPLOYMENT
    }

    /**
     * Google Gemini 扩展配置。
     *
     * @param thinking Gemini thinking 配置。
     */
    public record GoogleProperties(
            @DefaultValue GoogleThinkingProperties thinking
    ) {
    }

    /**
     * Gemini thinking 配置。
     *
     * @param enabled         是否开启 thinking 覆盖。
     * @param includeThoughts 是否包含思考内容。
     * @param level           thinking 强度。
     */
    public record GoogleThinkingProperties(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("false") boolean includeThoughts,
            @DefaultValue("MEDIUM") String level
    ) {
    }

    /**
     * DeepSeek/OpenAI-compatible 模型配置。
     *
     * @param baseUrl        接口基础地址。
     * @param apiKey         API Key。
     * @param model          模型名。
     * @param temperature    采样温度。
     * @param topP           nucleus 采样范围。
     * @param maxTokens      输出 token 上限。
     * @param timeoutSeconds 请求超时秒数。
     * @param thinking       思考模式配置。
     * @param generationDefaultsSource 生成参数来源，默认 SERVICE；DEPLOYMENT 不下发服务采样、输出上限和思考覆盖。
     */
    public record DeepSeekProperties(
            @DefaultValue("https://api.deepseek.com") String baseUrl,
            @DefaultValue("") String apiKey,
            @DefaultValue("deepseek-chat") String model,
            @DefaultValue("0.3") double temperature,
            @DefaultValue("0.8") double topP,
            @DefaultValue("8192") int maxTokens,
            @DefaultValue("180") long timeoutSeconds,
            @DefaultValue DeepSeekThinkingProperties thinking,
            @DefaultValue("SERVICE") GenerationDefaultsSource generationDefaultsSource
    ) {
        @ConstructorBinding
        public DeepSeekProperties {
            if (generationDefaultsSource == null) generationDefaultsSource = GenerationDefaultsSource.SERVICE;
        }

        /** 保留旧构造签名；直接调用方未提供来源时继续使用服务参数。 */
        public DeepSeekProperties(String baseUrl, String apiKey, String model, double temperature, double topP,
                                  int maxTokens, long timeoutSeconds, DeepSeekThinkingProperties thinking) {
            this(baseUrl, apiKey, model, temperature, topP, maxTokens, timeoutSeconds, thinking, GenerationDefaultsSource.SERVICE);
        }
    }

    /**
     * DeepSeek 思考模式配置。
     *
     * @param enabled         是否开启思考模式。
     * @param reasoningEffort 思考强度。
     */
    public record DeepSeekThinkingProperties(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("medium") String reasoningEffort
    ) {
    }

    /**
     * 通义千问 DashScope/OpenAI-compatible 模型配置。
     *
     * @param baseUrl        接口基础地址。
     * @param apiKey         API Key。
     * @param model          模型名。
     * @param temperature    采样温度。
     * @param topP           nucleus 采样范围。
     * @param maxTokens      输出 token 上限。
     * @param timeoutSeconds 请求超时秒数。
     * @param generationDefaultsSource 生成参数来源，默认 SERVICE；DEPLOYMENT 不下发服务采样和输出上限。
     */
    public record QwenProperties(
            @DefaultValue("https://dashscope.aliyuncs.com/compatible-mode/v1") String baseUrl,
            @DefaultValue("") String apiKey,
            @DefaultValue("qwen-plus") String model,
            @DefaultValue("0.3") double temperature,
            @DefaultValue("0.8") double topP,
            @DefaultValue("8192") int maxTokens,
            @DefaultValue("180") long timeoutSeconds,
            @DefaultValue("SERVICE") GenerationDefaultsSource generationDefaultsSource
    ) {
        @ConstructorBinding
        public QwenProperties {
            if (generationDefaultsSource == null) generationDefaultsSource = GenerationDefaultsSource.SERVICE;
        }

        /** 保留旧构造签名；直接调用方未提供来源时继续使用服务参数。 */
        public QwenProperties(String baseUrl, String apiKey, String model, double temperature, double topP,
                              int maxTokens, long timeoutSeconds) {
            this(baseUrl, apiKey, model, temperature, topP, maxTokens, timeoutSeconds, GenerationDefaultsSource.SERVICE);
        }
    }
}
