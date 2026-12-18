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
import java.util.Map;
import java.util.concurrent.CompletionStage;

/** 在控制台鉴权之后升级连接。上游地址仅由服务端分配，不接受 Viewer 提交的任意 target。 */
public final class OfficeSocket extends Endpoint implements WebSocket.Listener {
    private volatile Session browser;
    private WebSocket gateway;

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
        var socket = new OfficeSocket();
        var target = URI.create("ws://127.0.0.1:" + draft.port + draft.prefix() + route + (query == null ? "" : "?" + query));
        socket.gateway = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(6)).buildAsync(target, socket).join();
        var container = (ServerContainer) req.getServletContext().getAttribute(ServerContainer.class.getName());
        var config = ServerEndpointConfig.Builder.create(OfficeSocket.class, req.getRequestURI())
                .configurator(new ServerEndpointConfig.Configurator() {
                    @Override public <T> T getEndpointInstance(Class<T> type) { return type.cast(socket); }
                }).build();
        try {
            container.upgradeHttpToWebSocket(req, res, config, Map.of());
        } catch (IOException | DeploymentException | RuntimeException error) {
            socket.gateway.abort();
            throw error;
        }
    }

    @Override public void onOpen(Session session, EndpointConfig config) {
        browser = session;
        session.setMaxTextMessageBufferSize(AiFiles.MAX_BYTES);
        session.setMaxBinaryMessageBufferSize(AiFiles.MAX_BYTES);
        session.addMessageHandler(String.class, message -> gateway.sendText(message, true).join());
        session.addMessageHandler(ByteBuffer.class, bytes -> gateway.sendBinary(bytes, true).join());
        gateway.request(1);
    }
    @Override public void onClose(Session session, CloseReason reason) { gateway.abort(); }
    @Override public void onError(Session session, Throwable cause) { gateway.abort(); }

    @Override public void onOpen(WebSocket ws) { /* 等待客户端会话就绪后请求首帧 */ }
    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence text, boolean last) {
        try {
            browser.getBasicRemote().sendText(text.toString(), last);
            ws.request(1);
        } catch (IOException | IllegalStateException error) { ws.abort(); closeBrowser(); }
        return null;
    }
    @Override public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer bytes, boolean last) {
        try {
            browser.getBasicRemote().sendBinary(bytes, last);
            ws.request(1);
        } catch (IOException | IllegalStateException error) { ws.abort(); closeBrowser(); }
        return null;
    }
    @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
        closeBrowser();
        return null;
    }
    @Override public void onError(WebSocket ws, Throwable cause) { closeBrowser(); }
    private void closeBrowser() {
        try { if (browser != null && browser.isOpen()) browser.close(); }
        catch (IOException ignored) { /* 对端已断开 */ }
    }
}
