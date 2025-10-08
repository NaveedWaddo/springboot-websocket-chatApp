package com.ChatApp.ChatApplication;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Type;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.RestTemplateXhrTransport;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.Transport;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;
import org.springframework.web.socket.sockjs.frame.Jackson2SockJsMessageCodec;

import com.ChatApp.ChatApplication.model.ChatMessage;
import com.ChatApp.ChatApplication.model.User;
import com.ChatApp.ChatApplication.repository.ChatMessageRepository;
import com.ChatApp.ChatApplication.repository.UserRepository;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class WebSocketIntegrationTest {

    @LocalServerPort
    private int port;

    // mock the JwtAuthenticationFilter bean so it doesn't block tests
    // (it simply gets replaced with a Mockito mock in the test context)
    @MockBean
    private com.ChatApp.ChatApplication.jwt.JwtAuthenticationFilter jwtAuthenticationFilter;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ChatMessageRepository chatMessageRepository;

    private WebSocketStompClient stompClient;

    @BeforeEach
    void setup() {
        // Build SockJS transports: native WebSocket first, then XHR fallback
        List<Transport> transports = new ArrayList<>();

        // Native websocket transport (may fail in some test envs)
        transports.add(new WebSocketTransport(new StandardWebSocketClient()));

        // XHR fallback transport (RestTemplate-based) - important
        RestTemplate restTemplate = new RestTemplate();
        // Optionally increase timeouts for RestTemplate used by XHR transport:
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(5000);
        rf.setReadTimeout(5000);
        restTemplate.setRequestFactory(rf);

        transports.add(new RestTemplateXhrTransport(restTemplate));

        SockJsClient sockJsClient = new SockJsClient(transports);
        // optional but helpful: use Jackson codec so SockJS frames are decoded/encoded by Jackson
        sockJsClient.setMessageCodec(new Jackson2SockJsMessageCodec());

        stompClient = new WebSocketStompClient(sockJsClient);
        stompClient.setMessageConverter(new MappingJackson2MessageConverter());

        // optional: increase message size/heartbeat/timeouts if you need
        stompClient.setInboundMessageSizeLimit(64 * 1024);
    }

    @AfterEach
    void teardown() {
        if (stompClient != null) {
            stompClient.stop();
        }
    }

    @Test
    void publicMessageSendAndReceive() throws Exception {
        // create test user
        User testUser = new User();
        testUser.setUsername("alice");
        testUser.setPassword("noop"); // password not used by test
        testUser.setEmail("alice@example.com");
        testUser.setOnline(false);
        userRepository.save(testUser);

        // connect and subscribe
        String url = "http://localhost:" + port + "/ws"; // SockJS uses http URL
        StompSession session = connectStomp(url, Collections.emptyMap());

        // future to capture incoming public message
        CompletableFuture<ChatMessage> future = new CompletableFuture<>();

        session.subscribe("/topic/public", new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return ChatMessage.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                future.complete((ChatMessage) payload);
            }
        });

        // send a message to the application endpoint
        ChatMessage send = new ChatMessage();
        send.setSender("alice");
        send.setType(ChatMessage.MessageType.CHAT);
        send.setContent("hello from test");
        send.setTimestamp(LocalDateTime.now());

        session.send("/app/chat.sendMessage", send);

        ChatMessage received = future.get(5, TimeUnit.SECONDS);
        assertThat(received).isNotNull();
        assertThat(received.getContent()).isEqualTo("hello from test");

        // confirm persisted in DB
        List<ChatMessage> saved = chatMessageRepository.findAll();
        assertThat(saved).isNotEmpty();
        assertThat(saved.get(0).getContent()).isEqualTo("hello from test");

        session.disconnect();
    }

    @Test
    void privateMessageRouting() throws Exception {
        // create two users
        User alice = new User();
        alice.setUsername("alice");
        alice.setPassword("noop");
        alice.setEmail("alice@example.com");
        alice.setOnline(false);
        userRepository.save(alice);

        User bob = new User();
        bob.setUsername("bob");
        bob.setPassword("noop");
        bob.setEmail("bob@example.com");
        bob.setOnline(false);
        userRepository.save(bob);

        String url = "http://localhost:" + port + "/ws";

        // connect two stomp sessions representing alice and bob
        StompSession aliceSession = connectStomp(url, Collections.singletonMap("username", "alice"));
        StompSession bobSession = connectStomp(url, Collections.singletonMap("username", "bob"));

        // bob listens on private user queue
        CompletableFuture<ChatMessage> bobFuture = new CompletableFuture<>();
        bobSession.subscribe("/user/queue/private", new StompFrameHandler() {
            @Override public Type getPayloadType(StompHeaders headers) { return ChatMessage.class; }
            @Override public void handleFrame(StompHeaders headers, Object payload) { bobFuture.complete((ChatMessage) payload); }
        });

        // alice sends private message to bob (note: your code uses 'recepient' field name)
        ChatMessage pm = new ChatMessage();
        pm.setSender("alice");
        pm.setRecepient("bob"); // match your controller's expectation
        pm.setType(ChatMessage.MessageType.PRIVATE_MESSAGE);
        pm.setContent("private hello");
        pm.setTimestamp(LocalDateTime.now());

        aliceSession.send("/app/chat.sendPrivateMessage", pm);

        ChatMessage delivered = bobFuture.get(5, TimeUnit.SECONDS);
        assertThat(delivered).isNotNull();
        assertThat(delivered.getContent()).isEqualTo("private hello");

        // DB should have saved it too
        List<ChatMessage> savedPrivates = chatMessageRepository.findAll();
        assertThat(savedPrivates).anyMatch(m -> "private hello".equals(m.getContent()));

        aliceSession.disconnect();
        bobSession.disconnect();
    }

    // helper to connect and wait for connected session
    private StompSession connectStomp(String url, Map<String, String> headers) throws Exception {
        StompHeaders connectHeaders = new StompHeaders();
        headers.forEach(connectHeaders::add);

        CompletableFuture<StompSession> future = new CompletableFuture<>();
        stompClient.connect(url, new StompSessionHandlerAdapter() {
            @Override
            public void afterConnected(StompSession session, StompHeaders connectedHeaders) {
                future.complete(session);
            }
            @Override
            public void handleTransportError(StompSession session, Throwable exception) {
                future.completeExceptionally(exception);
            }
        }, connectHeaders);

        // increase timeout a bit so SockJS fallback has time to negotiate
        return future.get(10, TimeUnit.SECONDS);
    }
}
