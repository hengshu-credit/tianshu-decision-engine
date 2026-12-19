package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.CloseReason;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/** 在控制台鉴权之后升级连接。上游地址仅由服务端分配，不接受 Viewer 提交的任意 target。 */
public final class OfficeSocket extends Endpoint implements WebSocket.Listener {
    private record Frame(boolean binary, Object payload, int bytes) {}

    private final HttpClient client;
    private final URI target;
    private final List<String> protocols;
    private final Queue<Frame> pending = new ConcurrentLinkedQueue<>();
    private final AtomicLong pendingBytes = new AtomicLong();
    private volatile Session browser;
    private volatile WebSocket gateway;
    private volatile boolean closed;

    private OfficeSocket(HttpClient client, URI target, List<String> protocols) {
        this.client = client;
        this.target = target;
        this.protocols = protocols;
    }

    static void upgrade(HttpClient client, AiOffice.Draft draft, String channel,
                        HttpServletRequest req, HttpServletResponse res) throws IOException, DeploymentException {
        String origin = req.getHeader("Origin");
        if (origin == null || URI.create(origin).getAuthority() == null
                || !URI.create(origin).getAuthority().equalsIgnoreCase(req.getHeader("Host")))
            throw new ConsoleAccessDeniedException("Office 编辑只允许同源连接");
        String route = switch (channel) {
            case "events" -> "/events";
            case "comb" -> "/universer-api/comb/connect";
            default -> throw new IllegalArgumentException("无效的编辑通道");
        };
        String query = req.getQueryString();
        if (query != null && (query.length() > 4096 || !query.matches("[A-Za-z0-9_=%&.~-]+")))
            throw new IllegalArgumentException("无效的连接参数");
        var target = URI.create("ws://127.0.0.1:" + draft.port + draft.prefix() + route
                + (query == null ? "" : "?" + query));
        var socket = new OfficeSocket(client, target, protocols(req.getHeader("Sec-WebSocket-Protocol")));
        var container = (ServerContainer) req.getServletContext().getAttribute(ServerContainer.class.getName());
        var config = ServerEndpointConfig.Builder.create(OfficeSocket.class, req.getRequestURI())
                .configurator(new ServerEndpointConfig.Configurator() {
                    @Override public <T> T getEndpointInstance(Class<T> type) { return type.cast(socket); }
                }).build();
        try {
            // 先完成浏览器侧升级，再异步连接 Univer。上游启动或握手较慢时，
            // 浏览器不会先收到 502 并触发 Viewer 的重复重连。
            container.upgradeHttpToWebSocket(req, res, config, Map.of());
        } catch (IOException | DeploymentException | RuntimeException error) {
            socket.closeAll();
            throw error;
        }
    }

    private static List<String> protocols(String header) {
        if (header == null || header.isBlank()) return List.of();
        var values = Arrays.stream(header.split(","))
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .toList();
        if (values.size() > 8 || values.stream().anyMatch(value -> value.length() > 128
                || !value.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")))
            throw new IllegalArgumentException("无效的 WebSocket 子协议");
        return List.copyOf(values);
    }

    @Override public void onOpen(Session session, EndpointConfig config) {
        browser = session;
        session.setMaxTextMessageBufferSize(AiFiles.MAX_BYTES);
        session.setMaxBinaryMessageBufferSize(AiFiles.MAX_BYTES);
        session.addMessageHandler(String.class, message -> sendToGateway(new Frame(false, message, message.length())));
        session.addMessageHandler(ByteBuffer.class, bytes -> {
            var copy = bytes.asReadOnlyBuffer();
            sendToGateway(new Frame(true, copy, copy.remaining()));
        });
        connectUpstream();
    }

    private void connectUpstream() {
        var builder = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(6));
        if (!protocols.isEmpty())
            builder.subprotocols(protocols.get(0), protocols.subList(1, protocols.size()).toArray(String[]::new));
        builder.buildAsync(target, this).whenComplete((ws, error) -> {
            if (error != null || closed) {
                if (ws != null) ws.abort();
                closeAll();
                return;
            }
            synchronized (this) {
                gateway = ws;
                Frame frame;
                while ((frame = pending.poll()) != null) {
                    pendingBytes.addAndGet(-frame.bytes());
                    sendFrame(ws, frame);
                }
            }
            ws.request(1);
        });
    }

    private synchronized void sendToGateway(Frame frame) {
        if (closed) return;
        var ws = gateway;
        if (ws != null && !ws.isOutputClosed()) {
            sendFrame(ws, frame);
            return;
        }
        if (pendingBytes.addAndGet(frame.bytes()) > AiFiles.MAX_BYTES) {
            pendingBytes.addAndGet(-frame.bytes());
            closeAll();
            return;
        }
        pending.add(frame);
    }

    private static void sendFrame(WebSocket ws, Frame frame) {
        if (frame.binary()) ws.sendBinary((ByteBuffer) frame.payload(), true);
        else ws.sendText((String) frame.payload(), true);
    }

    @Override public void onClose(Session session, CloseReason reason) { closeAll(); }
    @Override public void onError(Session session, Throwable cause) { closeAll(); }

    @Override public void onOpen(WebSocket ws) { /* 上游打开后由完成回调发送缓存帧 */ }
    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence text, boolean last) {
        try {
            var session = browser;
            if (session == null || !session.isOpen()) throw new IOException("浏览器连接已关闭");
            session.getBasicRemote().sendText(text.toString(), last);
            ws.request(1);
        } catch (IOException | IllegalStateException error) {
            closeAll();
        }
        return null;
    }
    @Override public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer bytes, boolean last) {
        try {
            var session = browser;
            if (session == null || !session.isOpen()) throw new IOException("浏览器连接已关闭");
            session.getBasicRemote().sendBinary(bytes, last);
            ws.request(1);
        } catch (IOException | IllegalStateException error) {
            closeAll();
        }
        return null;
    }
    @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
        closeAll();
        return null;
    }
    @Override public void onError(WebSocket ws, Throwable cause) { closeAll(); }

    private synchronized void closeAll() {
        if (closed) return;
        closed = true;
        pending.clear();
        pendingBytes.set(0);
        var ws = gateway;
        if (ws != null) ws.abort();
        try {
            if (browser != null && browser.isOpen()) browser.close();
        } catch (IOException ignored) { /* 对端已断开 */ }
    }
}
