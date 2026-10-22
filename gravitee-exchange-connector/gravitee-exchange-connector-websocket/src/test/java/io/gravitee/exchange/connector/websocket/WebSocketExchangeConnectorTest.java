/*
 * Copyright © 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.exchange.connector.websocket;

import static org.assertj.core.api.Assertions.assertThat;

import io.gravitee.exchange.api.command.Command;
import io.gravitee.exchange.api.command.hello.HelloReply;
import io.gravitee.exchange.api.configuration.IdentifyConfiguration;
import io.gravitee.exchange.api.websocket.protocol.ProtocolAdapter;
import io.gravitee.exchange.api.websocket.protocol.ProtocolExchange;
import io.gravitee.exchange.api.websocket.protocol.ProtocolVersion;
import io.gravitee.exchange.connector.websocket.client.WebSocketClientConfiguration;
import io.gravitee.exchange.connector.websocket.client.WebSocketConnectorClientFactory;
import io.gravitee.exchange.connector.websocket.exception.WebSocketConnectorException;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.internal.CloseableResource;
import io.vertx.core.internal.VertxInternal;
import io.vertx.junit5.Checkpoint;
import io.vertx.junit5.VertxTestContext;
import io.vertx.rxjava3.core.http.ServerWebSocket;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.TestSocketUtils;

/**
 * @author Guillaume LAMIRAND (guillaume.lamirand at graviteesource.com)
 * @author GraviteeSource Team
 */
class WebSocketExchangeConnectorTest extends AbstractWebSocketConnectorTest {

    private MockEnvironment environment;
    private WebSocketExchangeConnector websocketExchangeConnector;

    @BeforeEach
    public void beforeEach() {
        environment = new MockEnvironment();
        environment.setProperty("exchange.connector.ws.endpoints[0]", "http://localhost:%s".formatted(serverPort));
        WebSocketConnectorClientFactory webSocketConnectorClientFactory = new WebSocketConnectorClientFactory(
            vertx,
            new WebSocketClientConfiguration(new IdentifyConfiguration(environment))
        );
        this.websocketExchangeConnector = new WebSocketExchangeConnector(
            ProtocolVersion.V1,
            List.of(),
            List.of(),
            List.of(),
            vertx,
            webSocketConnectorClientFactory,
            exchangeSerDe
        );
    }

    @AfterEach
    public void afterEach() {
        websocketServerHandler = null;
    }

    @Test
    void should_initialize_connector_including_hello_handshake() {
        websocketServerHandler = serverWebSocket -> this.replyHello(serverWebSocket, protocolAdapter(ProtocolVersion.V1));
        websocketExchangeConnector.initialize().test().awaitDone(30, TimeUnit.SECONDS).assertComplete();
    }

    @Test
    void should_not_fail_with_timeout_when_initializing_connector_without_hello_reply() {
        websocketExchangeConnector.initialize().test().assertNotComplete();
    }

    @Test
    void should_not_fail_with_timeout_when_initializing_connector_without_endpoint() {
        environment.setProperty("exchange.connector.ws.endpoints[0]", "");
        websocketExchangeConnector.initialize().test().assertError(WebSocketConnectorException.class);
    }

    @Test
    void should_not_reconnect_after_hello_handshake_failure(VertxTestContext testContext) throws InterruptedException {
        AtomicReference<ServerWebSocket> ws = new AtomicReference<>();
        Checkpoint checkpoint = testContext.checkpoint(1);
        websocketServerHandler = serverWebSocket -> {
            ProtocolAdapter protocolAdapter = protocolAdapter(ProtocolVersion.V1);
            serverWebSocket.binaryMessageHandler(buffer -> {
                ProtocolExchange websocketExchange = protocolAdapter.read(buffer);
                Command<?> command = websocketExchange.asCommand();
                HelloReply helloReply = new HelloReply(command.getId(), "onError");
                serverWebSocket
                    .writeBinaryMessage(
                        protocolAdapter.write(
                            ProtocolExchange.builder()
                                .type(ProtocolExchange.Type.REPLY)
                                .exchangeType(helloReply.getType())
                                .exchange(helloReply)
                                .build()
                        )
                    )
                    .subscribe();
            });
            ws.set(serverWebSocket);
            checkpoint.flag();
        };
        // Initialize first
        websocketExchangeConnector.initialize().test().awaitDone(10, TimeUnit.SECONDS).assertError(WebSocketConnectorException.class);
    }

    @Test
    void should_retry_initialize_on_retryable_exception(VertxTestContext testContext) throws InterruptedException {
        AtomicReference<ServerWebSocket> ws = new AtomicReference<>();
        Checkpoint checkpoint = testContext.checkpoint(2);
        websocketServerHandler = serverWebSocket -> {
            replyHello(serverWebSocket, protocolAdapter(ProtocolVersion.V1));
            ws.set(serverWebSocket);
            checkpoint.flag();
        };
        // Initialize first
        websocketExchangeConnector.initialize().test().awaitDone(10, TimeUnit.SECONDS).assertComplete();

        // Close websocket to execute reconnect
        ws.get().close((short) 1001);
    }

    @Test
    void should_reuse_one_websocket_client_across_reconnections() throws Exception {
        AtomicReference<ServerWebSocket> ws = new AtomicReference<>();
        AtomicInteger connections = new AtomicInteger();
        websocketServerHandler = serverWebSocket -> {
            replyHello(serverWebSocket, protocolAdapter(ProtocolVersion.V1));
            ws.set(serverWebSocket);
            connections.incrementAndGet();
        };
        long before = registeredWebSocketClients();
        websocketExchangeConnector.initialize().test().awaitDone(10, TimeUnit.SECONDS).assertComplete();

        for (int i = 2; i <= 4; i++) {
            ws.get().close((short) 1001);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (connections.get() < i && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(connections.get()).isEqualTo(i);
        }

        assertThat(registeredWebSocketClients() - before).isEqualTo(1);
        websocketExchangeConnector.close().test().awaitDone(10, TimeUnit.SECONDS).assertComplete();
    }

    @Test
    void should_reuse_one_websocket_client_across_failed_connection_attempts() throws Exception {
        environment.setProperty(
            "exchange.connector.ws.endpoints[0]",
            "http://localhost:%s".formatted(TestSocketUtils.findAvailableTcpPort())
        );
        long before = registeredWebSocketClients();

        // Backoff starts at 1 s and grows by 1.5: a few seconds cover several failed attempts.
        websocketExchangeConnector.initialize().test().awaitDone(4, TimeUnit.SECONDS).dispose();

        assertThat(registeredWebSocketClients() - before).isEqualTo(1);
    }

    /**
     * Vert.x keeps every client it creates in the private {@code children} map of its owner's close future, and only
     * releases them when that owner closes. Counting them is the only way to observe from a test that a client is
     * retained for the whole life of the node rather than released after the call that created it.
     * Since Vert.x 5.2, each client is registered behind a {@link CloseableResource} hook.
     */
    private long registeredWebSocketClients() throws Exception {
        Object closeFuture = ((VertxInternal) vertx.getDelegate()).closeFuture();
        Field childrenField = closeFuture.getClass().getDeclaredField("children");
        childrenField.setAccessible(true);
        Map<?, ?> children = (Map<?, ?>) childrenField.get(closeFuture);
        return children == null
            ? 0
            : children
                .keySet()
                .stream()
                .map(child -> child instanceof CloseableResource<?> resource ? resource.get() : child)
                .filter(WebSocketClient.class::isInstance)
                .count();
    }
}
