package io.github.mcank845.writer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 开发者版专属：本地回环 HTTP 调试服务（127.0.0.1:17890）。
 *
 * 安全设计：
 * 1) 仅绑定 127.0.0.1，严禁 0.0.0.0；
 * 2) 默认关闭，每次开启时用 SecureRandom(16B) 生成 32 位 hex Token（不落盘、不进日志）；
 * 3) 校验 Host == 127.0.0.1:17890（否则 403）与 X-Debug-Token（否则 401）；
 * 4) 仅白名单命令映射到 window.__dev.*，不提供任何 shell/系统命令或绕过 App 的文件直写；
 * 5) 关闭或进程退出后 Token 立即失效；所有异常吞掉记日志，绝不崩溃宿主 App。
 */
public final class DevDebugServer {

    public static final String BIND_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 17890;
    public static final int DEFAULT_TIMEOUT_MS = 3000;
    public static final int MAX_TIMEOUT_MS = 5000;
    public static final int MAX_RESPONSE_BYTES = 64 * 1024;
    public static final int MAX_REQUEST_BODY_BYTES = 64 * 1024;

    private static final Set<String> ALLOWED_CMDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "state", "version", "click", "type", "append", "text", "query",
            "goto", "openBook", "openChapter", "waitFor", "log", "eval",
            "help", "active", "canClick", "lastToast", "scrollTo",
            "listBooks", "listChapters", "runRegression"
    )));

    public interface JsDispatcher {
        void dispatch(String execId, String cmd, String argsJson);
    }

    private final File dataRoot;
    private final String appId;
    private final String versionName;
    private final int versionCode;
    private final long appStartMs;
    private final int port;
    private final JsDispatcher jsDispatcher;
    private final SecureRandom rng = new SecureRandom();
    private final AtomicLong reqCount = new AtomicLong(0);
    private final AtomicLong execSeq = new AtomicLong(0);
    private final ConcurrentHashMap<String, CompletableFuture<String>> pendingExecs = new ConcurrentHashMap<>();

    private volatile boolean running = false;
    private volatile String activeToken = null;
    private volatile String lastStartError = "";
    private volatile ServerSocket serverSocket = null;
    private volatile Thread acceptThread = null;
    private volatile ExecutorService workerPool = null;

    public DevDebugServer(File dataRoot, String appId, String versionName, int versionCode,
                          long appStartMs, JsDispatcher jsDispatcher) {
        this(dataRoot, appId, versionName, versionCode, appStartMs, DEFAULT_PORT, jsDispatcher);
    }

    public DevDebugServer(File dataRoot, String appId, String versionName, int versionCode,
                          long appStartMs, int port, JsDispatcher jsDispatcher) {
        this.dataRoot = dataRoot;
        this.appId = appId == null ? "io.github.mcank845.writer.dev" : appId;
        this.versionName = versionName == null ? "2.0.7" : versionName;
        this.versionCode = versionCode;
        this.appStartMs = appStartMs;
        this.port = port;
        this.jsDispatcher = jsDispatcher;
    }

    private String generateHexToken() {
        byte[] buf = new byte[16];
        rng.nextBytes(buf);
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[32];
        for (int i = 0; i < 16; i++) {
            int v = buf[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    public synchronized JSONObject start() {
        if (running && serverSocket != null && !serverSocket.isClosed()) {
            return getStatus();
        }
        lastStartError = "";
        ServerSocket ss = null;
        try {
            InetAddress loopback = InetAddress.getByName(BIND_HOST);
            ss = new ServerSocket(port, 8, loopback);
            ss.setReuseAddress(true);
            String tok = generateHexToken();
            ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "writer-dev-http-worker");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
            serverSocket = ss;
            activeToken = tok;
            workerPool = pool;
            reqCount.set(0);
            running = true;

            final ServerSocket boundSocket = ss;
            Thread acceptor = new Thread(() -> acceptLoop(boundSocket), "writer-dev-http-accept");
            acceptor.setDaemon(true);
            acceptor.setPriority(Thread.MIN_PRIORITY);
            acceptThread = acceptor;
            acceptor.start();

            AtomicFileOps.writeWarnLog(dataRoot, "I", "DBG", "started " + BIND_HOST + ":" + port);
        } catch (Throwable t) {
            if (ss != null) {
                try { ss.close(); } catch (Throwable ignored) {}
            }
            running = false;
            activeToken = null;
            serverSocket = null;
            lastStartError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            AtomicFileOps.writeWarnLog(dataRoot, "E", "DBG", "start-failed " + lastStartError);
        }
        return getStatus();
    }

    public synchronized JSONObject stop() {
        boolean wasRunning = running;
        running = false;
        activeToken = null;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
        ExecutorService pool = workerPool;
        workerPool = null;
        if (pool != null) {
            pool.shutdownNow();
        }
        for (Map.Entry<String, CompletableFuture<String>> e : pendingExecs.entrySet()) {
            e.getValue().complete("{\"ok\":false,\"err\":\"service stopped\"}");
        }
        pendingExecs.clear();
        if (wasRunning) {
            AtomicFileOps.writeWarnLog(dataRoot, "I", "DBG", "stopped");
        }
        return getStatus();
    }

    public boolean isRunning() {
        return running && activeToken != null;
    }

    /** 仅在服务运行中且用户主动点击「复制 Token」时由原生侧读取写入剪贴板，严禁落盘或进日志。 */
    public String getActiveTokenForClipboard() {
        if (!running) return null;
        return activeToken;
    }

    public JSONObject getStatus() {
        JSONObject o = new JSONObject();
        try {
            boolean up = running && activeToken != null;
            String tok = activeToken;
            o.put("ok", lastStartError == null || lastStartError.isEmpty() || up);
            o.put("running", up);
            o.put("host", BIND_HOST);
            o.put("port", port);
            o.put("tokenPreview", (up && tok != null && tok.length() >= 8) ? (tok.substring(0, 8) + "…") : "");
            o.put("reqCount", reqCount.get());
            o.put("error", up ? "" : (lastStartError == null ? "" : lastStartError));
        } catch (Throwable ignored) {
        }
        return o;
    }

    public void completeExec(String execId, String resultJson) {
        if (execId == null) return;
        CompletableFuture<String> fut = pendingExecs.remove(execId);
        if (fut != null) {
            fut.complete(resultJson == null ? "{\"ok\":false,\"err\":\"null result\"}" : resultJson);
        }
    }

    private void acceptLoop(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            try {
                final Socket sock = ss.accept();
                ExecutorService pool = workerPool;
                if (!running || pool == null || pool.isShutdown()) {
                    try { sock.close(); } catch (Throwable ignored) {}
                    break;
                }
                pool.execute(() -> handleClient(sock));
            } catch (SocketException se) {
                if (running) {
                    AtomicFileOps.writeWarnLog(dataRoot, "W", "DBG", "accept-err " + se.getMessage());
                }
                break;
            } catch (Throwable t) {
                if (running) {
                    AtomicFileOps.writeWarnLog(dataRoot, "E", "DBG", "accept-ex " + t.getMessage());
                }
            }
        }
    }

    private boolean tokenMatches(String provided) {
        String expected = activeToken;
        if (!running || expected == null || provided == null) return false;
        byte[] a = expected.getBytes(StandardCharsets.US_ASCII);
        byte[] b = provided.trim().getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(a, b);
    }

    private void handleClient(Socket sock) {
        long t0 = System.currentTimeMillis();
        String method = "?";
        String path = "?";
        int status = 500;
        try {
            sock.setSoTimeout(5000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();

            String reqLine = readAsciiLine(in, 4096);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                status = 400;
                writeJson(out, 400, "{\"ok\":false,\"err\":\"bad request\"}");
                return;
            }
            method = parts[0].trim().toUpperCase(Locale.US);
            String rawTarget = parts[1].trim();
            int qIdx = rawTarget.indexOf('?');
            path = qIdx >= 0 ? rawTarget.substring(0, qIdx) : rawTarget;
            String queryStr = qIdx >= 0 ? rawTarget.substring(qIdx + 1) : "";

            Map<String, String> headers = new HashMap<>();
            int headerCount = 0;
            String line;
            while ((line = readAsciiLine(in, 4096)) != null && !line.isEmpty()) {
                if (++headerCount > 64) {
                    status = 400;
                    writeJson(out, 400, "{\"ok\":false,\"err\":\"too many headers\"}");
                    return;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                }
            }

            // 1) Host 严格校验（必须为 127.0.0.1:<port>，否则 403）
            String expectedHost = BIND_HOST + ":" + port;
            String host = headers.get("host");
            if (host == null || !expectedHost.equalsIgnoreCase(host.trim())) {
                status = 403;
                writeJson(out, 403, "{\"ok\":false,\"err\":\"forbidden host\"}");
                return;
            }

            // 2) Token 严格校验（不落盘、不进日志；关服务或未带均 401）
            String providedTok = headers.get("x-debug-token");
            if (!tokenMatches(providedTok)) {
                status = 401;
                writeJson(out, 401, "{\"ok\":false,\"err\":\"unauthorized\"}");
                return;
            }

            reqCount.incrementAndGet();

            // 3) 读请求体（POST /exec，限制 64KB）
            byte[] bodyBytes = new byte[0];
            String clStr = headers.get("content-length");
            if (clStr != null && !clStr.isEmpty()) {
                int cl;
                try {
                    cl = Integer.parseInt(clStr.trim());
                } catch (NumberFormatException nfe) {
                    status = 400;
                    writeJson(out, 400, "{\"ok\":false,\"err\":\"bad content-length\"}");
                    return;
                }
                if (cl < 0 || cl > MAX_REQUEST_BODY_BYTES) {
                    status = 413;
                    writeJson(out, 413, "{\"ok\":false,\"err\":\"body too large\"}");
                    return;
                }
                bodyBytes = readExact(in, cl);
            }

            String resp;
            if ("GET".equals(method) && "/ping".equals(path)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("app", appId);
                o.put("versionName", versionName);
                o.put("versionCode", versionCode);
                long now = System.currentTimeMillis();
                o.put("ts", now);
                o.put("uptimeMs", Math.max(0L, now - appStartMs));
                o.put("logBytes", AtomicFileOps.getTotalLogBytes(dataRoot));
                o.put("logSeq", AtomicFileOps.getCurrentLogSeq());
                o.put("lastError", AtomicFileOps.getLastError());
                status = 200;
                resp = o.toString();
            } else if ("GET".equals(method) && "/state".equals(path)) {
                JSONObject res = runExecInternal("state", new JSONObject(), DEFAULT_TIMEOUT_MS);
                JSONObject flat = res.optJSONObject("result");
                if (flat != null && res.optBoolean("ok", false)) {
                    flat.put("ok", true);
                    flat.put("logSeq", AtomicFileOps.getCurrentLogSeq());
                    resp = flat.toString();
                } else {
                    res.put("logSeq", AtomicFileOps.getCurrentLogSeq());
                    resp = res.toString();
                }
                status = 200;
            } else if ("GET".equals(method) && "/logs".equals(path)) {
                Map<String, String> qs = parseQuery(queryStr);
                long since = parseLongSafe(qs.get("since"), 0L);
                int limit = (int) parseLongSafe(qs.get("limit"), 100L);
                String lv = qs.get("level");
                String tg = qs.get("tag");
                status = 200;
                resp = AtomicFileOps.queryDevLogsJson(since, limit, lv, tg);
            } else if ("POST".equals(method) && "/exec".equals(path)) {
                String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8).trim();
                JSONObject reqObj;
                try {
                    reqObj = bodyStr.isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                } catch (Throwable je) {
                    status = 400;
                    writeJson(out, 400, "{\"ok\":false,\"err\":\"invalid json\"}");
                    return;
                }
                String cmd = reqObj.optString("cmd", "").trim();
                if (!ALLOWED_CMDS.contains(cmd)) {
                    status = 200;
                    JSONObject bad = new JSONObject();
                    bad.put("ok", false);
                    bad.put("err", "unknown cmd");
                    bad.put("ms", 0);
                    resp = bad.toString();
                } else {
                    Object argsObj = reqObj.opt("args");
                    String argsJson = argsObj == null ? "{}" : String.valueOf(argsObj);
                    int timeout = reqObj.optInt("timeoutMs", DEFAULT_TIMEOUT_MS);
                    timeout = Math.max(200, Math.min(MAX_TIMEOUT_MS, timeout));
                    JSONObject execRes = runExecString(cmd, argsJson, timeout);
                    status = 200;
                    resp = execRes.toString();
                }
            } else if ("GET".equals(method) && "/help".equals(path)) {
                JSONObject h = new JSONObject();
                h.put("ok", true);
                h.put("host", expectedHost);
                h.put("endpoints", new JSONArray()
                        .put("GET /ping")
                        .put("GET /state")
                        .put("GET /logs?since=&limit=&level=&tag=")
                        .put("POST /exec {cmd, args?, timeoutMs?}")
                        .put("GET /help"));
                JSONArray cmds = new JSONArray();
                String[] sorted = ALLOWED_CMDS.toArray(new String[0]);
                Arrays.sort(sorted);
                for (String c : sorted) cmds.put(c);
                h.put("cmds", cmds);
                status = 200;
                resp = h.toString();
            } else {
                status = 404;
                resp = "{\"ok\":false,\"err\":\"not found\"}";
            }

            writeJson(out, status, resp);
        } catch (Throwable t) {
            try {
                OutputStream out = sock.getOutputStream();
                status = 500;
                writeJson(out, 500, "{\"ok\":false,\"err\":\"internal error\"}");
            } catch (Throwable ignored) {
            }
        } finally {
            long ms = System.currentTimeMillis() - t0;
            // 安全红线：仅记录方法/路径/状态码/耗时，绝不记录 Token 或请求体
            AtomicFileOps.writeWarnLog(dataRoot, status >= 500 ? "E" : (status >= 400 ? "W" : "I"),
                    "REQ", method + " " + path + " " + status + " " + ms + "ms");
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private JSONObject runExecInternal(String cmd, JSONObject args, int timeoutMs) {
        return runExecString(cmd, args == null ? "{}" : args.toString(), timeoutMs);
    }

    private JSONObject runExecString(String cmd, String argsJson, int timeoutMs) {
        long t0 = System.currentTimeMillis();
        JSONObject out = new JSONObject();
        try {
            if (jsDispatcher == null) {
                out.put("ok", false);
                out.put("err", "no dispatcher");
                out.put("ms", 0);
                return out;
            }
            String execId = "e" + execSeq.incrementAndGet();
            CompletableFuture<String> fut = new CompletableFuture<>();
            pendingExecs.put(execId, fut);
            try {
                jsDispatcher.dispatch(execId, cmd, argsJson);
            } catch (Throwable t) {
                pendingExecs.remove(execId);
                out.put("ok", false);
                out.put("err", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                out.put("ms", System.currentTimeMillis() - t0);
                return out;
            }

            String raw;
            try {
                raw = fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                pendingExecs.remove(execId);
                out.put("ok", false);
                out.put("err", "timeout");
                out.put("ms", System.currentTimeMillis() - t0);
                AtomicFileOps.writeWarnLog(dataRoot, "W", "EXEC", cmd + " timeout " + timeoutMs + "ms");
                return out;
            }

            byte[] rawBytes = raw.getBytes(StandardCharsets.UTF_8);
            long ms = System.currentTimeMillis() - t0;
            if (rawBytes.length > MAX_RESPONSE_BYTES - 256) {
                String cut = new String(rawBytes, 0, Math.min(rawBytes.length, MAX_RESPONSE_BYTES - 512), StandardCharsets.UTF_8);
                out.put("ok", true);
                out.put("result", cut);
                out.put("truncated", true);
                out.put("ms", ms);
                AtomicFileOps.writeWarnLog(dataRoot, "I", "EXEC", cmd + " ok(trunc) " + ms + "ms");
                return out;
            }

            try {
                JSONObject parsed = new JSONObject(raw);
                if (parsed.has("ok") && (parsed.has("result") || parsed.has("err"))) {
                    parsed.put("ms", ms);
                    AtomicFileOps.writeWarnLog(dataRoot, parsed.optBoolean("ok", true) ? "I" : "W",
                            "EXEC", cmd + (parsed.optBoolean("ok", true) ? " ok " : " err ") + ms + "ms");
                    return parsed;
                }
                out.put("ok", true);
                out.put("result", parsed);
                out.put("ms", ms);
            } catch (Throwable ignored) {
                out.put("ok", true);
                out.put("result", raw);
                out.put("ms", ms);
            }
            AtomicFileOps.writeWarnLog(dataRoot, "I", "EXEC", cmd + " ok " + ms + "ms");
            return out;
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("err", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                out.put("ms", System.currentTimeMillis() - t0);
            } catch (Throwable ignored) {}
            return out;
        }
    }

    private static String readAsciiLine(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int b;
        boolean sawAny = false;
        while ((b = in.read()) != -1) {
            sawAny = true;
            if (b == '\n') break;
            if (b != '\r') {
                if (bos.size() >= maxLen) break;
                bos.write(b);
            }
        }
        if (!sawAny && bos.size() == 0) return null;
        return new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            off += n;
        }
        if (off < len) return Arrays.copyOf(buf, off);
        return buf;
    }

    private static Map<String, String> parseQuery(String qs) {
        Map<String, String> map = new HashMap<>();
        if (qs == null || qs.isEmpty()) return map;
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            try {
                if (eq > 0) {
                    map.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } else if (!pair.isEmpty()) {
                    map.put(URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (Throwable ignored) {
            }
        }
        return map;
    }

    private static long parseLongSafe(String s, long def) {
        if (s == null || s.trim().isEmpty()) return def;
        try { return Long.parseLong(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    private static void writeJson(OutputStream out, int code, String json) throws IOException {
        String reason = code == 200 ? "OK"
                : code == 400 ? "Bad Request"
                : code == 401 ? "Unauthorized"
                : code == 403 ? "Forbidden"
                : code == 404 ? "Not Found"
                : code == 413 ? "Payload Too Large"
                : "Internal Server Error";
        byte[] body = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n"
                + "Content-Length: " + body.length + "\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
