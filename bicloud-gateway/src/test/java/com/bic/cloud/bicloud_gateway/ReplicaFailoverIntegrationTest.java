package com.bic.cloud.bicloud_gateway;

import com.bic.cloud.bicloud_gateway.docker.GatewayNetworkManager;
import com.bic.cloud.bicloud_gateway.registry.RouteRegistry;
import com.sun.net.httpserver.HttpServer;
import io.netty.channel.ChannelOption;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Sends real requests through the gateway to a service whose replicas are a
 * local HTTP server and a port nobody listens on, i.e. a replica that just died.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "bicloud.gateway.reconcile-initial-delay-ms=600000")
class ReplicaFailoverIntegrationTest {

    private static final int REQUESTS = 6;

    static {
        System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
    }

    @LocalServerPort
    private int gatewayPort;

    @Autowired
    private RouteRegistry registry;

    @Autowired
    private reactor.netty.http.client.HttpClient upstreamClient;

    @MockitoBean
    private GatewayNetworkManager networkManager;

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<String> receivedBodies = new CopyOnWriteArrayList<>();
    private HttpServer live;
    private int livePort;
    private int deadPort;

    @BeforeEach
    void setUp() throws Exception {
        live = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        live.createContext("/", ex -> {
            receivedBodies.add(new String(ex.getRequestBody().readAllBytes()));
            if (!ex.getRequestURI().getPath().endsWith("/drop")) {
                ex.sendResponseHeaders(204, -1);
            }
            ex.close(); // without a response the connection is just dropped
        });
        live.start();
        livePort = live.getAddress().getPort();
        try (ServerSocket unused = new ServerSocket(0)) {
            deadPort = unused.getLocalPort();
        }
    }

    @AfterEach
    void tearDown() {
        for (String service : List.of("web", "other")) {
            registry.deregister("demo", service, "127.0.0.1", livePort);
            registry.deregister("demo", service, "127.0.0.1", deadPort);
        }
        registry.deregister("shop", "web", "127.0.0.1", livePort);
        live.stop(0);
    }

    @Test
    @DisplayName("a request for a dead replica is served by another one, body included")
    void failsOverToLiveReplica() throws Exception {
        register("demo", "web", deadPort);
        register("demo", "web", livePort);

        for (int i = 0; i < REQUESTS; i++) {
            assertThat(post("/orders", "order-" + i)).isEqualTo(204);
        }

        assertThat(receivedBodies)
                .containsExactly("order-0", "order-1", "order-2", "order-3", "order-4", "order-5");
    }

    @Test
    @DisplayName("mesh requests fail over as well")
    void meshRequestFailsOver() throws Exception {
        when(networkManager.projectForIp(anyString())).thenReturn(Optional.of("demo"));
        register("demo", "web", deadPort);
        register("demo", "web", livePort);

        for (int i = 0; i < REQUESTS; i++) {
            assertThat(post("/_bicloud/mesh/demo/web/orders", "order-" + i)).isEqualTo(204);
        }

        assertThat(receivedBodies).hasSize(REQUESTS);
    }

    @Test
    @DisplayName("a request that reached a replica is never sent again")
    void deliveredRequestIsNotRetried() throws Exception {
        register("demo", "web", livePort);
        register("demo", "web", deadPort);

        for (int i = 0; i < REQUESTS; i++) {
            assertThat(post("/drop", "order-" + i)).isGreaterThanOrEqualTo(500);
        }

        assertThat(receivedBodies).doesNotHaveDuplicates().hasSize(REQUESTS);
    }

    @Test
    @DisplayName("failover never leaves the service: other services and projects are not tried")
    void failoverStaysWithinTheService() throws Exception {
        register("demo", "web", deadPort);
        register("demo", "other", livePort);
        register("shop", "web", livePort);

        assertThat(post("/orders", "order")).isEqualTo(502);

        assertThat(receivedBodies).isEmpty();
    }

    @Test
    @DisplayName("connecting to a replica that does not answer is given up quickly")
    void connectTimeoutIsShort() {
        assertThat(upstreamClient.configuration().options().get(ChannelOption.CONNECT_TIMEOUT_MILLIS))
                .isEqualTo(2000);
    }

    private void register(String project, String service, int port) {
        registry.register(project, service, "127.0.0.1", port, service + "-" + port, true);
    }

    private int post(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gatewayPort + path))
                .header("Host", "web.demo.bicloud.local")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
