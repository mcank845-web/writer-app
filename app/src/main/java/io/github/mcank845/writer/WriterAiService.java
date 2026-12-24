package io.github.mcank845.writer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 原生 AI 查病句通道与状态管理（v1.3.0 / 2.1 + 2.2 + 2.3）：
 * - files/ai/key.txt      API Key（仅单行纯文本，写入即设 600 权限，永不回传全量密钥给前端）
 * - files/ai/cfg.json     {baseUrl, model, timeoutSec, maxIssues, multiRound, inPricePer1k, outPricePer1k}
 * - files/ai/ledger.jsonl 成本记账，每行一条调用记录
 * - files/ai/seen.json    已报/已忽略清单（按 chapterId 分组，最多保留最近 20 章）
 * - files/memory/         本轮仅创建空目录占位，不写业务数据
 */
public final class WriterAiService {

    public interface StreamCallback {
        void onChunk(String reqId, String delta);
    }

    public static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    public static final String DEFAULT_MODEL = "gpt-4o-mini";
    public static final int DEFAULT_TIMEOUT_SEC = 90;
    public static final int DEFAULT_MAX_ISSUES = 20;
    public static final int CONNECT_TIMEOUT_MS = 15000;
    public static final int MAX_SEEN_CHAPTERS = 20;
    public static final int MAX_HISTORY_ITEMS = 200;

    public static final String SYSTEM_PROMPT =
            "你是中文校对。下面给出按 段号-句号 编号的正文。\n" +
            "只输出 JSON：{\"issues\":[{\"p\":段号,\"s\":句号,\"kind\":\"错别字|语病|标点|重复|其他\"," +
            "\"quote\":\"原文最多12字\",\"reason\":\"一句话原因\",\"suggest\":\"建议改法\"}]}\n" +
            "规则：只报真正的问题，宁少勿多；quote 必须是原文片段；不要解释、不要 markdown。";

    private static final Set<String> VALID_KINDS = new HashSet<>(
            Arrays.asList("错别字", "语病", "标点", "重复", "其他")
    );

    private final File aiDir;
    private final File memoryDir;
    private final File logRootDir;
    private final File keyFile;
    private final File cfgFile;
    private final File ledgerFile;
    private final File seenFile;
    private final File historyFile;
    private final Object aiLock = new Object();

    public WriterAiService(File appFilesDir, File logRootDir) {
        this.aiDir = new File(appFilesDir, "ai");
        this.memoryDir = new File(appFilesDir, "memory");
        this.logRootDir = logRootDir;
        this.keyFile = new File(aiDir, "key.txt");
        this.cfgFile = new File(aiDir, "cfg.json");
        this.ledgerFile = new File(aiDir, "ledger.jsonl");
        this.seenFile = new File(aiDir, "seen.json");
        this.historyFile = new File(aiDir, "history.json");
        ensureDirs();
    }

    private void ensureDirs() {
        try {
            AtomicFileOps.ensureDir(aiDir);
            restrictOwnerOnly(aiDir, true);
            // 预留给 2.5 轮的记忆库空目录（本轮严禁写入任何业务文件）
            AtomicFileOps.ensureDir(memoryDir);
        } catch (IOException ignored) {
        }
    }

    private static void restrictOwnerOnly(File f, boolean isDir) {
        if (f == null || !f.exists()) return;
        try {
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
            if (!isDir) {
                f.setExecutable(false, false);
            }
        } catch (Throwable ignored) {
        }
        try {
            Set<PosixFilePermission> perms = isDir
                    ? EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                    : EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(f.toPath(), perms);
        } catch (Throwable ignored) {
        }
    }

    private String readKey() {
        synchronized (aiLock) {
            if (!keyFile.exists() || !keyFile.isFile()) return "";
            try {
                String raw = new String(AtomicFileOps.readAllBytes(keyFile), StandardCharsets.UTF_8);
                raw = AtomicFileOps.stripUtf8Bom(raw).replace("\r", "").replace("\n", "").trim();
                return raw;
            } catch (Exception e) {
                return "";
            }
        }
    }

    private static String computeTail4(String key) {
        if (key == null || key.isEmpty()) return "";
        if (key.length() <= 4) return "****";
        return key.substring(key.length() - 4);
    }

    private JSONObject readCfgObject() {
        synchronized (aiLock) {
            JSONObject def = new JSONObject();
            try {
                def.put("baseUrl", DEFAULT_BASE_URL);
                def.put("model", DEFAULT_MODEL);
                def.put("timeoutSec", DEFAULT_TIMEOUT_SEC);
                def.put("maxIssues", DEFAULT_MAX_ISSUES);
                def.put("multiRound", false);
                def.put("inPricePer1k", 0.001d);
                def.put("outPricePer1k", 0.002d);
            } catch (JSONException ignored) {
            }
            if (!cfgFile.exists() || !cfgFile.isFile()) {
                return def;
            }
            AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(cfgFile, text -> {
                try {
                    new JSONObject(text);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            });
            if (rr.text == null) return def;
            try {
                JSONObject saved = new JSONObject(rr.text);
                if (saved.has("baseUrl")) def.put("baseUrl", saved.optString("baseUrl", DEFAULT_BASE_URL));
                if (saved.has("model")) def.put("model", saved.optString("model", DEFAULT_MODEL));
                if (saved.has("timeoutSec")) def.put("timeoutSec", Math.max(15, Math.min(300, saved.optInt("timeoutSec", DEFAULT_TIMEOUT_SEC))));
                if (saved.has("maxIssues")) def.put("maxIssues", Math.max(1, Math.min(50, saved.optInt("maxIssues", DEFAULT_MAX_ISSUES))));
                if (saved.has("multiRound")) def.put("multiRound", saved.optBoolean("multiRound", false));
                if (saved.has("inPricePer1k")) def.put("inPricePer1k", Math.max(0d, saved.optDouble("inPricePer1k", 0.001d)));
                if (saved.has("outPricePer1k")) def.put("outPricePer1k", Math.max(0d, saved.optDouble("outPricePer1k", 0.002d)));
            } catch (Exception ignored) {
            }
            return def;
        }
    }

    /** 前端安全读取配置：绝不返回完整 API key，只返回 hasKey 与 tail4。 */
    public JSONObject aiGetCfg() {
        synchronized (aiLock) {
            JSONObject cfg = readCfgObject();
            String key = readKey();
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true);
                out.put("hasKey", !key.isEmpty());
                out.put("tail4", computeTail4(key));
                out.put("baseUrl", cfg.optString("baseUrl", DEFAULT_BASE_URL));
                out.put("model", cfg.optString("model", DEFAULT_MODEL));
                out.put("timeoutSec", cfg.optInt("timeoutSec", DEFAULT_TIMEOUT_SEC));
                out.put("maxIssues", cfg.optInt("maxIssues", DEFAULT_MAX_ISSUES));
                out.put("multiRound", cfg.optBoolean("multiRound", false));
                out.put("inPricePer1k", cfg.optDouble("inPricePer1k", 0.001d));
                out.put("outPricePer1k", cfg.optDouble("outPricePer1k", 0.002d));
            } catch (JSONException ignored) {
            }
            return out;
        }
    }

    /** 保存 AI 配置与 API key（key 传空表示不修改，写 key.txt 时强制 600 权限）。 */
    public JSONObject aiSetCfg(JSONObject payload) {
        synchronized (aiLock) {
            try {
                ensureDirs();
                JSONObject cfg = readCfgObject();
                if (payload != null) {
                    if (payload.has("baseUrl")) {
                        String u = payload.optString("baseUrl", "").trim().replaceAll("/+$", "");
                        cfg.put("baseUrl", u.isEmpty() ? DEFAULT_BASE_URL : u);
                    }
                    if (payload.has("model")) {
                        String m = payload.optString("model", "").trim();
                        cfg.put("model", m.isEmpty() ? DEFAULT_MODEL : m);
                    }
                    if (payload.has("timeoutSec")) {
                        cfg.put("timeoutSec", Math.max(15, Math.min(300, payload.optInt("timeoutSec", DEFAULT_TIMEOUT_SEC))));
                    }
                    if (payload.has("maxIssues")) {
                        cfg.put("maxIssues", Math.max(1, Math.min(50, payload.optInt("maxIssues", DEFAULT_MAX_ISSUES))));
                    }
                    if (payload.has("multiRound")) {
                        cfg.put("multiRound", payload.optBoolean("multiRound", false));
                    }
                    if (payload.has("inPricePer1k")) {
                        cfg.put("inPricePer1k", Math.max(0d, payload.optDouble("inPricePer1k", 0.001d)));
                    }
                    if (payload.has("outPricePer1k")) {
                        cfg.put("outPricePer1k", Math.max(0d, payload.optDouble("outPricePer1k", 0.002d)));
                    }
                    if (payload.optBoolean("clearKey", false)) {
                        AtomicFileOps.deleteWithBak(keyFile);
                    } else if (payload.has("key")) {
                        String newKey = payload.optString("key", "").replace("\r", "").replace("\n", "").trim();
                        if (!newKey.isEmpty()) {
                            AtomicFileOps.atomicWriteUtf8(keyFile, newKey);
                            restrictOwnerOnly(keyFile, false);
                        }
                    }
                }
                AtomicFileOps.atomicWriteUtf8(cfgFile, cfg.toString());
                return aiGetCfg();
            } catch (Exception e) {
                AtomicFileOps.writeCrashLog(logRootDir, e);
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("error", "保存 AI 设置失败：" + e.getMessage());
                } catch (JSONException ignored) {
                }
                return err;
            }
        }
    }

    /** 发起一次查病句请求（OpenAI 兼容 SSE 流式，按五分类故障区分 + 全程记账）。 */
    public JSONObject aiCheck(JSONObject payload, StreamCallback callback) {
        String reqId = payload != null ? payload.optString("reqId", "") : "";
        String chapterId = payload != null ? payload.optString("chapterId", "") : "";
        JSONObject cfg = readCfgObject();
        String baseUrl = cfg.optString("baseUrl", DEFAULT_BASE_URL).trim();
        String model = cfg.optString("model", DEFAULT_MODEL).trim();
        int timeoutSec = Math.max(15, Math.min(300, cfg.optInt("timeoutSec", DEFAULT_TIMEOUT_SEC)));
        int maxIssues = Math.max(1, Math.min(50, cfg.optInt("maxIssues", DEFAULT_MAX_ISSUES)));
        double inPrice = cfg.optDouble("inPricePer1k", 0.001d);
        double outPrice = cfg.optDouble("outPricePer1k", 0.002d);

        JSONArray sentences = payload != null ? payload.optJSONArray("sentences") : null;
        JSONArray seenArr = payload != null ? payload.optJSONArray("seen") : null;
        int round = payload != null ? payload.optInt("round", 1) : 1;
        String rawText = payload != null ? payload.optString("text", "") : "";

        Set<String> validKeys = new HashSet<>();
        String userPrompt = buildUserPrompt(sentences, rawText, round, seenArr, validKeys);
        int promptChars = SYSTEM_PROMPT.length() + userPrompt.length();

        String key = readKey();
        if (key.isEmpty()) {
            // 红线：没配置 key 时绝不创建连接、绝不发网络请求，直接写诊断日志并记账
            AtomicFileOps.writeWarnLog(logRootDir, "AI_NO_KEY",
                    "未配置 key，已阻止网络请求 chapterId=" + chapterId + " round=" + round);
            JSONObject usage = buildAndAppendLedger(chapterId, model, promptChars, 0, inPrice, outPrice, false, "no-key");
            return buildFailureResult("no-key", "未配置 key，请先到「AI 设置」填写 API Key", usage);
        }

        if (baseUrl.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(chapterId, model, promptChars, 0, inPrice, outPrice, false, "offline");
            return buildFailureResult("offline", "接口地址（Base URL）未填写，请到「AI 设置」检查", usage);
        }

        String endpoint = baseUrl.replaceAll("/+$", "");
        if (!endpoint.endsWith("/chat/completions")) {
            endpoint = endpoint + "/chat/completions";
        }

        HttpURLConnection conn = null;
        StringBuilder replyBuf = new StringBuilder();
        try {
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(timeoutSec * 1000);
            conn.setDoInput(true);
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Accept", "text/event-stream");

            JSONObject body = new JSONObject();
            body.put("model", model);
            JSONArray msgs = new JSONArray();
            msgs.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
            msgs.put(new JSONObject().put("role", "user").put("content", userPrompt));
            body.put("messages", msgs);
            body.put("stream", true);
            body.put("temperature", 0.2d);
            body.put("max_tokens", 2000);

            byte[] reqBytes = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(reqBytes);
                os.flush();
            }

            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                String errBody = readStreamLimited(conn.getErrorStream(), 16384);
                FailureInfo fi = classifyHttpFailure(status, errBody);
                AtomicFileOps.writeWarnLog(logRootDir, "AI_HTTP_" + status,
                        "kind=" + fi.errKind + " model=" + model + " msg=" + fi.message);
                JSONObject usage = buildAndAppendLedger(chapterId, model, promptChars, 0, inPrice, outPrice, false, fi.errKind);
                return buildFailureResult(fi.errKind, fi.message, usage);
            }

            // 解析 SSE 流
            InputStream is = conn.getInputStream();
            StringBuilder nonSseBuf = new StringBuilder();
            boolean sawSsePrefix = false;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith(":")) {
                        continue;
                    }
                    if (trimmed.startsWith("data:")) {
                        sawSsePrefix = true;
                        String data = trimmed.substring(5).trim();
                        if ("[DONE]".equals(data)) {
                            break;
                        }
                        if (data.isEmpty()) continue;
                        JSONObject ev = new JSONObject(data);
                        if (ev.has("error") && !ev.isNull("error")) {
                            String errText = ev.opt("error").toString();
                            FailureInfo fi = classifyHttpFailure(400, errText);
                            JSONObject usage = buildAndAppendLedger(
                                    chapterId, model, promptChars, replyBuf.length(), inPrice, outPrice, false, fi.errKind);
                            return buildFailureResult(fi.errKind, fi.message, usage);
                        }
                        JSONArray choices = ev.optJSONArray("choices");
                        if (choices != null && choices.length() > 0) {
                            JSONObject ch0 = choices.optJSONObject(0);
                            if (ch0 != null) {
                                JSONObject deltaObj = ch0.optJSONObject("delta");
                                if (deltaObj != null && deltaObj.has("content") && !deltaObj.isNull("content")) {
                                    String piece = deltaObj.optString("content", "");
                                    if (!piece.isEmpty()) {
                                        replyBuf.append(piece);
                                        if (callback != null) {
                                            callback.onChunk(reqId, piece);
                                        }
                                    }
                                }
                            }
                        }
                    } else if (!sawSsePrefix) {
                        nonSseBuf.append(trimmed).append('\n');
                    }
                }
            }

            if (!sawSsePrefix && nonSseBuf.length() > 0) {
                String whole = nonSseBuf.toString().trim();
                try {
                    JSONObject obj = new JSONObject(whole);
                    if (obj.has("error") && !obj.isNull("error")) {
                        FailureInfo fi = classifyHttpFailure(400, whole);
                        JSONObject usage = buildAndAppendLedger(chapterId, model, promptChars, 0, inPrice, outPrice, false, fi.errKind);
                        return buildFailureResult(fi.errKind, fi.message, usage);
                    }
                    JSONArray choices = obj.optJSONArray("choices");
                    if (choices != null && choices.length() > 0) {
                        JSONObject ch0 = choices.optJSONObject(0);
                        JSONObject msg = ch0 != null ? ch0.optJSONObject("message") : null;
                        String content = msg != null ? msg.optString("content", "") : "";
                        if (!content.isEmpty()) {
                            replyBuf.append(content);
                            if (callback != null) {
                                callback.onChunk(reqId, content);
                            }
                        }
                    }
                } catch (Exception ignored) {
                    replyBuf.append(whole);
                }
            }

            String replyText = replyBuf.toString();
            int replyChars = replyText.length();

            JSONArray issues = parseAndNormalizeIssues(replyText, validKeys, maxIssues);
            if (issues == null) {
                String snippet = replyText.length() > 400 ? replyText.substring(0, 400) : replyText;
                AtomicFileOps.writeWarnLog(logRootDir, "AI_BAD_FORMAT",
                        "模型返回格式不对 snippet=" + snippet.replace('\n', ' '));
                JSONObject usage = buildAndAppendLedger(
                        chapterId, model, promptChars, replyChars, inPrice, outPrice, false, "bad-format");
                return buildFailureResult("bad-format", "模型返回格式不对，请重试或检查模型", usage);
            }

            JSONObject usage = buildAndAppendLedger(
                    chapterId, model, promptChars, replyChars, inPrice, outPrice, true, null);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("issues", issues);
            ok.put("usage", usage);
            ok.put("error", JSONObject.NULL);
            return ok;
        } catch (SocketTimeoutException te) {
            AtomicFileOps.writeWarnLog(logRootDir, "AI_TIMEOUT", "超时：" + te.getMessage());
            JSONObject usage = buildAndAppendLedger(
                    chapterId, model, promptChars, replyBuf.length(), inPrice, outPrice, false, "offline");
            return buildFailureResult("offline", "网络请求超时（offline），请检查网络或调大超时秒数", usage);
        } catch (IOException ioe) {
            String msg = ioe.getMessage() == null ? ioe.getClass().getSimpleName() : ioe.getMessage();
            AtomicFileOps.writeWarnLog(logRootDir, "AI_OFFLINE", "网络异常：" + msg);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, model, promptChars, replyBuf.length(), inPrice, outPrice, false, "offline");
            return buildFailureResult("offline", "网络连接异常或域名不可达（offline）：" + msg, usage);
        } catch (Exception e) {
            AtomicFileOps.writeCrashLog(logRootDir, e);
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            JSONObject usage = buildAndAppendLedger(
                    chapterId, model, promptChars, replyBuf.length(), inPrice, outPrice, false, "offline");
            return buildFailureResult("offline", "请求异常（offline）：" + msg, usage);
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String buildUserPrompt(
            JSONArray sentences,
            String rawText,
            int round,
            JSONArray seenArr,
            Set<String> validKeysOut
    ) {
        StringBuilder sb = new StringBuilder();
        if (sentences != null && sentences.length() > 0) {
            for (int i = 0; i < sentences.length(); i++) {
                JSONObject item = sentences.optJSONObject(i);
                if (item == null) continue;
                int p = item.optInt("p", -1);
                int s = item.optInt("s", -1);
                String t = item.optString("text", "").trim();
                if (p < 0 || s < 0 || t.isEmpty()) continue;
                validKeysOut.add(p + "-" + s);
                sb.append(p).append('-').append(s).append('\t').append(t).append('\n');
            }
        } else if (rawText != null && !rawText.isEmpty()) {
            String[] lines = rawText.replace("\r\n", "\n").split("\n");
            int p = 0;
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                validKeysOut.add(p + "-0");
                sb.append(p).append("-0\t").append(trimmed).append('\n');
                p++;
            }
        }

        if (round > 1 && seenArr != null && seenArr.length() > 0) {
            sb.append("\n已报清单（位置+类型，不含原文，请只报上面没提过的新问题）：\n");
            for (int i = 0; i < seenArr.length(); i++) {
                JSONObject si = seenArr.optJSONObject(i);
                if (si == null) continue;
                int p = si.optInt("p", -1);
                int s = si.optInt("s", -1);
                if (p < 0 || s < 0) continue;
                String kind = si.optString("kind", "其他");
                sb.append(p).append('-').append(s).append('\t').append(kind).append('\n');
            }
        }
        return sb.toString().trim();
    }

    /** 解析并过滤模型输出的 issues JSON；越界丢弃、同 (p,s) 仅保留第一条、超过 maxIssues 截断。 */
    static JSONArray parseAndNormalizeIssues(String replyText, Set<String> validKeys, int maxIssues) {
        if (replyText == null) return null;
        String trimmed = replyText.trim();
        if (trimmed.isEmpty()) return null;

        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            if (firstNl > 0) {
                trimmed = trimmed.substring(firstNl + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
            trimmed = trimmed.trim();
        }

        JSONObject root;
        try {
            root = new JSONObject(trimmed);
        } catch (Exception e) {
            // 仅在首尾存在少量包裹字符且能解析为合法对象时提取最外层 {...}
            int l = trimmed.indexOf('{');
            int r = trimmed.lastIndexOf('}');
            if (l < 0 || r <= l) return null;
            try {
                root = new JSONObject(trimmed.substring(l, r + 1));
            } catch (Exception e2) {
                return null;
            }
        }

        JSONArray rawIssues = root.optJSONArray("issues");
        if (rawIssues == null) return null;

        JSONArray clean = new JSONArray();
        Set<String> seenPos = new HashSet<>();
        for (int i = 0; i < rawIssues.length(); i++) {
            if (clean.length() >= maxIssues) break;
            JSONObject it = rawIssues.optJSONObject(i);
            if (it == null) continue;
            int p = it.optInt("p", -1);
            int s = it.optInt("s", -1);
            if (p < 0 || s < 0) continue;
            String posKey = p + "-" + s;
            if (validKeys != null && !validKeys.isEmpty() && !validKeys.contains(posKey)) {
                continue;
            }
            if (seenPos.contains(posKey)) {
                continue;
            }
            seenPos.add(posKey);

            String kind = it.optString("kind", "其他").trim();
            if (!VALID_KINDS.contains(kind)) {
                kind = "其他";
            }
            String quote = it.optString("quote", "").trim();
            if (quote.length() > 16) {
                quote = quote.substring(0, 16);
            }
            String reason = it.optString("reason", "").trim();
            if (reason.isEmpty()) reason = kind;
            String suggest = it.optString("suggest", "").trim();

            JSONObject norm = new JSONObject();
            try {
                norm.put("p", p);
                norm.put("s", s);
                norm.put("kind", kind);
                norm.put("quote", quote);
                norm.put("reason", reason);
                norm.put("suggest", suggest);
                clean.put(norm);
            } catch (JSONException ignored) {
            }
        }
        return clean;
    }

    static final class FailureInfo {
        final String errKind;
        final String message;

        FailureInfo(String errKind, String message) {
            this.errKind = errKind;
            this.message = message;
        }
    }

    /** 错误分类：按五分类返回可区分中文提示，绝不笼统输出“请求失败”。 */
    static FailureInfo classifyHttpFailure(int httpStatus, String errBody) {
        String raw = errBody == null ? "" : errBody;
        String lower = raw.toLowerCase(Locale.US);

        if (httpStatus == 429) {
            return new FailureInfo("rate-limit", "触发频率限制（HTTP 429 rate-limit），请稍后再试");
        }
        if (httpStatus == 400 && (lower.contains("content_filter")
                || lower.contains("sensitive")
                || lower.contains("moderation")
                || lower.contains("inappropriate")
                || raw.contains("敏感")
                || raw.contains("审核")
                || raw.contains("违规"))) {
            return new FailureInfo("rejected", "内容触发安全审核拒绝（rejected），请调整措辞后重试");
        }
        if (httpStatus == 402
                || raw.contains("余额")
                || raw.contains("欠费")
                || lower.contains("insufficient")
                || lower.contains("credit")
                || lower.contains("quota")
                || lower.contains("billing")) {
            return new FailureInfo("insufficient", "账户余额不足或配额耗尽（HTTP " + httpStatus + " insufficient），请充值后重试");
        }
        if (httpStatus == 401 || httpStatus == 403
                || lower.contains("invalid_api_key")
                || lower.contains("incorrect api key")
                || lower.contains("authentication")
                || lower.contains("unauthorized")
                || raw.contains("鉴权")) {
            return new FailureInfo("insufficient", "API Key 鉴权失败（HTTP " + httpStatus + "），请检查 AI 设置中的密钥");
        }
        if (httpStatus == 400) {
            return new FailureInfo("rejected", "接口拒绝当前请求参数（HTTP 400），请检查模型名或正文内容");
        }
        if (httpStatus == 404) {
            return new FailureInfo("offline", "接口地址或模型不存在（HTTP 404），请检查 Base URL 与模型名称");
        }
        return new FailureInfo("offline", "模型服务端异常（HTTP " + httpStatus + "），请稍后重试");
    }

    private JSONObject buildAndAppendLedger(
            String chapterId,
            String model,
            int promptChars,
            int replyChars,
            double inPricePer1k,
            double outPricePer1k,
            boolean ok,
            String errKind
    ) {
        int estInTok = (int) Math.round(promptChars * 0.6d);
        int estOutTok = (int) Math.round(replyChars * 0.6d);
        double cost = (estInTok / 1000.0d) * inPricePer1k + (estOutTok / 1000.0d) * outPricePer1k;
        double estCost = Math.round(cost * 1_000_000.0d) / 1_000_000.0d;

        JSONObject row = new JSONObject();
        try {
            row.put("at", System.currentTimeMillis());
            row.put("chapterId", chapterId == null ? "" : chapterId);
            row.put("model", model == null ? "" : model);
            row.put("promptChars", promptChars);
            row.put("replyChars", replyChars);
            row.put("estInTok", estInTok);
            row.put("estOutTok", estOutTok);
            row.put("estCost", estCost);
            row.put("ok", ok);
            row.put("errKind", errKind == null ? JSONObject.NULL : errKind);
        } catch (JSONException ignored) {
        }

        synchronized (aiLock) {
            try {
                ensureDirs();
                byte[] lineBytes = (row.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                try (FileOutputStream fos = new FileOutputStream(ledgerFile, true)) {
                    fos.write(lineBytes);
                    fos.flush();
                    try {
                        fos.getFD().sync();
                    } catch (IOException ignored) {
                    }
                }
            } catch (Exception e) {
                AtomicFileOps.writeCrashLog(logRootDir, e);
            }
        }
        return row;
    }

    private static JSONObject buildFailureResult(String errKind, String error, JSONObject usage) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("errKind", errKind);
            out.put("error", error);
            out.put("issues", new JSONArray());
            out.put("usage", usage == null ? new JSONObject() : usage);
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** 读回最近 N 条成本记账记录（倒序，最新在前）。 */
    public JSONObject aiLedger(int limit) {
        int cap = Math.max(1, Math.min(200, limit));
        synchronized (aiLock) {
            JSONArray items = new JSONArray();
            int totalCalls = 0;
            int okCalls = 0;
            double totalCost = 0d;
            double todayCost = 0d;
            String todayYmd = AtomicFileOps.utcPlus8Ymd(System.currentTimeMillis());
            if (ledgerFile.exists() && ledgerFile.isFile()) {
                try {
                    String raw = new String(AtomicFileOps.readAllBytes(ledgerFile), StandardCharsets.UTF_8);
                    String[] lines = raw.split("\n");
                    List<JSONObject> parsed = new ArrayList<>();
                    for (String line : lines) {
                        String t = line.trim();
                        if (t.isEmpty()) continue;
                        try {
                            JSONObject row = new JSONObject(t);
                            totalCalls++;
                            if (row.optBoolean("ok", false)) okCalls++;
                            double c = row.optDouble("estCost", 0d);
                            totalCost += c;
                            long at = row.optLong("at", 0L);
                            if (at > 0 && todayYmd.equals(AtomicFileOps.utcPlus8Ymd(at))) {
                                todayCost += c;
                            }
                            parsed.add(row);
                        } catch (Exception ignored) {
                        }
                    }
                    int start = Math.max(0, parsed.size() - cap);
                    for (int i = parsed.size() - 1; i >= start; i--) {
                        items.put(parsed.get(i));
                    }
                } catch (Exception e) {
                    AtomicFileOps.writeCrashLog(logRootDir, e);
                }
            }
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true);
                out.put("items", items);
                out.put("totalCalls", totalCalls);
                out.put("okCalls", okCalls);
                out.put("todayCost", Math.round(todayCost * 1_000_000.0d) / 1_000_000.0d);
                out.put("totalCost", Math.round(totalCost * 1_000_000.0d) / 1_000_000.0d);
            } catch (JSONException ignored) {
            }
            return out;
        }
    }

    /** 读取查病句历史记录（files/ai/history.json，按时间倒序，最多 200 条）。 */
    public JSONObject aiListHistory() {
        synchronized (aiLock) {
            JSONArray items = readHistoryArray();
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true);
                out.put("items", items);
            } catch (JSONException ignored) {
            }
            return out;
        }
    }

    /** 追加一条查病句历史记录到 files/ai/history.json（倒序，上限 200 条）。 */
    public JSONObject aiAddHistory(JSONObject entry) {
        synchronized (aiLock) {
            JSONObject out = new JSONObject();
            if (entry == null) {
                try {
                    out.put("ok", false);
                    out.put("error", "empty-entry");
                } catch (JSONException ignored) {
                }
                return out;
            }
            try {
                ensureDirs();
                JSONArray prev = readHistoryArray();
                JSONObject clean = new JSONObject();
                long now = entry.optLong("at", System.currentTimeMillis());
                String id = entry.optString("id", "").trim();
                if (id.isEmpty()) id = "h_" + now + "_" + prev.length();
                clean.put("id", id);
                clean.put("bookId", entry.optString("bookId", ""));
                clean.put("bookTitle", entry.optString("bookTitle", ""));
                clean.put("chapterId", entry.optString("chapterId", ""));
                clean.put("chapterTitle", entry.optString("chapterTitle", ""));
                clean.put("at", now);
                clean.put("roundCount", Math.max(1, entry.optInt("roundCount", 1)));
                JSONArray iss = entry.optJSONArray("issues");
                if (iss == null) iss = new JSONArray();
                clean.put("issueCount", iss.length());
                clean.put("issues", iss);

                JSONArray next = new JSONArray();
                next.put(clean);
                for (int i = 0; i < prev.length() && next.length() < MAX_HISTORY_ITEMS; i++) {
                    JSONObject item = prev.optJSONObject(i);
                    if (item != null) next.put(item);
                }
                JSONObject root = new JSONObject();
                root.put("items", next);
                AtomicFileOps.atomicWriteUtf8(historyFile, root.toString());

                out.put("ok", true);
                out.put("items", next);
                return out;
            } catch (Exception e) {
                AtomicFileOps.writeCrashLog(logRootDir, e);
                try {
                    out.put("ok", false);
                    out.put("error", e.getMessage());
                } catch (JSONException ignored) {
                }
                return out;
            }
        }
    }

    private JSONArray readHistoryArray() {
        if (!historyFile.exists() || !historyFile.isFile()) return new JSONArray();
        AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(historyFile, text -> {
            try {
                JSONObject o = new JSONObject(text);
                return o.opt("items") instanceof JSONArray;
            } catch (Exception e) {
                return false;
            }
        });
        if (rr.text == null) return new JSONArray();
        try {
            JSONArray arr = new JSONObject(rr.text).optJSONArray("items");
            return arr != null ? arr : new JSONArray();
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private JSONObject readSeenRoot() {
        JSONObject def = new JSONObject();
        try {
            def.put("order", new JSONArray());
            def.put("chapters", new JSONObject());
        } catch (JSONException ignored) {
        }
        if (!seenFile.exists() || !seenFile.isFile()) return def;
        AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(seenFile, text -> {
            try {
                new JSONObject(text);
                return true;
            } catch (Exception e) {
                return false;
            }
        });
        if (rr.text == null) return def;
        try {
            JSONObject obj = new JSONObject(rr.text);
            if (!(obj.opt("order") instanceof JSONArray)) obj.put("order", new JSONArray());
            if (!(obj.opt("chapters") instanceof JSONObject)) obj.put("chapters", new JSONObject());
            return obj;
        } catch (Exception e) {
            return def;
        }
    }

    public JSONObject aiGetSeen(String chapterId) {
        synchronized (aiLock) {
            JSONObject out = new JSONObject();
            JSONObject root = readSeenRoot();
            JSONObject chMap = root.optJSONObject("chapters");
            JSONArray list = (chMap != null && chapterId != null && !chapterId.isEmpty())
                    ? chMap.optJSONArray(chapterId)
                    : null;
            try {
                out.put("ok", true);
                out.put("items", list != null ? list : new JSONArray());
            } catch (JSONException ignored) {
            }
            return out;
        }
    }

    /** 记录某章的已报或已忽略问题（仅存 p/s/kind/ignored/at，按最近 20 章 LRU 保留）。 */
    public JSONObject aiAddSeen(String chapterId, JSONArray items, boolean markIgnored) {
        synchronized (aiLock) {
            JSONObject out = new JSONObject();
            if (chapterId == null || chapterId.trim().isEmpty()) {
                try {
                    out.put("ok", true);
                    out.put("items", new JSONArray());
                } catch (JSONException ignored) {
                }
                return out;
            }
            try {
                ensureDirs();
                JSONObject root = readSeenRoot();
                JSONArray order = root.optJSONArray("order");
                JSONObject chapters = root.optJSONObject("chapters");
                if (order == null) order = new JSONArray();
                if (chapters == null) chapters = new JSONObject();

                JSONArray existing = chapters.optJSONArray(chapterId);
                List<JSONObject> merged = new ArrayList<>();
                Set<String> keyIndex = new HashSet<>();
                if (existing != null) {
                    for (int i = 0; i < existing.length(); i++) {
                        JSONObject e = existing.optJSONObject(i);
                        if (e == null) continue;
                        String k = e.optInt("p", -1) + "-" + e.optInt("s", -1);
                        if (keyIndex.add(k)) {
                            merged.add(new JSONObject(e.toString()));
                        }
                    }
                }
                if (items != null) {
                    long now = System.currentTimeMillis();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it == null) continue;
                        int p = it.optInt("p", -1);
                        int s = it.optInt("s", -1);
                        if (p < 0 || s < 0) continue;
                        String k = p + "-" + s;
                        String kind = it.optString("kind", "其他");
                        if (!keyIndex.contains(k)) {
                            keyIndex.add(k);
                            JSONObject entry = new JSONObject();
                            entry.put("p", p);
                            entry.put("s", s);
                            entry.put("kind", kind);
                            entry.put("ignored", markIgnored || it.optBoolean("ignored", false));
                            entry.put("at", now);
                            merged.add(entry);
                        } else if (markIgnored) {
                            for (JSONObject prev : merged) {
                                if (prev.optInt("p", -1) == p && prev.optInt("s", -1) == s) {
                                    prev.put("ignored", true);
                                    prev.put("at", now);
                                    break;
                                }
                            }
                        }
                    }
                }

                JSONArray nextList = new JSONArray();
                for (JSONObject m : merged) nextList.put(m);
                chapters.put(chapterId, nextList);

                // 更新 LRU 顺序，最多保留最近 20 章
                List<String> nextOrder = new ArrayList<>();
                for (int i = 0; i < order.length(); i++) {
                    String id = order.optString(i, "");
                    if (!id.isEmpty() && !id.equals(chapterId)) {
                        nextOrder.add(id);
                    }
                }
                nextOrder.add(chapterId);
                while (nextOrder.size() > MAX_SEEN_CHAPTERS) {
                    String dropId = nextOrder.remove(0);
                    chapters.remove(dropId);
                }

                JSONArray orderArr = new JSONArray();
                for (String id : nextOrder) orderArr.put(id);
                root.put("order", orderArr);
                root.put("chapters", chapters);

                AtomicFileOps.atomicWriteUtf8(seenFile, root.toString());
                out.put("ok", true);
                out.put("items", nextList);
                return out;
            } catch (Exception e) {
                AtomicFileOps.writeCrashLog(logRootDir, e);
                try {
                    out.put("ok", false);
                    out.put("error", e.getMessage());
                } catch (JSONException ignored) {
                }
                return out;
            }
        }
    }

    private static String readStreamLimited(InputStream is, int maxBytes) {
        if (is == null) return "";
        try (InputStream in = is) {
            byte[] buf = new byte[1024];
            StringBuilder sb = new StringBuilder();
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0 && total < maxBytes) {
                sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                total += n;
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
