package com.uestcit.download.remote;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 转发配置多格式智能解析器（纯 Java，零 Android 依赖，便于 JVM 单测与扫码网页后端共用）。
 * <p>
 * 支持直接粘贴：
 * 1. {@code jimu-relay://config?url=...&secret=...} 或 {@code jimu-relay://<base64url-json>}
 * 2. 带密钥参数的链接：{@code https://host#secret=...} / {@code https://host?secret=...}
 * 3. JSON / 整段 {@code mcp_config.json}（自动递归查找 {@code CAR_RELAY_URL}/{@code relayUrl} 等字段）
 * 4. {@code .env} / 键值对 / Markdown 表格 / 中文文案（如「转发地址：...」「接入密钥：...」）
 * 5. 分隔符或两行纯文本（{@code url | secret}、{@code url secret}、第一行 URL + 第二行密钥）
 * 6. 单个合法转发地址（无密钥自建节点）
 */
public final class RelayConfigParser {

    private static final String SCHEME_JIMU_RELAY = "jimu-relay://";

    private static final String[] URL_KEYS = {
            "relayurl", "relay_url", "car_relay_url", "server_url", "serverurl",
            "url", "endpoint", "转发地址", "服务器地址", "中继地址"
    };
    private static final String[] SECRET_KEYS = {
            "relaysecret", "relay_secret", "car_relay_secret", "relay_access_secret",
            "x-relay-secret", "x_relay_secret", "access_secret", "secret",
            "接入密钥", "转发密钥", "密钥"
    };

    private static final Pattern KV_LINE_PATTERN = Pattern.compile(
            "^\\s*(?:export\\s+)?[\"'`]?([A-Za-z0-9_\\-\\u4e00-\\u9fa5]+)[\"'`]?\\s*[:=：]\\s*(.+?)\\s*,?\\s*$");
    private static final Pattern JSON_STRING_PAIR_PATTERN = Pattern.compile(
            "\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern URL_TOKEN_PATTERN = Pattern.compile(
            "((?:https?|wss?)://[^\\s\"'`<>|;,]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HOST_PORT_PATTERN = Pattern.compile(
            "^(?:[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+|localhost)(?::\\d{1,5})(?:/[^\\s]*)?$");

    public static final class ParseResult {
        public final boolean ok;
        public final String relayUrl;
        public final String relaySecret;
        public final boolean hasSecret;
        public final String sourceFormat;
        public final String errorMessage;

        private ParseResult(boolean ok, String relayUrl, String relaySecret,
                            boolean hasSecret, String sourceFormat, String errorMessage) {
            this.ok = ok;
            this.relayUrl = relayUrl == null ? "" : relayUrl;
            this.relaySecret = relaySecret == null ? "" : relaySecret;
            this.hasSecret = hasSecret;
            this.sourceFormat = sourceFormat == null ? "" : sourceFormat;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
        }

        public static ParseResult success(String url, String secret, String format) {
            String cleanSecret = secret == null ? "" : secret.trim();
            return new ParseResult(true, url, cleanSecret, !cleanSecret.isEmpty(), format, "");
        }

        public static ParseResult fail(String message) {
            return new ParseResult(false, "", "", false, "", message);
        }
    }

    private RelayConfigParser() {
    }

    public static ParseResult parse(String rawInput) {
        if (rawInput == null || rawInput.trim().isEmpty()) {
            return ParseResult.fail("内容为空，未找到转发地址");
        }
        String text = rawInput.trim();

        // 1. jimu-relay:// 自定义 URI（支持一整段文本里包含该 URI）
        int schemeIdx = text.toLowerCase(Locale.US).indexOf(SCHEME_JIMU_RELAY);
        if (schemeIdx >= 0) {
            String uriToken = extractFirstToken(text.substring(schemeIdx));
            ParseResult uriRes = parseJimuRelayUri(uriToken);
            if (uriRes != null) {
                return uriRes;
            }
        }

        // 2. JSON 对象（含整段 mcp_config.json 或带注释/外层文本里的 JSON）
        ParseResult jsonRes = tryParseJson(text);
        if (jsonRes != null) {
            return jsonRes;
        }

        // 3. 键值对 / .env / Markdown 表格 / 中文教程文案
        ParseResult kvRes = tryParseKeyValueLines(text);
        if (kvRes != null) {
            return kvRes;
        }

        // 4. 带 #secret= / ?secret= 的单条 URL
        ParseResult urlParamRes = tryParseSingleUrlWithEmbeddedSecret(text);
        if (urlParamRes != null) {
            return urlParamRes;
        }

        // 5. 分隔符（| / 空格 / Tab）或两行纯文本（第一行 URL，第二行密钥）
        ParseResult splitRes = tryParseDelimitedOrMultiline(text);
        if (splitRes != null) {
            return splitRes;
        }

        // 6. 兜底：单条干净 URL 或 host:port
        String cleanSingle = stripWrappingNoise(text);
        if (isLikelyValidRelayUrl(cleanSingle)) {
            return ParseResult.success(RemoteMcpConfig.normalizeRelayHttpBase(cleanSingle), "", "url");
        }

        return ParseResult.fail("未识别到有效的转发地址（支持 URL、jimu-relay://、JSON、.env 或「地址|密钥」）");
    }

    /**
     * 校验用户手动输入或导入的单个转发地址是否具备有效协议与主机名。
     */
    public static boolean isLikelyValidRelayUrl(String raw) {
        if (raw == null) {
            return false;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.contains("\n") || s.contains("\r") || s.contains(" ")) {
            return false;
        }
        String lower = s.toLowerCase(Locale.US);
        boolean hasScheme = lower.startsWith("https://")
                || lower.startsWith("http://")
                || lower.startsWith("wss://")
                || lower.startsWith("ws://");
        if (!hasScheme && !HOST_PORT_PATTERN.matcher(s).matches()) {
            return false;
        }
        String normalized = RemoteMcpConfig.normalizeRelayHttpBase(s);
        try {
            URI uri = URI.create(normalized);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) {
                return false;
            }
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            return host.contains(".") || "localhost".equalsIgnoreCase(host);
        } catch (Exception e) {
            return false;
        }
    }

    private static ParseResult parseJimuRelayUri(String uriStr) {
        if (uriStr == null) {
            return null;
        }
        String body = uriStr.substring(SCHEME_JIMU_RELAY.length()).trim();
        if (body.isEmpty()) {
            return ParseResult.fail("jimu-relay:// 链接内容为空");
        }

        // 形式 A：jimu-relay://config?url=...&secret=...
        int qIdx = body.indexOf('?');
        if (qIdx >= 0) {
            String query = body.substring(qIdx + 1);
            String url = "";
            String secret = "";
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = urlDecode(pair.substring(0, eq)).trim().toLowerCase(Locale.US);
                String v = urlDecode(pair.substring(eq + 1)).trim();
                if (matchesAny(k, URL_KEYS)) {
                    url = v;
                } else if (matchesAny(k, SECRET_KEYS)) {
                    secret = v;
                }
            }
            if (isLikelyValidRelayUrl(url)) {
                return ParseResult.success(
                        RemoteMcpConfig.normalizeRelayHttpBase(url), secret, "jimu-relay-uri");
            }
            return ParseResult.fail("jimu-relay:// 链接缺少有效 url 参数");
        }

        // 形式 B：jimu-relay://<base64url(json)>
        String b64 = body.replaceAll("/+$", "");
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(b64);
            String jsonText = new String(decoded, StandardCharsets.UTF_8);
            ParseResult res = tryParseJson(jsonText);
            if (res != null && res.ok) {
                return ParseResult.success(res.relayUrl, res.relaySecret, "jimu-relay-b64");
            }
        } catch (IllegalArgumentException ignored) {
            // 非 Base64URL 载荷，交由后续格式处理
        }
        return ParseResult.fail("无法解析 jimu-relay:// 链接");
    }

    private static ParseResult tryParseJson(String text) {
        String candidate = text;
        if (!candidate.startsWith("{")) {
            int firstBrace = candidate.indexOf('{');
            int lastBrace = candidate.lastIndexOf('}');
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                candidate = candidate.substring(firstBrace, lastBrace + 1);
            } else {
                return null;
            }
        }
        Map<String, String> fields = extractJsonStringFields(candidate);
        if (fields == null || fields.isEmpty()) {
            return null;
        }
        String foundUrl = "";
        String foundSecret = "";
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            String kNorm = entry.getKey();
            String sVal = entry.getValue().trim();
            if (foundUrl.isEmpty() && matchesAny(kNorm, URL_KEYS) && isLikelyValidRelayUrl(sVal)) {
                foundUrl = sVal;
            } else if (foundSecret.isEmpty() && matchesAny(kNorm, SECRET_KEYS) && !sVal.isEmpty()) {
                foundSecret = sVal;
            }
        }
        if (isLikelyValidRelayUrl(foundUrl)) {
            return ParseResult.success(
                    RemoteMcpConfig.normalizeRelayHttpBase(foundUrl), foundSecret, "json");
        }
        return null;
    }

    /**
     * 轻量纯 Java JSON 字符串字段提取器（同时兼容顶层与嵌套对象，零 Android 依赖）。
     * 若输入大括号不配对或包含明显非法结构则返回 {@code null}。
     */
    static Map<String, String> extractJsonStringFields(String jsonText) {
        if (jsonText == null) {
            return null;
        }
        String t = jsonText.trim();
        if (!t.startsWith("{") || !t.endsWith("}")) {
            return null;
        }
        // 基本结构配对校验（忽略字符串字面量内的括号）
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth < 0) {
                        return null;
                    }
                }
            }
        }
        if (depth != 0 || inString) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = JSON_STRING_PAIR_PATTERN.matcher(t);
        while (m.find()) {
            String k = unescapeJsonString(m.group(1)).trim().toLowerCase(Locale.US);
            String v = unescapeJsonString(m.group(2));
            if (!out.containsKey(k)) {
                out.put(k, v);
            }
        }
        return out;
    }

    private static String unescapeJsonString(String raw) {
        if (raw == null || raw.indexOf('\\') < 0) {
            return raw == null ? "" : raw;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                switch (next) {
                    case '"':
                        sb.append('"');
                        break;
                    case '\\':
                        sb.append('\\');
                        break;
                    case '/':
                        sb.append('/');
                        break;
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'u':
                        if (i + 4 < raw.length()) {
                            String hex = raw.substring(i + 1, i + 5);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                                break;
                            } catch (NumberFormatException ignored) {
                                // fall through
                            }
                        }
                        sb.append('\\').append(next);
                        break;
                    default:
                        sb.append(next);
                        break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static ParseResult tryParseKeyValueLines(String text) {
        String url = "";
        String secret = "";
        String[] lines = text.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            // Markdown 表格行：| 转发地址 | `https://...` |
            if (line.startsWith("|") && line.contains("|")) {
                String[] cells = line.split("\\|");
                if (cells.length >= 3) {
                    String k = stripWrappingNoise(cells[1]).toLowerCase(Locale.US);
                    String v = stripWrappingNoise(cells[2]);
                    if (url.isEmpty() && matchesAny(k, URL_KEYS) && isLikelyValidRelayUrl(v)) {
                        url = v;
                        continue;
                    }
                    if (secret.isEmpty() && matchesAny(k, SECRET_KEYS) && !v.isEmpty()
                            && !v.startsWith("---")) {
                        secret = v;
                        continue;
                    }
                }
            }

            Matcher m = KV_LINE_PATTERN.matcher(line);
            if (m.matches()) {
                String k = m.group(1).trim().toLowerCase(Locale.US);
                String v = stripWrappingNoise(m.group(2));
                if (url.isEmpty() && matchesAny(k, URL_KEYS) && isLikelyValidRelayUrl(v)) {
                    url = v;
                } else if (secret.isEmpty() && matchesAny(k, SECRET_KEYS) && !v.isEmpty()) {
                    secret = v;
                }
            }
        }
        if (isLikelyValidRelayUrl(url)) {
            return ParseResult.success(RemoteMcpConfig.normalizeRelayHttpBase(url), secret, "kv");
        }
        return null;
    }

    private static ParseResult tryParseSingleUrlWithEmbeddedSecret(String text) {
        if (text.contains("\n") || text.contains("\r")) {
            return null;
        }
        String candidate = stripWrappingNoise(text);
        int hashIdx = candidate.indexOf('#');
        int queryIdx = candidate.indexOf('?');
        if (hashIdx < 0 && queryIdx < 0) {
            return null;
        }
        String basePart = candidate;
        String extraPart = "";
        if (hashIdx >= 0) {
            basePart = candidate.substring(0, hashIdx);
            extraPart = candidate.substring(hashIdx + 1);
        } else {
            basePart = candidate.substring(0, queryIdx);
            extraPart = candidate.substring(queryIdx + 1);
        }
        if (!isLikelyValidRelayUrl(basePart)) {
            return null;
        }
        String secret = extractSecretFromParams(extraPart);
        if (!secret.isEmpty()) {
            return ParseResult.success(
                    RemoteMcpConfig.normalizeRelayHttpBase(basePart), secret, "url-param");
        }
        return null;
    }

    private static String extractSecretFromParams(String params) {
        if (params == null || params.trim().isEmpty()) {
            return "";
        }
        String trimmed = params.trim();
        if (!trimmed.contains("=")) {
            // 允许简写 https://relay.example.com#<secret>
            return trimmed.contains(" ") ? "" : urlDecode(trimmed);
        }
        for (String pair : trimmed.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = urlDecode(pair.substring(0, eq)).trim().toLowerCase(Locale.US);
            String v = urlDecode(pair.substring(eq + 1)).trim();
            if (matchesAny(k, SECRET_KEYS) && !v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private static ParseResult tryParseDelimitedOrMultiline(String text) {
        // 情况 A：多行（提取首个合法 URL 行 + 其余非空 token 作为密钥）
        String[] rawLines = text.split("\\r?\\n");
        List<String> nonEmptyLines = new ArrayList<>();
        for (String l : rawLines) {
            String clean = stripWrappingNoise(l);
            if (!clean.isEmpty()) {
                nonEmptyLines.add(clean);
            }
        }
        if (nonEmptyLines.size() >= 2) {
            String first = nonEmptyLines.get(0);
            String second = nonEmptyLines.get(1);
            if (isLikelyValidRelayUrl(first) && isLikelySecretToken(second)) {
                return ParseResult.success(
                        RemoteMcpConfig.normalizeRelayHttpBase(first), second, "multiline");
            }
        }

        // 情况 B：单行分隔符（| , ; \t 或空白）
        if (nonEmptyLines.size() == 1) {
            String line = nonEmptyLines.get(0);
            String[] parts = line.split("\\s*[|,;\\t]\\s*");
            if (parts.length < 2) {
                parts = line.split("\\s+");
            }
            if (parts.length >= 2) {
                String p0 = stripWrappingNoise(parts[0]);
                String p1 = stripWrappingNoise(parts[1]);
                if (isLikelyValidRelayUrl(p0) && isLikelySecretToken(p1)) {
                    return ParseResult.success(
                            RemoteMcpConfig.normalizeRelayHttpBase(p0), p1, "delimited");
                }
            }
        }

        // 情况 C：自由文本中仅包含一个明确协议头的 URL
        Matcher urlMatcher = URL_TOKEN_PATTERN.matcher(text);
        if (urlMatcher.find()) {
            String foundUrl = stripWrappingNoise(urlMatcher.group(1));
            if (isLikelyValidRelayUrl(foundUrl)) {
                return ParseResult.success(
                        RemoteMcpConfig.normalizeRelayHttpBase(foundUrl), "", "embedded-url");
            }
        }
        return null;
    }

    private static boolean isLikelySecretToken(String s) {
        if (s == null) {
            return false;
        }
        String t = s.trim();
        if (t.isEmpty() || t.length() > 256) {
            return false;
        }
        return !t.contains(" ") && !t.contains("\t") && !t.contains("\n");
    }

    private static String extractFirstToken(String s) {
        int i = 0;
        while (i < s.length() && !Character.isWhitespace(s.charAt(i))) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'' || c == '`' || c == ')' || c == ']') {
                break;
            }
            i++;
        }
        return s.substring(0, i);
    }

    private static String stripWrappingNoise(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.endsWith(",")) {
            t = t.substring(0, t.length() - 1).trim();
        }
        while (t.length() >= 2) {
            char first = t.charAt(0);
            char last = t.charAt(t.length() - 1);
            if ((first == '"' && last == '"')
                    || (first == '\'' && last == '\'')
                    || (first == '`' && last == '`')) {
                t = t.substring(1, t.length() - 1).trim();
            } else {
                break;
            }
        }
        return t;
    }

    private static boolean matchesAny(String keyLower, String[] candidates) {
        for (String c : candidates) {
            if (c.equals(keyLower)) {
                return true;
            }
        }
        return false;
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
