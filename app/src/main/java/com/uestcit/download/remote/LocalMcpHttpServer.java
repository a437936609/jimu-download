package com.uestcit.download.remote;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 纯 Java {@link ServerSocket} 局域网直连 HTTP/1.1 服务（0.0.0.0:&lt;port&gt;）：
 * - GET  /health               → 运行状态与非敏感 deviceMeta（不泄露配对码/token）
 * - POST /pair/claim           → 一次性配对认领，成功后签发 256-bit token 并触发全屏红框
 * - POST /rpc                  → Authorization: Bearer &lt;token&gt; → 转发给 {@link RemoteRpcDispatcher}
 * - GET  /screenshot           → Authorization: Bearer &lt;token&gt; → 直接输出 image/jpeg 或 image/png
 * - POST /session/disconnect   → Authorization: Bearer &lt;token&gt; → 断开并立即撤除红框
 */
public final class LocalMcpHttpServer {

    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 45_000;

    public interface Callbacks {
        JSONObject getDeviceMeta();

        PairingSessionManager.ClaimResult onLanPairClaim(String pairCode, String clientName, String peerAddr);

        boolean validateLanToken(String token);

        JSONObject executeRpc(String method, JSONObject params) throws Exception;

        byte[] captureScreenshot(JSONObject params, String[] outMime) throws Exception;

        void onLanClientDisconnect();

        String getCurrentStateName();

        long getSessionExpiresAtMs();
    }

    private final int desiredPort;
    private final RemoteAuditLog auditLog;
    private final Callbacks callbacks;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private ServerSocket serverSocket;
    private ExecutorService executor;
    private volatile int boundPort = -1;

    public LocalMcpHttpServer(int port, RemoteAuditLog auditLog, Callbacks callbacks) {
        this.desiredPort = port;
        this.auditLog = auditLog;
        this.callbacks = callbacks;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public boolean isRunning() {
        return running.get();
    }

    public synchronized void start() throws IOException {
        if (running.get()) {
            return;
        }
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", desiredPort), 32);
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running.set(true);
        this.executor = Executors.newCachedThreadPool();
        this.executor.execute(this::acceptLoop);
        auditLog.info("lan-http", "局域网直连 HTTP 服务已监听 0.0.0.0:" + boundPort);
    }

    public synchronized void stop() {
        boolean wasRunning = running.getAndSet(false);
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // ignore
            }
            serverSocket = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        boundPort = -1;
        if (wasRunning) {
            auditLog.info("lan-http", "局域网直连 HTTP 服务已停止");
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                final Socket client = serverSocket.accept();
                ExecutorService pool = this.executor;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleSocket(client));
                } else {
                    closeQuietly(client);
                }
            } catch (SocketException se) {
                if (running.get()) {
                    auditLog.warn("lan-http", "accept 异常：" + se.getMessage());
                }
                break;
            } catch (IOException ioe) {
                if (running.get()) {
                    auditLog.warn("lan-http", "accept IO 异常：" + ioe.getMessage());
                }
            }
        }
    }

    private void handleSocket(Socket socket) {
        try {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 16384);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 16384);

            HttpRequest req = parseRequest(in);
            if (req == null) {
                return;
            }
            String remoteIp = socket.getInetAddress() == null
                    ? "" : socket.getInetAddress().getHostAddress();
            routeRequest(req, remoteIp, out);
            out.flush();
        } catch (Throwable t) {
            // 连接异常静默关闭
        } finally {
            closeQuietly(socket);
        }
    }

    private void routeRequest(HttpRequest req, String remoteIp, OutputStream out) throws Exception {
        if ("OPTIONS".equals(req.method)) {
            writeResponse(out, 204, "No Content", "text/plain", new byte[0]);
            return;
        }

        if ("GET".equals(req.method) && "/health".equals(req.path)) {
            JSONObject body = new JSONObject();
            body.put("ok", true);
            body.put("state", callbacks.getCurrentStateName());
            body.put("deviceMeta", callbacks.getDeviceMeta());
            writeJson(out, 200, body);
            return;
        }

        if ("POST".equals(req.method) && "/pair/claim".equals(req.path)) {
            JSONObject payload = parseJsonBody(req.body);
            String pairCode = payload.optString("pairCode", payload.optString("pair_code", ""));
            String clientName = payload.optString("clientName", payload.optString("client_name", "LAN-MCP"));
            PairingSessionManager.ClaimResult res = callbacks.onLanPairClaim(pairCode, clientName, remoteIp);
            if (res.ok) {
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("sessionId", res.sessionId);
                ok.put("sessionToken", res.sessionToken);
                ok.put("expiresAt", res.expiresAtMs);
                ok.put("deviceMeta", callbacks.getDeviceMeta());
                writeJson(out, 200, ok);
            } else {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("code", res.errorCode);
                err.put("error", res.errorMessage);
                writeJson(out, res.httpStatus, err);
            }
            return;
        }

        // 以下端点均需要有效 Bearer Token
        String state = callbacks.getCurrentStateName();
        if (!"paired".equals(state)) {
            JSONObject err = new JSONObject();
            err.put("ok", false);
            err.put("error", "session_not_paired");
            writeJson(out, 410, err);
            return;
        }

        String token = extractBearerToken(req.headers.get("authorization"));
        if (token == null || !callbacks.validateLanToken(token)) {
            JSONObject err = new JSONObject();
            err.put("ok", false);
            err.put("error", "unauthorized");
            writeJson(out, 401, err);
            return;
        }

        if ("POST".equals(req.method) && "/rpc".equals(req.path)) {
            JSONObject payload = parseJsonBody(req.body);
            String method = payload.optString("method", "").trim();
            JSONObject params = payload.optJSONObject("params");
            if (method.isEmpty()) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "missing method");
                writeJson(out, 400, err);
                return;
            }
            try {
                JSONObject result = callbacks.executeRpc(method, params == null ? new JSONObject() : params);
                JSONObject resp = new JSONObject();
                resp.put("ok", true);
                resp.put("result", result);
                long exp = callbacks.getSessionExpiresAtMs();
                if (exp > 0L) {
                    resp.put("expiresAt", exp);
                }
                writeJson(out, 200, resp);
            } catch (Throwable t) {
                JSONObject resp = new JSONObject();
                resp.put("ok", false);
                resp.put("error", t.getMessage() == null
                        ? t.getClass().getSimpleName() : t.getMessage());
                long exp = callbacks.getSessionExpiresAtMs();
                if (exp > 0L) {
                    resp.put("expiresAt", exp);
                }
                writeJson(out, 200, resp);
            }
            return;
        }

        if ("GET".equals(req.method) && "/screenshot".equals(req.path)) {
            JSONObject params = queryToJson(req.query);
            String[] outMime = new String[]{"image/jpeg"};
            try {
                byte[] img = callbacks.captureScreenshot(params, outMime);
                String mime = (outMime[0] == null || outMime[0].isEmpty()) ? "image/jpeg" : outMime[0];
                writeResponse(out, 200, "OK", mime, img);
            } catch (Throwable t) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", t.getMessage() == null
                        ? t.getClass().getSimpleName() : t.getMessage());
                writeJson(out, 500, err);
            }
            return;
        }

        if ("POST".equals(req.method) && "/session/disconnect".equals(req.path)) {
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            writeJson(out, 200, ok);
            out.flush();
            callbacks.onLanClientDisconnect();
            return;
        }

        JSONObject notFound = new JSONObject();
        notFound.put("ok", false);
        notFound.put("error", "not_found");
        writeJson(out, 404, notFound);
    }

    private static HttpRequest parseRequest(InputStream in) throws IOException {
        String requestLine = readLine(in, MAX_HEADER_BYTES);
        if (requestLine == null || requestLine.isEmpty()) {
            return null;
        }
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            return null;
        }
        String method = parts[0].trim().toUpperCase(Locale.US);
        String rawTarget = parts[1].trim();
        String path = rawTarget;
        String query = "";
        int qIdx = rawTarget.indexOf('?');
        if (qIdx >= 0) {
            path = rawTarget.substring(0, qIdx);
            query = rawTarget.substring(qIdx + 1);
        }

        Map<String, String> headers = new HashMap<>();
        int totalHeaderBytes = requestLine.length();
        while (true) {
            String line = readLine(in, MAX_HEADER_BYTES);
            if (line == null || line.isEmpty()) {
                break;
            }
            totalHeaderBytes += line.length();
            if (totalHeaderBytes > MAX_HEADER_BYTES) {
                throw new IOException("HTTP headers too large");
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String v = line.substring(colon + 1).trim();
                headers.put(k, v);
            }
        }

        byte[] body = new byte[0];
        String clStr = headers.get("content-length");
        if (clStr != null) {
            int contentLen = Integer.parseInt(clStr);
            if (contentLen < 0 || contentLen > MAX_BODY_BYTES) {
                throw new IOException("Invalid Content-Length: " + contentLen);
            }
            if (contentLen > 0) {
                body = new byte[contentLen];
                int read = 0;
                while (read < contentLen) {
                    int n = in.read(body, read, contentLen - read);
                    if (n < 0) {
                        throw new IOException("Unexpected EOF reading HTTP body");
                    }
                    read += n;
                }
            }
        }
        return new HttpRequest(method, path, query, headers, body);
    }

    private static String readLine(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                baos.write(b);
                if (baos.size() > maxLen) {
                    throw new IOException("HTTP header line too long");
                }
            }
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static JSONObject parseJsonBody(byte[] body) {
        if (body == null || body.length == 0) {
            return new JSONObject();
        }
        try {
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONObject queryToJson(String query) {
        JSONObject obj = new JSONObject();
        if (query == null || query.isEmpty()) {
            return obj;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            try {
                String k = URLDecoder.decode(eq >= 0 ? pair.substring(0, eq) : pair, "UTF-8");
                String v = eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), "UTF-8") : "";
                if ("scale".equals(k)) {
                    obj.put(k, Double.parseDouble(v));
                } else if ("quality".equals(k) || "displayId".equals(k) || "display_id".equals(k)) {
                    obj.put(k, Integer.parseInt(v));
                } else {
                    obj.put(k, v);
                }
            } catch (Exception ignored) {
                // ignore malformed param
            }
        }
        return obj;
    }

    private static String extractBearerToken(String authHeader) {
        if (authHeader == null) {
            return null;
        }
        String trimmed = authHeader.trim();
        if (trimmed.length() > 7 && trimmed.substring(0, 7).equalsIgnoreCase("Bearer ")) {
            return trimmed.substring(7).trim();
        }
        return null;
    }

    private static void writeJson(OutputStream out, int status, JSONObject json) throws IOException {
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        writeResponse(out, status, reasonPhrase(status), "application/json; charset=utf-8", bytes);
    }

    private static void writeResponse(OutputStream out, int status, String reason,
                                      String contentType, byte[] body) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Headers: Authorization, Content-Type\r\n");
        sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (body.length > 0) {
            out.write(body);
        }
    }

    private static String reasonPhrase(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 404:
                return "Not Found";
            case 410:
                return "Gone";
            case 429:
                return "Too Many Requests";
            case 500:
            default:
                return "Internal Server Error";
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    private static final class HttpRequest {
        final String method;
        final String path;
        final String query;
        final Map<String, String> headers;
        final byte[] body;

        HttpRequest(String method, String path, String query,
                    Map<String, String> headers, byte[] body) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.headers = headers;
            this.body = body;
        }
    }
}
