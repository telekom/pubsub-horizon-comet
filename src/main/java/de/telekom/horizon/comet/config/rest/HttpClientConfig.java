// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.config.rest;

import de.telekom.horizon.comet.config.CometConfig;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.http2.config.H2Config;
import org.apache.hc.core5.reactor.IOReactorConfig;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration class for creating and configuring the async HTTP client components.
 */
@Configuration
public class HttpClientConfig {

    private final CometConfig cometConfig;

    @Autowired
    public HttpClientConfig(CometConfig cometConfig) {
        this.cometConfig = cometConfig;
    }

    @Bean
    public RequestConfig requestConfig() {
        final var maxTimeout = Timeout.ofMilliseconds(cometConfig.getMaxTimeout());
        return RequestConfig.custom()
                .setConnectionRequestTimeout(maxTimeout)
                .setResponseTimeout(maxTimeout)
                .build();
    }

    @Bean
    public PoolingAsyncClientConnectionManager poolingAsyncClientConnectionManager() {
        final var maxTimeout = Timeout.ofMilliseconds(cometConfig.getMaxTimeout());
        return PoolingAsyncClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(maxTimeout)
                        .setSocketTimeout(maxTimeout)
                        .build())
                .setDefaultTlsConfig(TlsConfig.custom()
                        .setVersionPolicy(HttpVersionPolicy.NEGOTIATE)
                        .setHandshakeTimeout(maxTimeout)
                        .build())
                .setMessageMultiplexing(true)
                .setMaxConnTotal(cometConfig.getMaxConnections())
                .setMaxConnPerRoute(cometConfig.getMaxConnections())
                .build();
    }

    @Bean
    public IOReactorConfig ioReactorConfig() {
        return IOReactorConfig.custom()
                .setSoTimeout(Timeout.ofMilliseconds(cometConfig.getMaxTimeout()))
                .build();
    }

    @Bean
    public CloseableHttpAsyncClient httpAsyncClient(
            PoolingAsyncClientConnectionManager poolingAsyncClientConnectionManager,
            RequestConfig requestConfig,
            IOReactorConfig ioReactorConfig) {
        final var client = HttpAsyncClients.custom()
                .setConnectionManager(poolingAsyncClientConnectionManager)
                .setIOReactorConfig(ioReactorConfig)
                .setDefaultRequestConfig(requestConfig)
                .evictExpiredConnections()
                .evictIdleConnections(Timeout.ofMilliseconds(cometConfig.getMaxTimeout()))
                .disableCookieManagement()
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .build();
        client.start();

        return client;
    }
}