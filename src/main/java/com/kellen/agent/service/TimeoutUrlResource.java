package com.kellen.agent.service;

import org.springframework.core.io.UrlResource;

import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;
import java.time.Duration;
import java.util.Objects;

/**
 * 带连接与读超时的附件地址（服务间熔断设计稿“流式对话”：连接 5 秒、读 15 秒）。组装模型请求时 Spring AI 当场整份读附件
 * （{@link #getContentAsByteArray()}），{@link UrlResource} 自己不设超时，对方不答就一直占着线程、模型也一直等不到请求。
 * <p>本资源打开的每个连接（读内容、取长度、判存在）都带上这两个超时；读超时限的是两次收到数据的间隔，等响应头也算，
 * 不是整份附件的总时长。超时以 {@link java.net.SocketTimeoutException} 结束，和取附件的其他失败一样由调用方处理。</p>
 */
final class TimeoutUrlResource extends UrlResource {

    private final int connectTimeoutMillis;
    private final int readTimeoutMillis;

    /**
     * @param url            附件地址，调用方已限定为 http/https
     * @param connectTimeout 建连接最多等多久，1 毫秒到 {@link Integer#MAX_VALUE} 毫秒
     * @param readTimeout    两次收到数据之间最多等多久，1 毫秒到 {@link Integer#MAX_VALUE} 毫秒
     */
    TimeoutUrlResource(URL url, Duration connectTimeout, Duration readTimeout) {
        super(url);
        this.connectTimeoutMillis = millis(connectTimeout, "connectTimeout");
        this.readTimeoutMillis = millis(readTimeout, "readTimeout");
    }

    @Override
    protected void customizeConnection(URLConnection connection) throws IOException {
        super.customizeConnection(connection);
        connection.setConnectTimeout(connectTimeoutMillis);
        connection.setReadTimeout(readTimeoutMillis);
    }

    /** {@link URLConnection} 把 0 当作不限，所以不足 1 毫秒的值不能截成 0。 */
    private static int millis(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.compareTo(Duration.ofMillis(1)) < 0 || value.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException(name + " 必须在 1 毫秒到 " + Integer.MAX_VALUE + " 毫秒之间");
        }
        return (int) value.toMillis();
    }
}
