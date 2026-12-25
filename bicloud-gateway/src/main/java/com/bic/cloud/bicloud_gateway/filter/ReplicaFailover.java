package com.bic.cloud.bicloud_gateway.filter;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Forwards a request and moves on to another replica when no connection can be
 * opened, e.g. because the container was killed a moment ago. A failed connect
 * means nothing was sent, so this is safe for every method. Any later failure is
 * returned to the caller: the replica may already have processed the request.
 */
@Slf4j
final class ReplicaFailover {

    private ReplicaFailover() {
    }

    /** @param replicas addresses of the requested service only; read again on every failure */
    static Mono<Void> forward(ServerWebExchange exchange, GatewayFilterChain chain,
                              URI target, Supplier<List<URI>> replicas) {
        return attempt(exchange, chain, target, replicas, new HashSet<>());
    }

    private static Mono<Void> attempt(ServerWebExchange exchange, GatewayFilterChain chain,
                                      URI target, Supplier<List<URI>> replicas, Set<URI> tried) {
        tried.add(target);
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR, target);

        return chain.filter(exchange).onErrorResume(
                error -> isConnectFailure(error) && !exchange.getResponse().isCommitted(),
                error -> replicas.get().stream()
                        .filter(replica -> !tried.contains(replica))
                        .findFirst()
                        .map(next -> {
                            log.warn("Replica unreachable, trying another one: {} -> {} | {}",
                                    target.getAuthority(), next.getAuthority(), error.getMessage());
                            ServerWebExchangeUtils.reset(exchange);
                            return attempt(exchange, chain, next, replicas, tried);
                        })
                        .orElseGet(() -> Mono.error(error)));
    }

    static boolean isConnectFailure(Throwable error) {
        return error instanceof ConnectException || error instanceof NoRouteToHostException;
    }
}
