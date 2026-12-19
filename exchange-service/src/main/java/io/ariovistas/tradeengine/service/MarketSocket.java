package io.ariovistas.tradeengine.service;

import java.net.URI;
import java.util.Arrays;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Public market-data stream at {@code /ws/market?runId=..&symbol=..} (C13). The server sends one
 * snapshot, then one delta per committed batch. A client that sends the text {@code resync} gets a
 * fresh snapshot. Each session has a bounded send buffer; a client that falls behind is closed
 * with code 4008 and must reconnect, which starts again from a snapshot. Browser origins are
 * checked against {@code tradeengine.ws.allowed-origins}.
 */
@Configuration
@EnableWebSocket
class MarketSocket implements WebSocketConfigurer {

    private final MarketHub hub;
    private final RunRegistry runs;
    private final String[] origins;
    private final int maxSessions;
    private final int bufferBytes;

    MarketSocket(MarketHub hub, RunRegistry runs,
                 @Value("${tradeengine.ws.allowed-origins}") String origins,
                 @Value("${tradeengine.ws.max-sessions:200}") int maxSessions,
                 @Value("${tradeengine.ws.buffer-bytes:262144}") int bufferBytes) {
        this.hub = hub;
        this.runs = runs;
        this.origins = Arrays.stream(origins.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toArray(String[]::new);
        this.maxSessions = maxSessions;
        this.bufferBytes = bufferBytes;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(new Handler(), "/ws/market").setAllowedOrigins(origins);
    }

    final class Handler extends TextWebSocketHandler {
        @Override
        public void afterConnectionEstablished(WebSocketSession raw) throws Exception {
            WebSocketSession session = new ConcurrentWebSocketSessionDecorator(raw, 5_000, bufferBytes,
                    ConcurrentWebSocketSessionDecorator.OverflowStrategy.TERMINATE);
            if (hub.sessions() >= maxSessions) {
                session.close(new CloseStatus(4029, "too many market-data sessions"));
                return;
            }
            URI uri = session.getUri();
            Map<String, String> q = uri == null ? Map.of()
                    : UriComponentsBuilder.fromUri(uri).build().getQueryParams().toSingleValueMap();
            String runId = q.get("runId");
            String symbol = q.get("symbol");
            if (runId == null || symbol == null || !runs.all().containsKey(runId)) {
                session.close(new CloseStatus(4004, "unknown run or symbol"));
                return;
            }
            if (!hub.subscribe(session, runId, symbol)) session.close(new CloseStatus(4004, "unknown run or symbol"));
        }

        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) {
            if ("resync".equals(message.getPayload().strip())) hub.resend(session);
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            hub.unsubscribe(session);
        }

        @Override
        public void handleTransportError(WebSocketSession session, Throwable exception) {
            hub.unsubscribe(session);
        }
    }
}
