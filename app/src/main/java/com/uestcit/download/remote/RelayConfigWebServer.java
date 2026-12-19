package com.uestcit.download.remote;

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
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 手机扫码填写自定义转发配置的临时局域网 HTTP 服务（纯 Java，零 Android 依赖）：
 * - 仅在用户打开「手机扫码填写」弹窗时短暂启动，提交成功或关闭弹窗立即停止
 * - 绑定随机 12 位一次性 Token，所有请求必须携带 {@code ?t=<token>} 或 {@code X-Token}
 * - {@code GET /config}  → 返回自包含深色移动端表单页（支持整段粘贴智能解析与单独微调）
 * - {@code POST /config} → 校验并解析转发地址与密钥，回调给车机持久化
 */
public final class RelayConfigWebServer {

    private static final int PREFERRED_PORT = 18755;
    private static final int MAX_HEADER_BYTES = 8 * 1024;
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 15_000;
    private static final char[] TOKEN_ALPHABET =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray();

    public interface Listener {
        void onConfigSubmitted(String relayUrl, String relaySecret);
    }

    private final int desiredPort;
    private final String initialUrl;
    private final String initialSecret;
    private final Listener listener;
    private final String token;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private ServerSocket serverSocket;
    private ExecutorService executor;
    private volatile int boundPort = -1;

    public RelayConfigWebServer(String initialUrl, String initialSecret, Listener listener) {
        this(PREFERRED_PORT, initialUrl, initialSecret, listener);
    }

    public RelayConfigWebServer(int desiredPort, String initialUrl, String initialSecret,
                                Listener listener) {
        this.desiredPort = desiredPort;
        this.initialUrl = initialUrl == null ? "" : initialUrl.trim();
        this.initialSecret = initialSecret == null ? "" : initialSecret.trim();
        this.listener = listener;
        this.token = randomToken(12);
    }

    public String getToken() {
        return token;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public boolean isRunning() {
        return running.get();
    }

    public String buildUrl(String lanIp) {
        return "http://" + lanIp + ":" + boundPort + "/config?t=" + token;
    }

    public synchronized void start() throws IOException {
        if (running.get()) {
            return;
        }
        ServerSocket ss = bindPreferredOrEphemeral(desiredPort);
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running.set(true);
        this.executor = Executors.newCachedThreadPool();
        this.executor.execute(this::acceptLoop);
    }

    public synchronized void stop() {
        running.set(false);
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
    }

    private static ServerSocket bindPreferredOrEphemeral(int port) throws IOException {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", Math.max(0, port)), 16);
            return ss;
        } catch (IOException firstErr) {
            if (port == 0) {
                throw firstErr;
            }
            ServerSocket fallback = new ServerSocket();
            fallback.setReuseAddress(true);
            fallback.bind(new InetSocketAddress("0.0.0.0", 0), 16);
            return fallback;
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
            } catch (SocketException ignored) {
                break;
            } catch (IOException ignored) {
                // continue while running
            }
        }
    }

    private void handleSocket(Socket socket) {
        try {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 8192);

            HttpRequest req = parseRequest(in, out);
            if (req == null) {
                out.flush();
                return;
            }
            routeRequest(req, out);
            out.flush();
        } catch (Throwable ignored) {
            // ignore transient client errors
        } finally {
            closeQuietly(socket);
        }
    }

    private void routeRequest(HttpRequest req, OutputStream out) throws Exception {
        if ("OPTIONS".equals(req.method)) {
            writeResponse(out, 204, "No Content", "text/plain; charset=utf-8", "");
            return;
        }

        String reqToken = queryParam(req.query, "t");
        if (reqToken == null || reqToken.isEmpty()) {
            reqToken = req.headers.get("x-token");
        }
        if (!constantTimeEquals(token, reqToken)) {
            writeJson(out, 403, "{\"ok\":false,\"error\":\"forbidden\"}");
            return;
        }

        if ("GET".equals(req.method) && ("/".equals(req.path) || "/config".equals(req.path)
                || "/config/".equals(req.path))) {
            writeResponse(out, 200, "OK", "text/html; charset=utf-8", buildFormHtml());
            return;
        }

        if ("POST".equals(req.method) && ("/config".equals(req.path)
                || "/config/".equals(req.path))) {
            handleSubmit(req.body, out);
            return;
        }

        writeJson(out, 404, "{\"ok\":false,\"error\":\"not_found\"}");
    }

    private void handleSubmit(byte[] bodyBytes, OutputStream out) throws Exception {
        String rawBody = bodyBytes == null ? "" : new String(bodyBytes, StandardCharsets.UTF_8).trim();
        if (rawBody.isEmpty()) {
            writeJson(out, 400, "{\"ok\":false,\"error\":\"请求体为空\"}");
            return;
        }

        String relayUrl = "";
        String relaySecret = "";
        String rawText = "";
        Map<String, String> fields = RelayConfigParser.extractJsonStringFields(rawBody);
        if (fields != null) {
            relayUrl = trimOrEmpty(fields.get("relayurl"));
            relaySecret = trimOrEmpty(fields.get("relaysecret"));
            rawText = trimOrEmpty(fields.get("rawtext"));
        } else {
            // 允许直接 POST 纯文本
            rawText = rawBody;
        }

        // 若未分别填好，尝试用智能解析器从 rawText 或 relayUrl 中拆分
        if (relayUrl.isEmpty() && !rawText.isEmpty()) {
            RelayConfigParser.ParseResult parsed = RelayConfigParser.parse(rawText);
            if (!parsed.ok) {
                writeJson(out, 400, errorJson(parsed.errorMessage));
                return;
            }
            relayUrl = parsed.relayUrl;
            if (relaySecret.isEmpty()) {
                relaySecret = parsed.relaySecret;
            }
        } else if (!relayUrl.isEmpty() && !RelayConfigParser.isLikelyValidRelayUrl(relayUrl)) {
            RelayConfigParser.ParseResult parsed = RelayConfigParser.parse(relayUrl);
            if (!parsed.ok) {
                writeJson(out, 400, errorJson("转发地址格式无效：" + parsed.errorMessage));
                return;
            }
            relayUrl = parsed.relayUrl;
            if (relaySecret.isEmpty() && parsed.hasSecret) {
                relaySecret = parsed.relaySecret;
            }
        }

        if (!RelayConfigParser.isLikelyValidRelayUrl(relayUrl)) {
            writeJson(out, 400, errorJson("请填写有效的转发地址（如 https://relay.example.com）"));
            return;
        }

        String normalizedUrl = RemoteMcpConfig.normalizeRelayHttpBase(relayUrl);
        String okJson = "{\"ok\":true,\"relayUrl\":" + jsonQuote(normalizedUrl)
                + ",\"hasSecret\":" + (!relaySecret.isEmpty()) + "}";
        writeJson(out, 200, okJson);

        if (listener != null) {
            listener.onConfigSubmitted(normalizedUrl, relaySecret);
        }
    }

    private String buildFormHtml() {
        String jsToken = jsStringLiteral(token);
        String jsInitUrl = jsStringLiteral(initialUrl);
        String jsInitSecret = jsStringLiteral(initialSecret);

        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1\">"
                + "<title>积木下载器 · 转发配置助手</title>"
                + "<style>"
                + "*{box-sizing:border-box}"
                + "body{margin:0;padding:18px 16px 32px;background:#0e1319;color:#f3f6fa;"
                + "font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;line-height:1.5}"
                + ".card{background:#18202b;border:1px solid #2a3748;border-radius:14px;padding:16px;margin-bottom:14px}"
                + "h1{font-size:20px;margin:0 0 4px;color:#f3f6fa}"
                + ".sub{font-size:13px;color:#9ba8b8;margin:0 0 14px}"
                + "label{display:block;font-size:13px;color:#9ba8b8;margin:10px 0 6px}"
                + "textarea,input{width:100%;background:#111821;color:#f3f6fa;border:1px solid #2a3748;"
                + "border-radius:10px;padding:11px 12px;font-size:15px;outline:none}"
                + "textarea:focus,input:focus{border-color:#24c583}"
                + "textarea{min-height:84px;resize:vertical;font-family:monospace;font-size:13px}"
                + ".row{display:flex;gap:8px;margin-top:10px}"
                + "button{border:0;border-radius:10px;padding:12px 14px;font-size:15px;font-weight:600;cursor:pointer}"
                + ".btn-primary{width:100%;background:#24c583;color:#0e1319;margin-top:14px;padding:14px}"
                + ".btn-ghost{background:#212c3b;color:#f3f6fa;flex:1}"
                + ".status{margin-top:12px;padding:11px 12px;border-radius:10px;font-size:14px;display:none}"
                + ".ok{display:block;background:#143328;color:#7bf0be;border:1px solid #24c583}"
                + ".err{display:block;background:#3b1a1e;color:#ff9b96;border:1px solid #ff3b30}"
                + ".hint{font-size:12px;color:#687688;margin-top:6px}"
                + "</style></head><body>"
                + "<h1>积木下载器 · 转发配置助手</h1>"
                + "<p class=\"sub\">免车机触屏输入：在手机粘贴转发配置，一键写入车机</p>"
                + "<div class=\"card\">"
                + "<label for=\"raw\">1. 智能粘贴导入（推荐）</label>"
                + "<textarea id=\"raw\" placeholder=\"可直接粘贴 jimu-relay://、mcp_config.json、.env、教程表格或两行「地址 + 密钥」\"></textarea>"
                + "<div class=\"row\">"
                + "<button type=\"button\" class=\"btn-ghost\" id=\"btnParse\">解析并填充下方</button>"
                + "<button type=\"button\" class=\"btn-ghost\" id=\"btnClear\">清空</button>"
                + "</div>"
                + "<div class=\"hint\">粘贴后会自动识别地址与接入密钥，无需手动拆分。</div>"
                + "</div>"
                + "<div class=\"card\">"
                + "<label for=\"url\">2. 自定义转发服务器地址</label>"
                + "<input id=\"url\" type=\"url\" autocomplete=\"off\" placeholder=\"https://relay.example.com\">"
                + "<label for=\"secret\">接入密钥（X-Relay-Secret，服务端未设可留空）</label>"
                + "<input id=\"secret\" type=\"text\" autocomplete=\"off\" placeholder=\"可选，留空则不带密钥\">"
                + "<button type=\"button\" class=\"btn-primary\" id=\"btnSubmit\">写入车机配置</button>"
                + "<div id=\"msg\" class=\"status\"></div>"
                + "</div>"
                + "<script>(function(){"
                + "var TOKEN=" + jsToken + ";"
                + "var rawEl=document.getElementById('raw');"
                + "var urlEl=document.getElementById('url');"
                + "var secEl=document.getElementById('secret');"
                + "var msgEl=document.getElementById('msg');"
                + "urlEl.value=" + jsInitUrl + ";"
                + "secEl.value=" + jsInitSecret + ";"
                + "function show(ok,t){msgEl.className='status '+(ok?'ok':'err');msgEl.textContent=t;}"
                + "function strip(s){return (s||'').trim().replace(/,$/,'').replace(/^[\"'`]+|[\"'`]+$/g,'').trim();}"
                + "function parseText(txt){"
                + "  txt=(txt||'').trim();if(!txt)return null;"
                + "  var u='',s='';"
                + "  var mUri=txt.match(/jimu-relay:\\/\\/[^\\s\"'`]+/i);"
                + "  if(mUri){try{var q=mUri[0].split('?')[1]||'';if(q){var p=new URLSearchParams(q);u=p.get('url')||p.get('relayUrl')||'';s=p.get('secret')||p.get('relaySecret')||'';}else{var b=mUri[0].slice(13).replace(/-/g,'+').replace(/_/g,'/');var j=JSON.parse(atob(b));u=j.url||j.relayUrl||j.CAR_RELAY_URL||'';s=j.secret||j.relaySecret||j.CAR_RELAY_SECRET||'';}}catch(e){}}"
                + "  if(!u){var fb=txt.indexOf('{'),lb=txt.lastIndexOf('}');if(fb>=0&&lb>fb){try{var obj=JSON.parse(txt.slice(fb,lb+1));(function walk(o){if(!o||typeof o!=='object')return;Object.keys(o).forEach(function(k){var v=o[k];if(typeof v==='string'){var kl=k.toLowerCase();if(!u&&/^(relay_?url|car_relay_url|server_?url|url)$/.test(kl))u=v.trim();if(!s&&/^(relay_?secret|car_relay_secret|relay_access_secret|secret)$/.test(kl))s=v.trim();}else if(v&&typeof v==='object')walk(v);});})(obj);}catch(e){}}}"
                + "  if(!u){txt.split(/\\r?\\n/).forEach(function(line){var l=line.trim();if(!l||l[0]==='#')return;if(l[0]==='|'){var cs=l.split('|').map(strip);if(cs.length>=3){var kl=cs[1].toLowerCase();if(!u&&/(relay_?url|转发地址|url)/.test(kl)&&/^((https?|wss?):\\/\\/)/i.test(cs[2]))u=cs[2];if(!s&&/(secret|密钥)/.test(kl)&&cs[2]&&cs[2].indexOf('---')<0)s=cs[2];}return;}var m=l.match(/^(?:export\\s+)?[\"'`]?([A-Za-z0-9_\\-\\u4e00-\\u9fa5]+)[\"'`]?\\s*[:=：]\\s*(.+)$/);if(m){var kl=m[1].toLowerCase(),val=strip(m[2]);if(!u&&/(relay_?url|car_relay_url|转发地址|url)/.test(kl)&&/^((https?|wss?):\\/\\/)/i.test(val))u=val;if(!s&&/(secret|密钥)/.test(kl)&&val)s=val;}});}"
                + "  if(!u){var lines=txt.split(/\\r?\\n/).map(strip).filter(Boolean);if(lines.length>=2&&/^((https?|wss?):\\/\\/)/i.test(lines[0])){u=lines[0];s=lines[1];}else if(lines.length===1){var ps=lines[0].split(/\\s*[|,;\\t]\\s*/);if(ps.length<2)ps=lines[0].split(/\\s+/);if(ps.length>=2&&/^((https?|wss?):\\/\\/)/i.test(strip(ps[0]))){u=strip(ps[0]);s=strip(ps[1]);}else if(/^((https?|wss?):\\/\\/)/i.test(lines[0])){u=lines[0];}}}"
                + "  if(u){var hi=u.indexOf('#');if(hi>=0){var frag=u.slice(hi+1);u=u.slice(0,hi);if(!s){var fp=new URLSearchParams(frag);s=fp.get('secret')||fp.get('relaySecret')||(frag.indexOf('=')<0?frag:'');}}}"
                + "  return u?{url:u,secret:s}:null;"
                + "}"
                + "function applyParse(silent){var r=parseText(rawEl.value);if(r){urlEl.value=r.url;secEl.value=r.secret||'';show(true,'已识别转发地址'+(r.secret?'与接入密钥':'（密钥为空）')+'，点击下方按钮写入车机');}else if(!silent){show(false,'暂未自动识别，可直接填下方表单或直接点写入由车机解析');}}"
                + "document.getElementById('btnParse').onclick=function(){applyParse(false);};"
                + "rawEl.addEventListener('paste',function(){setTimeout(function(){applyParse(true);},40);});"
                + "document.getElementById('btnClear').onclick=function(){rawEl.value='';urlEl.value='';secEl.value='';msgEl.className='status';};"
                + "document.getElementById('btnSubmit').onclick=async function(){"
                + "  var u=urlEl.value.trim(),s=secEl.value.trim(),raw=rawEl.value.trim();"
                + "  if(!u&&!raw){show(false,'请先输入或粘贴转发配置');return;}"
                + "  show(true,'正在写入车机…');"
                + "  try{"
                + "    var r=await fetch('/config?t='+encodeURIComponent(TOKEN),{"
                + "      method:'POST',headers:{'Content-Type':'application/json'},"
                + "      body:JSON.stringify({relayUrl:u,relaySecret:s,rawText:raw})"
                + "    });"
                + "    var d=await r.json();"
                + "    if(r.ok&&d.ok){show(true,'写入成功！车机已保存并自动应用，可关闭此页面。');}"
                + "    else{show(false,'写入失败：'+(d.error||('HTTP '+r.status)));}"
                + "  }catch(e){show(false,'网络错误：请确认手机仍连着车机同一 Wi-Fi / 热点');}"
                + "};"
                + "})();</script></body></html>";
    }

    private static HttpRequest parseRequest(InputStream in, OutputStream out) throws IOException {
        String requestLine = readLine(in, MAX_HEADER_BYTES);
        if (requestLine == null || requestLine.isEmpty()) {
            return null;
        }
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            writeJson(out, 400, "{\"ok\":false,\"error\":\"bad_request\"}");
            return null;
        }
        String method = parts[0].trim().toUpperCase(Locale.US);
        String target = parts[1].trim();
        String path = target;
        String query = "";
        int qIdx = target.indexOf('?');
        if (qIdx >= 0) {
            path = target.substring(0, qIdx);
            query = target.substring(qIdx + 1);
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
                writeJson(out, 431, "{\"ok\":false,\"error\":\"headers_too_large\"}");
                return null;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(
                        line.substring(0, colon).trim().toLowerCase(Locale.US),
                        line.substring(colon + 1).trim());
            }
        }

        byte[] body = new byte[0];
        String clStr = headers.get("content-length");
        if (clStr != null) {
            int len;
            try {
                len = Integer.parseInt(clStr.trim());
            } catch (NumberFormatException e) {
                writeJson(out, 400, "{\"ok\":false,\"error\":\"invalid_content_length\"}");
                return null;
            }
            if (len < 0 || len > MAX_BODY_BYTES) {
                writeJson(out, 413, "{\"ok\":false,\"error\":\"payload_too_large\"}");
                return null;
            }
            if (len > 0) {
                body = new byte[len];
                int read = 0;
                while (read < len) {
                    int n = in.read(body, read, len - read);
                    if (n < 0) {
                        return null;
                    }
                    read += n;
                }
            }
        }
        return new HttpRequest(method, path, query, headers, body);
    }

    private static String readLine(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                bos.write(b);
                if (bos.size() > maxLen) {
                    throw new IOException("Header line too long");
                }
            }
        }
        if (b == -1 && bos.size() == 0) {
            return null;
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeJson(OutputStream out, int code, String json) throws IOException {
        writeResponse(out, code, reasonPhrase(code), "application/json; charset=utf-8", json);
    }

    private static void writeResponse(OutputStream out, int code, String reason,
                                      String contentType, String body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        if (bytes.length > 0) {
            out.write(bytes);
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
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 413:
                return "Payload Too Large";
            case 431:
                return "Request Header Fields Too Large";
            default:
                return "Error";
        }
    }

    private static String errorJson(String message) {
        return "{\"ok\":false,\"error\":" + jsonQuote(message == null ? "invalid_config" : message) + "}";
    }

    private static String jsStringLiteral(String s) {
        // 防止 </script> 提前闭合脚本标签
        return jsonQuote(s == null ? "" : s).replace("</", "<\\/");
    }

    private static String jsonQuote(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static String queryParam(String query, String key) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            if (key.equals(pair.substring(0, eq))) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return null;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= (a.charAt(i) ^ b.charAt(i));
        }
        return diff == 0;
    }

    private static String randomToken(int len) {
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(TOKEN_ALPHABET[r.nextInt(TOKEN_ALPHABET.length)]);
        }
        return sb.toString();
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
