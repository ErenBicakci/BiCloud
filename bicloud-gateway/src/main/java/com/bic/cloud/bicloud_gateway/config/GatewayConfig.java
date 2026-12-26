package com.bic.cloud.bicloud_gateway.config;

import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


@Configuration
public class GatewayConfig {

    /**
     * The default of 30 s leaves callers hanging on a replica that just died.
     * Covers opening the connection only, so slow responses, streaming and
     * WebSockets are not limited.
     */
    @Bean
    public HttpClientCustomizer upstreamConnectTimeout(
            @Value("${bicloud.gateway.connect-timeout-ms:2000}") int connectTimeoutMs) {
        return client -> client.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMs);
    }

    @Bean
    public RouteLocator bicloudRouteLocator(RouteLocatorBuilder builder) {
        return builder.routes()
                // browsers append the port to Host on non-standard ports
                // ("front.project.bicloud.local:9000") - both patterns must match.
                .route("bicloud-dynamic-catch-all", r -> r
                        .host("**.bicloud.local", "**.bicloud.local:*")
                        // apps need their own domain (absolute URLs, redirects, OAuth callbacks)
                        .filters(f -> f.preserveHostHeader())
                        .uri("http://localhost:1"))  // placeholder - DynamicRoutingFilter overrides this
                .route("bicloud-mesh", r -> r
                        .path("/_bicloud/mesh/**")
                        .uri("http://localhost:1"))  // placeholder - MeshRoutingFilter overrides this
                .build();
    }
}
