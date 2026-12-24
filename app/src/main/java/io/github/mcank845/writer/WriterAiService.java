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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 原生 AI 查病句通道与状态管理（v1.3.2）：
 * - 四家厂商预设 + 自定义（DeepSeek / OpenAI / Anthropic / 阿里百炼 / 自定义）
 * - 双协议 Provider：OpenAiCompatProvider + AnthropicProvider
 * - DeepSeek 兼容：thinking={"type":"disabled"} + response_format={"type":"json_object"} + max_tokens=4000（400 unknown/unsupported 自动降级重试一次）
 * - 失败留痕：files/ai/last-fail.json（含前 8KB 原文） + logs/store-warn.log
 * - 模型发现：GET models + 降级内置清单
 * - files/memory/ 仍保持空目录，绝不写业务数据
 */
public final class WriterAiService {

    public interface StreamCallback {
        void onChunk(String reqId, String delta);
    }

    /** 只读书库访问接口（块三：仅允许读，严禁任何写入方法）。 */
    public interface ReadOnlyLibrary {
        JSONArray getActiveBooks();
        JSONObject listChapters(String bookId, String shardId);
        JSONObject loadChapter(String chapterId);
    }

    public static final int MAX_CHAT_SESSIONS = 50;
    public static final int MAX_TOOL_ROUNDS = 3;
    public static final int READ_CHAPTER_MAX_CHARS = 8000;

    public static final String CHAT_SYSTEM_PROMPT =
            "你是码字台里的 AI 创作助手。\n" +
            "当前仅提供三个严格只读工具，如需要查阅用户的小说内容，请单独输出一行工具指令（不要加多余文字）：\n" +
            "1) [[tool: list_books {}]]  —— 列出书架上的书名和章数\n" +
            "2) [[tool: list_chapters {\"book\":\"书名\",\"from\":1,\"count\":50}]]  —— 列出章节目录（最多50条）\n" +
            "3) [[tool: read_chapter {\"book\":\"书名\",\"chapter\":1}]]  —— 读取指定章节正文\n" +
            "硬约束：这些工具只是阅读，任何情况下都不许修改正文，也不许编造未读取到的正文内容。";

    private static final Pattern TOOL_CALL_PATTERN = Pattern.compile(
            "\\[\\[tool:\\s*([a-zA-Z0-9_]+)\\s*(\\{.*?\\})?\\s*\\]\\]",
            Pattern.DOTALL
    );

    public static final String DEFAULT_PROVIDER = "deepseek";
    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com";
    public static final String DEFAULT_MODEL = "deepseek-flash";
    public static final int DEFAULT_TIMEOUT_SEC = 90;
    public static final int DEFAULT_MAX_TOKENS = 4000;
    public static final double DEFAULT_TEMPERATURE = 0.2d;
    /** 查病句用户段的默认模板（占位符 {p} {s} {text}）。 */
    public static final String DEFAULT_CHECK_USER_TEMPLATE = "{p}-{s}\t{text}";
    /** 多轮自检追加要求的默认抬头。 */
    public static final String DEFAULT_CHECK_EXTRA = "上面已经报过下面这些位置，只报没提过的新问题：";
    public static final int DEFAULT_MAX_ISSUES = 20;
    public static final int MAX_CONFLICT_ITEMS = 50;
    public static final int MAX_CONFLICT_THREADS = 30;
    public static final int DEFAULT_SUMMARY_COUNT = 5;
    public static final int DEFAULT_SUMMARY_MAX_CHARS = 1500;
    public static final int MAX_EXTRACT_ITEMS = 30;
    public static final String EXTRACT_SYSTEM_PROMPT =
            "你是小说设定抽取助手。请从给出的章节正文里提取值得记录的设定条目候选。\n" +
            "只输出 JSON：{\"items\":[{\"category\":\"大类名\",\"name\":\"条目名\",\"desc\":\"简短特征说明\",\"quote\":\"原文依据片段\"}]}\n" +
            "规则：1）category 必须从用户提供的可用大类名称中选；2）只提取文中明确出现的人物/地名/物品/势力/规则设定；3）desc 简洁客观，不编造未出现的信息；4）没有可提取条目就输出 {\"items\":[]}；不要解释、不要 markdown。";
    public static final String SUMMARY_SYSTEM_PROMPT =
            "你是小说章节摘要助手。请把这一章的正文浓缩为一句到一段（80~250字）的客观剧情摘要。\n" +
            "要求：写清关键人物、地点、事件推进与结尾钩子；不要点评、不要加引号标题、不要改写正文，直接输出纯文本摘要。";
    public static final String CONFLICT_SYSTEM_PROMPT =
            "你是长篇小说设定一致性检查助手。只读分析正文与设定条目/伏笔之间是否存在矛盾。\n" +
            "只输出 JSON：{\"conflicts\":[{\"itemId\":\"设定id\",\"name\":\"设定名\",\"quote\":\"正文原句\",\"chapterId\":\"章id\",\"p\":段号,\"s\":句号,\"kind\":\"冲突类型\",\"note\":\"一句话说明\"}]}\n" +
            "规则：1）没有冲突就输出 {\"conflicts\":[]}；2）quote 必须是正文里能原样搜到的句子片段；3）p/s 严格对应正文给出的 段号-句号；4）宁少勿多，绝不修改或重写正文；不要解释、不要 markdown。";
    public static final int CONNECT_TIMEOUT_MS = 15000;
    public static final int MODELS_TIMEOUT_MS = 10000;
    public static final int MAX_SEEN_CHAPTERS = 20;
    public static final int MAX_HISTORY_ITEMS = 200;
    public static final String ANTHROPIC_VERSION = "2023-06-01";

    public static final String SYSTEM_PROMPT =
            "你是中文校对。下面给出按 段号-句号 编号的正文。\n" +
            "只输出 JSON：{\"issues\":[{\"p\":段号,\"s\":句号,\"kind\":\"错别字|语病|标点|重复|其他\"," +
            "\"scope\":\"word|sentence\",\"quote\":\"问题片段或完整原句\",\"reason\":\"一句话原因\",\"suggest\":\"建议改法\"}]}\n" +
            "规则：只报真正的问题，宁少勿多；局部错词用 scope:\"word\" 且 quote 给那个词；整句病句用 scope:\"sentence\" 且 quote 给整句原文；不要解释、不要 markdown。\n" +
            "只根据下面给出的句子本身判断，不要推测或引用未给出的上下文（例如人物名在别处的写法、前后文风格）；拿不准的不要报。";

    private static final Set<String> VALID_KINDS = new HashSet<>(
            Arrays.asList("错别字", "语病", "标点", "重复", "其他")
    );

    static final class AiCfg {
        String provider;
        String protocol;
        String baseUrl;
        String model;
        int timeoutSec;
        int maxIssues;
        boolean multiRound;
        int maxTokens = DEFAULT_MAX_TOKENS;
        double temperature = DEFAULT_TEMPERATURE;
        int connectTimeoutMs = CONNECT_TIMEOUT_MS;
        int readTimeoutMs = 0;
        int readChapterMaxChars = READ_CHAPTER_MAX_CHARS;
        String checkSystem = SYSTEM_PROMPT;
        String checkUserTpl = DEFAULT_CHECK_USER_TEMPLATE;
        String checkExtra = DEFAULT_CHECK_EXTRA;
        String chatSystem = CHAT_SYSTEM_PROMPT;
        double inPricePer1k;
        double outPricePer1k;
    }

    static final class ModelItem {
        final String id;
        final String name;

        ModelItem(String id, String name) {
            this.id = id;
            this.name = (name == null || name.isEmpty()) ? id : name;
        }
    }

    static final class ProviderException extends Exception {
        final int status;
        final String errKind;
        final String rawBody;

        ProviderException(int status, String errKind, String message, String rawBody) {
            super(message);
            this.status = status;
            this.errKind = errKind;
            this.rawBody = rawBody == null ? "" : rawBody;
        }
    }

    private static final int MAX_LEDGER_BYTES = 2 * 1024 * 1024;
    private static final int MAX_LEDGER_LINES = 5000;
    private static final int KEEP_LEDGER_LINES = 2000;
    private static final ThreadLocal<java.util.concurrent.atomic.AtomicReference<HttpURLConnection>> CHAT_CONN_SLOT =
            new ThreadLocal<>();
    private final java.util.concurrent.atomic.AtomicReference<HttpURLConnection> activeChatConn =
            new java.util.concurrent.atomic.AtomicReference<>();

    private static void registerActiveConn(HttpURLConnection conn) {
        java.util.concurrent.atomic.AtomicReference<HttpURLConnection> ref = CHAT_CONN_SLOT.get();
        if (ref != null) ref.set(conn);
    }

    private static void clearActiveConn(HttpURLConnection conn) {
        java.util.concurrent.atomic.AtomicReference<HttpURLConnection> ref = CHAT_CONN_SLOT.get();
        if (ref != null) ref.compareAndSet(conn, null);
    }

    interface ChatProvider {
        String chatStream(
                AiCfg cfg,
                String key,
                String systemPrompt,
                String userText,
                int maxTokens,
                boolean jsonMode,
                StreamCallback cb,
                String reqId
        ) throws ProviderException, IOException;

        String chatMessagesStream(
                AiCfg cfg,
                String key,
                String systemPrompt,
                JSONArray messages,
                int maxTokens,
                boolean jsonMode,
                Boolean deepThinkOverride,
                StreamCallback cb,
                String reqId,
                AtomicBoolean cancelFlag
        ) throws ProviderException, IOException;

        List<ModelItem> listModels(AiCfg cfg, String key) throws ProviderException, IOException;
    }

    private final File aiDir;
    private final File chatDir;
    private final File logRootDir;
    private final File keyFile;
    private final File cfgFile;
    private final File ledgerFile;
    private final File seenFile;
    private final File historyFile;
    private final File lastFailFile;
    private final Object aiLock = new Object();
    private final Object chatLock = new Object();
    private volatile AtomicBoolean activeChatCancel = null;

    private final ChatProvider openAiProvider = new OpenAiCompatProvider();
    private final ChatProvider anthropicProvider = new AnthropicProvider();

    public WriterAiService(File appFilesDir, File logRootDir) {
        this.aiDir = new File(appFilesDir, "ai");
        this.chatDir = new File(appFilesDir, "chat");
        this.logRootDir = logRootDir;
        this.keyFile = new File(aiDir, "key.txt");
        this.cfgFile = new File(aiDir, "cfg.json");
        this.ledgerFile = new File(aiDir, "ledger.jsonl");
        this.seenFile = new File(aiDir, "seen.json");
        this.historyFile = new File(aiDir, "history.json");
        this.lastFailFile = new File(aiDir, "last-fail.json");
        ensureDirs();
    }

    private void ensureDirs() {
        try {
            AtomicFileOps.ensureDir(aiDir);
            restrictOwnerOnly(aiDir, true);
            AtomicFileOps.ensureDir(chatDir);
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
            if (!isDir) f.setExecutable(false, false);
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

    private static String presetProtocolFor(String provider) {
        return "anthropic".equals(provider) ? "anthropic" : "openai";
    }

    static List<ModelItem> fallbackModelsFor(String provider) {
        List<ModelItem> list = new ArrayList<>();
        String[] ids;
        if ("deepseek".equals(provider)) {
            ids = new String[]{"deepseek-flash", "deepseek-v4-pro"};
        } else if ("openai".equals(provider)) {
            ids = new String[]{"gpt-4.1", "gpt-4.1-mini", "gpt-4o", "o4-mini"};
        } else if ("anthropic".equals(provider)) {
            ids = new String[]{"claude-sonnet-5", "claude-opus-5", "claude-haiku-4-5"};
        } else if ("bailian".equals(provider)) {
            ids = new String[]{"qwen-max", "qwen-plus", "qwen-turbo", "qwen3-coder-plus"};
        } else {
            ids = new String[0];
        }
        for (String id : ids) list.add(new ModelItem(id, id));
        return list;
    }

    private static String inferProvider(String explicitProvider, String baseUrl) {
        String normUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        if ("https://api.deepseek.com".equals(normUrl)) return "deepseek";
        if ("https://api.openai.com/v1".equals(normUrl)) return "openai";
        if ("https://api.anthropic.com".equals(normUrl)) return "anthropic";
        if ("https://dashscope.aliyuncs.com/compatible-mode/v1".equals(normUrl)) return "bailian";
        if ("anthropic".equals(explicitProvider) && !normUrl.isEmpty()) return "anthropic";
        if ("custom".equals(explicitProvider)) return "custom";
        if (!normUrl.isEmpty()) return "custom";
        return explicitProvider == null || explicitProvider.isEmpty() ? DEFAULT_PROVIDER : explicitProvider;
    }

    private String readKey() {
        synchronized (aiLock) {
            if (!keyFile.exists() || !keyFile.isFile()) return "";
            try {
                String raw = new String(AtomicFileOps.readAllBytes(keyFile), StandardCharsets.UTF_8);
                return AtomicFileOps.stripUtf8Bom(raw).replace("\r", "").replace("\n", "").trim();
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
                def.put("provider", DEFAULT_PROVIDER);
                def.put("protocol", "openai");
                def.put("baseUrl", DEFAULT_BASE_URL);
                def.put("model", DEFAULT_MODEL);
                def.put("timeoutSec", DEFAULT_TIMEOUT_SEC);
                def.put("maxIssues", DEFAULT_MAX_ISSUES);
                def.put("multiRound", false);
                def.put("inPricePer1k", 0.001d);
                def.put("outPricePer1k", 0.002d);
            } catch (JSONException ignored) {
            }
            if (!cfgFile.exists() || !cfgFile.isFile()) return def;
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
                String p = inferProvider(saved.optString("provider", ""), def.optString("baseUrl", ""));
                def.put("provider", p);
                String proto = saved.optString("protocol", "");
                if (!"anthropic".equals(proto) && !"openai".equals(proto)) proto = presetProtocolFor(p);
                def.put("protocol", proto);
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

    private AiCfg toAiCfg(JSONObject cfg, JSONObject overridePayload) {
        AiCfg out = new AiCfg();
        String baseUrl = cfg.optString("baseUrl", DEFAULT_BASE_URL).trim();
        String provider = cfg.optString("provider", DEFAULT_PROVIDER);
        String protocol = cfg.optString("protocol", presetProtocolFor(provider));
        String model = cfg.optString("model", DEFAULT_MODEL).trim();
        if (overridePayload != null) {
            if (overridePayload.has("baseUrl")) {
                baseUrl = overridePayload.optString("baseUrl", "").trim().replaceAll("/+$", "");
            }
            if (overridePayload.has("provider")) {
                provider = overridePayload.optString("provider", provider);
            }
            if (overridePayload.has("protocol")) {
                protocol = overridePayload.optString("protocol", protocol);
            } else {
                protocol = presetProtocolFor(provider);
            }
            if (overridePayload.has("model")) {
                String m = overridePayload.optString("model", "").trim();
                if (!m.isEmpty()) model = m;
            }
        }
        provider = inferProvider(provider, baseUrl);
        if (!"anthropic".equals(protocol) && !"openai".equals(protocol)) {
            protocol = presetProtocolFor(provider);
        }
        out.provider = provider;
        out.protocol = protocol;
        out.baseUrl = baseUrl;
        out.model = model;
        out.timeoutSec = Math.max(15, Math.min(300, cfg.optInt("timeoutSec", DEFAULT_TIMEOUT_SEC)));
        out.maxIssues = Math.max(1, Math.min(50, cfg.optInt("maxIssues", DEFAULT_MAX_ISSUES)));
        out.multiRound = cfg.optBoolean("multiRound", false);
        out.inPricePer1k = cfg.optDouble("inPricePer1k", 0.001d);
        out.outPricePer1k = cfg.optDouble("outPricePer1k", 0.002d);
        return out;
    }

    /**
     * 开发者模式下由前端附带的覆盖项：提示词与各项上限。
     * 只覆盖取值，不改任何判定结构与流程；缺字段/空串/越界一律忽略，回到默认。
     */
    static AiCfg applyDevOverride(AiCfg cfg, JSONObject dev) {
        if (cfg == null || dev == null) return cfg;
        String sys = dev.optString("system", "");
        if (!sys.trim().isEmpty()) cfg.checkSystem = sys;
        String tpl = dev.optString("userTemplate", "");
        if (!tpl.trim().isEmpty()) cfg.checkUserTpl = tpl;
        String extra = dev.optString("extra", "");
        if (!extra.trim().isEmpty()) cfg.checkExtra = extra;
        String chatSys = dev.optString("chatSystem", "");
        if (!chatSys.trim().isEmpty()) cfg.chatSystem = chatSys;
        int mt = dev.optInt("maxTokens", 0);
        if (mt > 0) cfg.maxTokens = Math.max(100, Math.min(8000, mt));
        if (dev.has("temperature") && !dev.isNull("temperature")) {
            double t = dev.optDouble("temperature", DEFAULT_TEMPERATURE);
            if (!Double.isNaN(t)) cfg.temperature = Math.max(0d, Math.min(2d, t));
        }
        int mi = dev.optInt("maxIssues", 0);
        if (mi > 0) cfg.maxIssues = Math.max(1, Math.min(100, mi));
        int ct = dev.optInt("connectTimeoutSec", 0);
        if (ct > 0) cfg.connectTimeoutMs = Math.max(5, Math.min(60, ct)) * 1000;
        int rt = dev.optInt("readTimeoutSec", 0);
        if (rt > 0) cfg.readTimeoutMs = Math.max(10, Math.min(300, rt)) * 1000;
        int rc = dev.optInt("readChapterMaxChars", 0);
        if (rc > 0) cfg.readChapterMaxChars = Math.max(500, Math.min(30000, rc));
        return cfg;
    }

    private static int readTimeoutMs(AiCfg cfg) {
        return cfg.readTimeoutMs > 0 ? cfg.readTimeoutMs : cfg.timeoutSec * 1000;
    }

    private ChatProvider providerFor(AiCfg cfg) {
        return "anthropic".equals(cfg.protocol) ? anthropicProvider : openAiProvider;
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
                out.put("provider", cfg.optString("provider", DEFAULT_PROVIDER));
                out.put("protocol", cfg.optString("protocol", "openai"));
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
                        cfg.put("baseUrl", u);
                    }
                    String reqProvider = payload.optString("provider", cfg.optString("provider", DEFAULT_PROVIDER));
                    String resolvedProvider = inferProvider(reqProvider, cfg.optString("baseUrl", ""));
                    cfg.put("provider", resolvedProvider);
                    if (payload.has("protocol")) {
                        String pr = payload.optString("protocol", "openai");
                        cfg.put("protocol", "anthropic".equals(pr) ? "anthropic" : "openai");
                    } else {
                        cfg.put("protocol", presetProtocolFor(resolvedProvider));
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

    /** 模型发现（失败不崩，自动回填厂商内置常用模型清单）。 */
    public JSONObject aiListModels(JSONObject payload) {
        AiCfg cfg = toAiCfg(readCfgObject(), payload);
        String key = (payload != null && payload.has("key") && !payload.optString("key", "").trim().isEmpty())
                ? payload.optString("key", "").replace("\r", "").replace("\n", "").trim()
                : readKey();
        List<ModelItem> fallback = fallbackModelsFor(cfg.provider);

        if (key.isEmpty()) {
            return buildModelsResult(false, true, 0, fallback, "未配置 key，已使用内置清单");
        }
        if (cfg.baseUrl.isEmpty()) {
            return buildModelsResult(false, true, 0, fallback, "接口地址为空，可手动填写模型名");
        }

        try {
            List<ModelItem> remote = providerFor(cfg).listModels(cfg, key);
            if (remote == null || remote.isEmpty()) {
                return buildModelsResult(false, true, 200, fallback, "模型列表为空，已使用内置清单");
            }
            return buildModelsResult(true, false, 200, remote, "已获取 " + remote.size() + " 个模型");
        } catch (ProviderException pe) {
            String msg;
            if (pe.status == 401 || pe.status == 403) {
                msg = "key 无效，或与区域不匹配";
            } else if (pe.status == 404 || pe.status == 405) {
                msg = "该服务不支持模型列表，已使用内置清单";
            } else {
                msg = "获取模型失败（HTTP " + pe.status + "），已使用内置清单";
            }
            AtomicFileOps.writeWarnLog(logRootDir, "AI_MODELS_ERR",
                    "provider=" + cfg.provider + " status=" + pe.status + " msg=" + msg);
            return buildModelsResult(false, true, pe.status, fallback, msg);
        } catch (SocketTimeoutException te) {
            AtomicFileOps.writeWarnLog(logRootDir, "AI_MODELS_TIMEOUT", "provider=" + cfg.provider);
            return buildModelsResult(false, true, 0, fallback, "网络超时，可手动填写模型名");
        } catch (IOException ioe) {
            AtomicFileOps.writeWarnLog(logRootDir, "AI_MODELS_IO", "provider=" + cfg.provider + " err=" + ioe.getMessage());
            return buildModelsResult(false, true, 0, fallback, "网络异常，可手动填写模型名");
        }
    }

    private static JSONObject buildModelsResult(
            boolean ok,
            boolean fallback,
            int status,
            List<ModelItem> list,
            String message
    ) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        for (ModelItem m : list) {
            try {
                arr.put(new JSONObject().put("id", m.id).put("name", m.name));
            } catch (JSONException ignored) {
            }
        }
        try {
            out.put("ok", ok);
            out.put("fallback", fallback);
            out.put("status", status);
            out.put("models", arr);
            out.put("count", arr.length());
            out.put("message", message);
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** 极短测试连接（"回复 OK"），按五分类返回结果并在失败时写 last-fail.json。 */
    public JSONObject aiTestConn(JSONObject payload) {
        long t0 = System.currentTimeMillis();
        AiCfg cfg = toAiCfg(readCfgObject(), payload);
        String key = (payload != null && payload.has("key") && !payload.optString("key", "").trim().isEmpty())
                ? payload.optString("key", "").replace("\r", "").replace("\n", "").trim()
                : readKey();
        if (key.isEmpty()) {
            return buildFailureResult("no-key", 0, "未配置 key，请先填写 API Key", null, false);
        }
        if (cfg.baseUrl.isEmpty()) {
            return buildFailureResult("offline", 0, "接口地址（Base URL）未填写", null, false);
        }
        if (cfg.model.isEmpty()) {
            return buildFailureResult("rejected", 400, "模型名不能为空", null, false);
        }

        try {
            String reply = providerFor(cfg).chatStream(
                    cfg, key, "你是连通性测试助手。", "回复 OK", 32, false, null, "test_conn");
            long ms = System.currentTimeMillis() - t0;
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("ms", ms);
            ok.put("reply", reply == null ? "" : reply.trim());
            ok.put("message", "连接成功（耗时 " + ms + "ms）");
            return ok;
        } catch (ProviderException pe) {
            long ms = System.currentTimeMillis() - t0;
            writeLastFail(cfg.provider, pe.status, "test_conn", ms, pe.errKind, pe.getMessage(), pe.rawBody);
            return buildFailureResult(pe.errKind, pe.status, pe.getMessage(), null, true);
        } catch (SocketTimeoutException te) {
            long ms = System.currentTimeMillis() - t0;
            String msg = "网络请求超时（offline）";
            writeLastFail(cfg.provider, 0, "test_conn", ms, "offline", msg, String.valueOf(te.getMessage()));
            return buildFailureResult("offline", 0, msg, null, true);
        } catch (IOException ioe) {
            long ms = System.currentTimeMillis() - t0;
            String msg = "网络连接异常（offline）：" + ioe.getMessage();
            writeLastFail(cfg.provider, 0, "test_conn", ms, "offline", msg, String.valueOf(ioe.getMessage()));
            return buildFailureResult("offline", 0, msg, null, true);
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            String msg = "请求异常：" + e.getMessage();
            writeLastFail(cfg.provider, 0, "test_conn", ms, "offline", msg, String.valueOf(e.getMessage()));
            return buildFailureResult("offline", 0, msg, null, true);
        }
    }

    /** 发起一次查病句请求（OpenAI 兼容 / Anthropic 双协议流式，失败留痕 last-fail.json + 记账）。 */
    public JSONObject aiCheck(JSONObject payload, StreamCallback callback) {
        long t0 = System.currentTimeMillis();
        String reqId = payload != null ? payload.optString("reqId", "") : "";
        String chapterId = payload != null ? payload.optString("chapterId", "") : "";
        AiCfg cfg = applyDevOverride(toAiCfg(readCfgObject(), null),
                payload != null ? payload.optJSONObject("dev") : null);

        JSONArray sentences = payload != null ? payload.optJSONArray("sentences") : null;
        JSONArray seenArr = payload != null ? payload.optJSONArray("seen") : null;
        int round = payload != null ? payload.optInt("round", 1) : 1;
        String rawText = payload != null ? payload.optString("text", "") : "";

        Set<String> validKeys = new HashSet<>();
        String sysPrompt = (cfg.checkSystem == null || cfg.checkSystem.trim().isEmpty())
                ? SYSTEM_PROMPT : cfg.checkSystem;
        String userPrompt = buildUserPrompt(sentences, rawText, round, seenArr, validKeys,
                cfg.checkUserTpl, cfg.checkExtra);
        String prevSumBlock = formatPrevSummariesBlock(
                payload != null ? payload.optJSONArray("prevSummaries") : null,
                payload != null ? payload.optInt("summaryCount", DEFAULT_SUMMARY_COUNT) : DEFAULT_SUMMARY_COUNT,
                payload != null ? payload.optInt("summaryMaxChars", DEFAULT_SUMMARY_MAX_CHARS) : DEFAULT_SUMMARY_MAX_CHARS
        );
        if (!prevSumBlock.isEmpty()) {
            userPrompt = prevSumBlock + "\n\n" + userPrompt;
        }
        int promptChars = sysPrompt.length() + userPrompt.length();

        String key = readKey();
        if (key.isEmpty()) {
            AtomicFileOps.writeWarnLog(logRootDir, "AI_NO_KEY",
                    "未配置 key，已阻止网络请求 chapterId=" + chapterId + " round=" + round);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "no-key");
            return buildFailureResult("no-key", 0, "未配置 key，请先到「设置 → AI」填写 API Key", usage, false);
        }

        if (cfg.baseUrl.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildFailureResult("offline", 0, "接口地址（Base URL）未填写，请到「设置 → AI」检查", usage, false);
        }

        if (cfg.model.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "rejected");
            return buildFailureResult("rejected", 400, "未指定模型名，请先到「设置 → AI」选择或输入模型", usage, false);
        }

        String replyText = "";
        try {
            replyText = providerFor(cfg).chatStream(
                    cfg, key, sysPrompt, userPrompt, cfg.maxTokens, true, callback, reqId);
            int replyChars = replyText.length();
            long elapsedMs = System.currentTimeMillis() - t0;

            JSONArray issues = parseAndNormalizeIssues(replyText, validKeys, cfg.maxIssues);
            if (issues == null) {
                writeLastFail(cfg.provider, 200, reqId, elapsedMs, "bad-format", "模型返回格式不对", replyText);
                JSONObject usage = buildAndAppendLedger(
                        chapterId, cfg.model, promptChars, replyChars, cfg.inPricePer1k, cfg.outPricePer1k, false, "bad-format");
                return buildFailureResult("bad-format", 200, "模型返回格式不对", usage, true);
            }

            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyChars, cfg.inPricePer1k, cfg.outPricePer1k, true, null);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("issues", issues);
            ok.put("usage", usage);
            ok.put("error", JSONObject.NULL);
            return ok;
        } catch (ProviderException pe) {
            long elapsedMs = System.currentTimeMillis() - t0;
            writeLastFail(cfg.provider, pe.status, reqId, elapsedMs, pe.errKind, pe.getMessage(), pe.rawBody);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, pe.errKind);
            return buildFailureResult(pe.errKind, pe.status, pe.getMessage(), usage, true);
        } catch (SocketTimeoutException te) {
            long elapsedMs = System.currentTimeMillis() - t0;
            String msg = "网络请求超时（offline），请检查网络或调大超时秒数";
            writeLastFail(cfg.provider, 0, reqId, elapsedMs, "offline", msg, String.valueOf(te.getMessage()));
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildFailureResult("offline", 0, msg, usage, true);
        } catch (IOException ioe) {
            long elapsedMs = System.currentTimeMillis() - t0;
            String errM = ioe.getMessage() == null ? ioe.getClass().getSimpleName() : ioe.getMessage();
            String msg = "网络连接异常或域名不可达（offline）：" + errM;
            writeLastFail(cfg.provider, 0, reqId, elapsedMs, "offline", msg, errM);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildFailureResult("offline", 0, msg, usage, true);
        } catch (Exception e) {
            long elapsedMs = System.currentTimeMillis() - t0;
            AtomicFileOps.writeCrashLog(logRootDir, e);
            String errM = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            String msg = "请求异常（offline）：" + errM;
            writeLastFail(cfg.provider, 0, reqId, elapsedMs, "offline", msg, errM);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildFailureResult("offline", 0, msg, usage, true);
        }
    }

    /** v2.0.3 A1：设定一致性检查（只读分析，不改正文、不改设定）。 */
    public JSONObject aiCheckConflicts(JSONObject payload, StreamCallback callback) {
        long t0 = System.currentTimeMillis();
        String reqId = payload != null ? payload.optString("reqId", "") : "";
        String chapterId = payload != null ? payload.optString("chapterId", "") : "";
        AiCfg cfg = applyDevOverride(toAiCfg(readCfgObject(), null),
                payload != null ? payload.optJSONObject("dev") : null);

        JSONArray sentences = payload != null ? payload.optJSONArray("sentences") : null;
        String rawText = payload != null ? payload.optString("text", "") : "";
        JSONArray itemsArr = payload != null ? payload.optJSONArray("items") : null;
        JSONArray threadsArr = payload != null ? payload.optJSONArray("threads") : null;

        Set<String> validKeys = new HashSet<>();
        Set<String> validItemIds = new HashSet<>();
        int maxChars = Math.max(500, cfg.readChapterMaxChars);
        String userPrompt = buildConflictUserPrompt(
                chapterId,
                payload != null ? payload.optString("chapterTitle", "") : "",
                itemsArr,
                threadsArr,
                sentences,
                rawText,
                maxChars,
                validKeys,
                validItemIds
        );
        String prevSumBlock = formatPrevSummariesBlock(
                payload != null ? payload.optJSONArray("prevSummaries") : null,
                payload != null ? payload.optInt("summaryCount", DEFAULT_SUMMARY_COUNT) : DEFAULT_SUMMARY_COUNT,
                payload != null ? payload.optInt("summaryMaxChars", DEFAULT_SUMMARY_MAX_CHARS) : DEFAULT_SUMMARY_MAX_CHARS
        );
        if (!prevSumBlock.isEmpty()) {
            userPrompt = prevSumBlock + "\n\n" + userPrompt;
        }
        int promptChars = CONFLICT_SYSTEM_PROMPT.length() + userPrompt.length();

        String key = readKey();
        if (key.isEmpty()) {
            AtomicFileOps.writeWarnLog(logRootDir, "AI_NO_KEY",
                    "一致性检查未配置 key，已阻止网络请求 chapterId=" + chapterId);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "no-key");
            return buildConflictFailure("no-key", 0, "未配置 key，请先到「设置 → AI」填写 API Key", usage, false);
        }
        if (cfg.baseUrl.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildConflictFailure("offline", 0, "接口地址（Base URL）未填写，请到「设置 → AI」检查", usage, false);
        }
        if (cfg.model.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "rejected");
            return buildConflictFailure("rejected", 400, "未指定模型名，请先到「设置 → AI」选择或输入模型", usage, false);
        }

        String replyText = "";
        try {
            replyText = providerFor(cfg).chatStream(
                    cfg, key, CONFLICT_SYSTEM_PROMPT, userPrompt, cfg.maxTokens, true, callback, reqId);
            int replyChars = replyText.length();
            long elapsedMs = System.currentTimeMillis() - t0;

            JSONArray conflicts = parseAndNormalizeConflicts(
                    replyText, validKeys, validItemIds, chapterId, rawText, cfg.maxIssues);
            if (conflicts == null) {
                writeLastFail(cfg.provider, 200, reqId, elapsedMs, "bad-format", "模型返回格式不对", replyText);
                JSONObject usage = buildAndAppendLedger(
                        chapterId, cfg.model, promptChars, replyChars, cfg.inPricePer1k, cfg.outPricePer1k, false, "bad-format");
                return buildConflictFailure("bad-format", 200, "模型返回格式不对", usage, true);
            }

            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyChars, cfg.inPricePer1k, cfg.outPricePer1k, true, null);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("conflicts", conflicts);
            ok.put("usage", usage);
            ok.put("error", JSONObject.NULL);
            return ok;
        } catch (ProviderException pe) {
            long elapsedMs = System.currentTimeMillis() - t0;
            writeLastFail(cfg.provider, pe.status, reqId, elapsedMs, pe.errKind, pe.getMessage(), pe.rawBody);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, pe.errKind);
            return buildConflictFailure(pe.errKind, pe.status, pe.getMessage(), usage, true);
        } catch (SocketTimeoutException te) {
            long elapsedMs = System.currentTimeMillis() - t0;
            String msg = "网络请求超时（offline），请检查网络或调大超时秒数";
            writeLastFail(cfg.provider, 0, reqId, elapsedMs, "offline", msg, String.valueOf(te.getMessage()));
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildConflictFailure("offline", 0, msg, usage, true);
        } catch (IOException ioe) {
            long elapsedMs = System.currentTimeMillis() - t0;
            String errM = ioe.getMessage() == null ? ioe.getClass().getSimpleName() : ioe.getMessage();
            String msg = "网络连接异常或域名不可达（offline）：" + errM;
            writeLastFail(cfg.provider, 0, reqId, elapsedMs, "offline", msg, errM);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildConflictFailure("offline", 0, msg, usage, true);
        } catch (Exception e) {
            long elapsedMs = System.currentTimeMillis() - t0;
            AtomicFileOps.writeCrashLog(logRootDir, e);
            String errM = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            String msg = "请求异常（offline）：" + errM;
            writeLastFail(cfg.provider, 0, reqId, elapsedMs, "offline", msg, errM);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildConflictFailure("offline", 0, msg, usage, true);
        }
    }

    private static JSONObject buildConflictFailure(
            String errKind, int status, String error, JSONObject usage, boolean hasFailDetail
    ) {
        JSONObject out = buildFailureResult(errKind, status, error, usage, hasFailDetail);
        try {
            out.put("conflicts", new JSONArray());
        } catch (JSONException ignored) {
        }
        return out;
    }

    static String buildConflictUserPrompt(
            String chapterId,
            String chapterTitle,
            JSONArray itemsArr,
            JSONArray threadsArr,
            JSONArray sentences,
            String rawText,
            int maxBodyChars,
            Set<String> validKeysOut,
            Set<String> validItemIdsOut
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("【设定条目（最多 ").append(MAX_CONFLICT_ITEMS).append(" 条）】\n");
        int itemCount = 0;
        if (itemsArr != null) {
            for (int i = 0; i < itemsArr.length() && itemCount < MAX_CONFLICT_ITEMS; i++) {
                JSONObject it = itemsArr.optJSONObject(i);
                if (it == null || it.optLong("deletedAt", 0L) > 0) continue;
                String id = it.optString("id", "").trim();
                String name = it.optString("name", "").trim();
                if (name.isEmpty()) continue;
                String cat = it.optString("category", "setting").trim();
                String desc = it.optString("desc", "").replace('\n', ' ').trim();
                if (desc.length() > 160) desc = desc.substring(0, 160) + "…";
                if (!id.isEmpty()) validItemIdsOut.add(id);
                sb.append("- id=").append(id.isEmpty() ? ("item_" + i) : id)
                        .append(" | 类别=").append(cat)
                        .append(" | 名称=").append(name);
                if (!desc.isEmpty()) sb.append(" | 设定=").append(desc);
                sb.append('\n');
                itemCount++;
            }
        }
        if (itemCount == 0) sb.append("(无设定条目)\n");

        int thCount = 0;
        if (threadsArr != null && threadsArr.length() > 0) {
            sb.append("\n【伏笔（最多 ").append(MAX_CONFLICT_THREADS).append(" 条）】\n");
            for (int i = 0; i < threadsArr.length() && thCount < MAX_CONFLICT_THREADS; i++) {
                JSONObject th = threadsArr.optJSONObject(i);
                if (th == null || th.optLong("deletedAt", 0L) > 0) continue;
                String tid = th.optString("id", "").trim();
                String txt = th.optString("text", "").replace('\n', ' ').trim();
                if (txt.isEmpty()) continue;
                if (txt.length() > 120) txt = txt.substring(0, 120) + "…";
                if (!tid.isEmpty()) validItemIdsOut.add(tid);
                boolean resolved = th.optBoolean("resolved", false);
                sb.append("- id=").append(tid.isEmpty() ? ("thd_" + i) : tid)
                        .append(" | 状态=").append(resolved ? "已回收" : "未回收")
                        .append(" | 内容=").append(txt).append('\n');
                thCount++;
            }
        }

        sb.append("\n【待检查章节】chapterId=").append(chapterId == null ? "" : chapterId)
                .append(" 标题=").append(chapterTitle == null ? "" : chapterTitle).append('\n');

        int usedChars = 0;
        int cap = Math.max(500, maxBodyChars);
        if (sentences != null && sentences.length() > 0) {
            for (int i = 0; i < sentences.length(); i++) {
                JSONObject sObj = sentences.optJSONObject(i);
                if (sObj == null) continue;
                int p = sObj.optInt("p", -1);
                int s = sObj.optInt("s", -1);
                String t = sObj.optString("text", "").trim();
                if (p < 0 || s < 0 || t.isEmpty()) continue;
                if (usedChars + t.length() > cap) {
                    if (usedChars == 0) {
                        String cut = t.substring(0, Math.min(t.length(), cap));
                        validKeysOut.add(p + "-" + s);
                        sb.append(p).append('-').append(s).append('\t').append(cut).append('\n');
                    }
                    sb.append("…(正文超长，已截断)\n");
                    break;
                }
                validKeysOut.add(p + "-" + s);
                sb.append(p).append('-').append(s).append('\t').append(t).append('\n');
                usedChars += t.length();
            }
        } else if (rawText != null && !rawText.isEmpty()) {
            String[] lines = rawText.replace("\r\n", "\n").split("\n");
            int p = 0;
            for (String line : lines) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                if (usedChars + t.length() > cap) {
                    sb.append("…(正文超长，已截断)\n");
                    break;
                }
                validKeysOut.add(p + "-0");
                sb.append(p).append("-0\t").append(t).append('\n');
                usedChars += t.length();
                p++;
            }
        }
        return sb.toString().trim();
    }

    static JSONArray parseAndNormalizeConflicts(
            String replyText,
            Set<String> validKeys,
            Set<String> validItemIds,
            String defaultChapterId,
            String bodyText,
            int maxIssues
    ) {
        if (replyText == null) return null;
        String trimmed = replyText.trim();
        if (trimmed.isEmpty()) return null;

        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            if (firstNl > 0) trimmed = trimmed.substring(firstNl + 1);
            if (trimmed.endsWith("```")) trimmed = trimmed.substring(0, trimmed.length() - 3);
            trimmed = trimmed.trim();
        }

        JSONObject root;
        try {
            root = new JSONObject(trimmed);
        } catch (Exception e) {
            int l = trimmed.indexOf('{');
            int r = trimmed.lastIndexOf('}');
            if (l < 0 || r <= l) return null;
            try {
                root = new JSONObject(trimmed.substring(l, r + 1));
            } catch (Exception e2) {
                return null;
            }
        }

        JSONArray rawArr = root.optJSONArray("conflicts");
        if (rawArr == null) rawArr = root.optJSONArray("issues");
        if (rawArr == null) return null;

        int cap = Math.max(1, Math.min(50, maxIssues));
        JSONArray clean = new JSONArray();
        Set<String> dedup = new HashSet<>();
        for (int i = 0; i < rawArr.length() && clean.length() < cap; i++) {
            JSONObject it = rawArr.optJSONObject(i);
            if (it == null) continue;
            int p = it.optInt("p", -1);
            int s = it.optInt("s", -1);
            String quote = it.optString("quote", "").trim();
            if (quote.length() > 160) quote = quote.substring(0, 160);
            String posKey = p + "-" + s;
            boolean posOk = (p >= 0 && s >= 0)
                    && (validKeys == null || validKeys.isEmpty() || validKeys.contains(posKey));
            boolean quoteOk = !quote.isEmpty() && bodyText != null && bodyText.contains(quote);
            if (!posOk && !quoteOk) continue;

            String itemId = it.optString("itemId", "").trim();
            String name = it.optString("name", "").trim();
            String kind = it.optString("kind", "设定冲突").trim();
            if (kind.isEmpty()) kind = "设定冲突";
            String note = it.optString("note", it.optString("reason", "")).trim();
            if (note.isEmpty()) note = kind;
            String chId = it.optString("chapterId", defaultChapterId == null ? "" : defaultChapterId).trim();
            if (chId.isEmpty() && defaultChapterId != null) chId = defaultChapterId;

            String dk = itemId + "|" + p + "|" + s + "|" + quote;
            if (dedup.contains(dk)) continue;
            dedup.add(dk);

            JSONObject norm = new JSONObject();
            try {
                norm.put("itemId", itemId);
                norm.put("name", name.isEmpty() ? "相关设定" : name);
                norm.put("quote", quote);
                norm.put("chapterId", chId);
                norm.put("p", Math.max(0, p));
                norm.put("s", Math.max(0, s));
                norm.put("kind", kind);
                norm.put("note", note);
                clean.put(norm);
            } catch (JSONException ignored) {
            }
        }
        return clean;
    }

    /** v2.0.4 A2：把前序章节摘要按条数与总字数双上限拼成只读上下文块（超长必截断）。 */
    static String formatPrevSummariesBlock(JSONArray prevSummaries, int maxCount, int maxChars) {
        if (prevSummaries == null || prevSummaries.length() == 0) return "";
        int nCap = Math.max(1, Math.min(20, maxCount <= 0 ? DEFAULT_SUMMARY_COUNT : maxCount));
        int cCap = Math.max(100, Math.min(8000, maxChars <= 0 ? DEFAULT_SUMMARY_MAX_CHARS : maxChars));
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; i < prevSummaries.length(); i++) {
            JSONObject o = prevSummaries.optJSONObject(i);
            if (o == null) continue;
            String txt = o.optString("text", "").replace('\r', ' ').replace('\n', ' ').trim();
            if (txt.isEmpty()) continue;
            rows.add(o);
        }
        if (rows.isEmpty()) return "";
        int start = Math.max(0, rows.size() - nCap);
        StringBuilder sb = new StringBuilder();
        sb.append("【前情摘要（供上下文参考，勿当成当前章正文）】\n");
        int used = 0;
        for (int i = start; i < rows.size(); i++) {
            JSONObject o = rows.get(i);
            int seq = o.optInt("seq", 0);
            String title = o.optString("title", "").trim();
            String txt = o.optString("text", "").replace('\r', ' ').replace('\n', ' ').trim();
            String prefix = "第" + (seq > 0 ? seq : (i + 1)) + "章"
                    + (title.isEmpty() ? "" : ("《" + title + "》")) + "：";
            int remain = cCap - used;
            if (remain <= 0) break;
            if (txt.length() > remain) {
                txt = txt.substring(0, remain) + "…";
                sb.append(prefix).append(txt).append('\n');
                used = cCap;
                break;
            }
            sb.append(prefix).append(txt).append('\n');
            used += txt.length();
        }
        return sb.toString().trim();
    }

    /** v2.0.4 A2：手动生成单章摘要（只返回建议文本，由前端确认后再落盘 summaries.jsonl）。 */
    public JSONObject aiSummarize(JSONObject payload, StreamCallback callback) {
        long t0 = System.currentTimeMillis();
        String reqId = payload != null ? payload.optString("reqId", "") : "";
        String chapterId = payload != null ? payload.optString("chapterId", "") : "";
        String chapterTitle = payload != null ? payload.optString("chapterTitle", "") : "";
        String rawText = payload != null ? payload.optString("text", "") : "";
        int maxSummaryChars = payload != null ? Math.max(60, Math.min(800, payload.optInt("maxSummaryChars", 300))) : 300;
        AiCfg cfg = applyDevOverride(toAiCfg(readCfgObject(), null),
                payload != null ? payload.optJSONObject("dev") : null);

        int bodyCap = Math.max(500, cfg.readChapterMaxChars);
        String body = rawText == null ? "" : rawText.trim();
        if (body.length() > bodyCap) {
            body = body.substring(0, bodyCap) + "\n…(正文超长，已截断)";
        }
        String userPrompt = "【章节标题】" + (chapterTitle == null ? "未命名" : chapterTitle)
                + "\n【正文】\n" + body;
        int promptChars = SUMMARY_SYSTEM_PROMPT.length() + userPrompt.length();

        String key = readKey();
        if (key.isEmpty()) {
            AtomicFileOps.writeWarnLog(logRootDir, "AI_NO_KEY",
                    "生成摘要未配置 key，已阻止网络请求 chapterId=" + chapterId);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "no-key");
            JSONObject fail = buildFailureResult("no-key", 0, "未配置 key，请先到「设置 → AI」填写 API Key", usage, false);
            try { fail.put("summary", ""); } catch (JSONException ignored) {}
            return fail;
        }
        if (cfg.baseUrl.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, "接口地址（Base URL）未填写", usage, false);
            try { fail.put("summary", ""); } catch (JSONException ignored) {}
            return fail;
        }
        if (cfg.model.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "rejected");
            JSONObject fail = buildFailureResult("rejected", 400, "未指定模型名", usage, false);
            try { fail.put("summary", ""); } catch (JSONException ignored) {}
            return fail;
        }

        String replyText = "";
        try {
            replyText = providerFor(cfg).chatStream(
                    cfg, key, SUMMARY_SYSTEM_PROMPT, userPrompt, Math.min(cfg.maxTokens, 1000), false, callback, reqId);
            String clean = replyText == null ? "" : replyText.trim();
            if (clean.length() > maxSummaryChars) {
                clean = clean.substring(0, maxSummaryChars) + "…";
            }
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, true, null);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("summary", clean);
            ok.put("usage", usage);
            ok.put("error", JSONObject.NULL);
            return ok;
        } catch (ProviderException pe) {
            writeLastFail(cfg.provider, pe.status, reqId, System.currentTimeMillis() - t0, pe.errKind, pe.getMessage(), pe.rawBody);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, pe.errKind);
            JSONObject fail = buildFailureResult(pe.errKind, pe.status, pe.getMessage(), usage, true);
            try { fail.put("summary", ""); } catch (JSONException ignored) {}
            return fail;
        } catch (SocketTimeoutException te) {
            String msg = "网络请求超时（offline）";
            writeLastFail(cfg.provider, 0, reqId, System.currentTimeMillis() - t0, "offline", msg, String.valueOf(te.getMessage()));
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, msg, usage, true);
            try { fail.put("summary", ""); } catch (JSONException ignored) {}
            return fail;
        } catch (IOException ioe) {
            String msg = "网络异常（offline）：" + ioe.getMessage();
            writeLastFail(cfg.provider, 0, reqId, System.currentTimeMillis() - t0, "offline", msg, String.valueOf(ioe.getMessage()));
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, msg, usage, true);
            try { fail.put("summary", ""); } catch (JSONException ignored) {}
            return fail;
        } catch (Exception e) {
            AtomicFileOps.writeCrashLog(logRootDir, e);
            String msg = "摘要异常（offline）：" + e.getMessage();
            writeLastFail(cfg.provider, 0, reqId, System.currentTimeMillis() - t0, "offline", msg, String.valueOf(e.getMessage()));
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, msg, usage, true);
            try { fail.put("summary", ""); } catch (JSONException ignored) {}
            return fail;
        }
    }

    /** v2.0.9 B2：自选范围半自动压缩（支持章号区间 + 事件关键词/伏笔 + 可选压缩字数上限写入提示词）。 */
    public JSONObject aiCompressRange(JSONObject payload, StreamCallback callback) {
        long t0 = System.currentTimeMillis();
        String reqId = payload != null ? payload.optString("reqId", "") : "";
        int fromSeq = payload != null ? payload.optInt("fromSeq", 0) : 0;
        int toSeq = payload != null ? payload.optInt("toSeq", 0) : 0;
        int maxWords = payload != null ? Math.max(0, payload.optInt("maxWords", 0)) : 0;
        String eventsText = payload != null ? payload.optString("eventsText", "").trim() : "";
        JSONArray chsArr = payload != null ? payload.optJSONArray("chapters") : null;
        AiCfg cfg = applyDevOverride(toAiCfg(readCfgObject(), null),
                payload != null ? payload.optJSONObject("dev") : null);

        StringBuilder sysSb = new StringBuilder();
        sysSb.append("你是长篇小说剧情压缩助手。请严格依据用户给出的章节范围和指定事件/关键词，梳理脉络并合并压缩成一段清晰、连贯的剧情纪要。只写文本，不加多余客套，不改写或续写原文。");
        if (maxWords > 0) {
            sysSb.append("请务必把压缩结果控制在 ").append(maxWords).append(" 字以内。");
        }
        String sysPrompt = sysSb.toString();

        StringBuilder userSb = new StringBuilder();
        userSb.append("【选定章节范围】第 ").append(fromSeq).append(" 章 ～ 第 ").append(toSeq).append(" 章\n");
        if (!eventsText.isEmpty()) {
            userSb.append("【重点关注事件】").append(eventsText).append('\n');
        }
        if (maxWords > 0) {
            userSb.append("【压缩字数要求】压缩到 ").append(maxWords).append(" 字以内\n");
        }
        userSb.append("【范围正文】\n");
        int maxTotal = Math.max(2000, Math.min(24000, cfg.readChapterMaxChars * 2));
        if (chsArr != null) {
            for (int i = 0; i < chsArr.length(); i++) {
                JSONObject ch = chsArr.optJSONObject(i);
                if (ch == null) continue;
                int seq = ch.optInt("seq", 0);
                String title = ch.optString("title", "未命名");
                String txt = ch.optString("text", "").trim();
                int remain = maxTotal - userSb.length();
                if (remain <= 120) {
                    userSb.append("\n…(后续章节超长已截断)");
                    break;
                }
                if (txt.length() > remain - 40) txt = txt.substring(0, remain - 40) + "…";
                userSb.append("### 第").append(seq).append("章 ").append(title).append('\n').append(txt).append("\n\n");
            }
        }
        String userPrompt = userSb.toString().trim();
        int promptChars = sysPrompt.length() + userPrompt.length();

        String key = readKey();
        if (key.isEmpty()) {
            JSONObject usage = buildAndAppendLedger("range_compress", cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "no-key");
            JSONObject fail = buildFailureResult("no-key", 0, "未配置 key，请先到「设置 → AI」填写 API Key", usage, false);
            try { fail.put("compressed", ""); } catch (JSONException ignored) {}
            return fail;
        }
        if (cfg.baseUrl.isEmpty() || cfg.model.isEmpty()) {
            JSONObject usage = buildAndAppendLedger("range_compress", cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "rejected");
            JSONObject fail = buildFailureResult("rejected", 400, "接口地址或模型名未配置", usage, false);
            try { fail.put("compressed", ""); } catch (JSONException ignored) {}
            return fail;
        }
        String replyText = "";
        try {
            replyText = providerFor(cfg).chatStream(
                    cfg, key, sysPrompt, userPrompt, Math.min(cfg.maxTokens, 1500), false, callback, reqId);
            String clean = replyText == null ? "" : replyText.trim();
            JSONObject usage = buildAndAppendLedger(
                    "range_compress", cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, true, null);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("compressed", clean);
            ok.put("promptHint", maxWords > 0 ? ("压缩到 " + maxWords + " 字以内") : "");
            ok.put("usage", usage);
            ok.put("error", JSONObject.NULL);
            return ok;
        } catch (ProviderException pe) {
            writeLastFail(cfg.provider, pe.status, reqId, System.currentTimeMillis() - t0, pe.errKind, pe.getMessage(), pe.rawBody);
            JSONObject usage = buildAndAppendLedger("range_compress", cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, pe.errKind);
            JSONObject fail = buildFailureResult(pe.errKind, pe.status, pe.getMessage(), usage, true);
            try { fail.put("compressed", ""); } catch (JSONException ignored) {}
            return fail;
        } catch (Exception e) {
            String msg = "请求异常（offline）";
            writeLastFail(cfg.provider, 0, reqId, System.currentTimeMillis() - t0, "offline", msg, String.valueOf(e.getMessage()));
            JSONObject usage = buildAndAppendLedger("range_compress", cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, msg, usage, true);
            try { fail.put("compressed", ""); } catch (JSONException ignored) {}
            return fail;
        }
    }

    /** v2.0.5 A3：AI 自动抽取设定候选（只返回候选 JSON，用户确认前绝不落库）。 */
    public JSONObject aiExtractItems(JSONObject payload, StreamCallback callback) {
        long t0 = System.currentTimeMillis();
        String reqId = payload != null ? payload.optString("reqId", "") : "";
        String chapterId = payload != null ? payload.optString("chapterId", "") : "";
        String chapterTitle = payload != null ? payload.optString("chapterTitle", "") : "";
        String rawText = payload != null ? payload.optString("text", "") : "";
        JSONArray catsArr = payload != null ? payload.optJSONArray("categories") : null;
        AiCfg cfg = applyDevOverride(toAiCfg(readCfgObject(), null),
                payload != null ? payload.optJSONObject("dev") : null);

        StringBuilder catSb = new StringBuilder();
        if (catsArr != null && catsArr.length() > 0) {
            for (int i = 0; i < catsArr.length(); i++) {
                JSONObject c = catsArr.optJSONObject(i);
                if (c == null) continue;
                String cname = c.optString("name", "").trim();
                String cdesc = c.optString("desc", "").replace('\n', ' ').trim();
                if (cname.isEmpty()) continue;
                catSb.append("- ").append(cname);
                if (!cdesc.isEmpty()) catSb.append("（").append(cdesc).append("）");
                catSb.append('\n');
            }
        } else {
            catSb.append("- 人物\n- 地名\n- 物品\n- 势力\n- 设定\n");
        }
        int bodyCap = Math.max(500, cfg.readChapterMaxChars);
        String body = rawText == null ? "" : rawText.trim();
        if (body.length() > bodyCap) body = body.substring(0, bodyCap) + "\n…(正文超长，已截断)";

        String userPrompt = "【可用大类】\n" + catSb
                + "\n【章节】" + (chapterTitle == null ? "未命名" : chapterTitle)
                + "\n【正文】\n" + body;
        int promptChars = EXTRACT_SYSTEM_PROMPT.length() + userPrompt.length();

        String key = readKey();
        if (key.isEmpty()) {
            AtomicFileOps.writeWarnLog(logRootDir, "AI_NO_KEY",
                    "抽取设定未配置 key，已阻止网络请求 chapterId=" + chapterId);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "no-key");
            JSONObject fail = buildFailureResult("no-key", 0, "未配置 key，请先到「设置 → AI」填写 API Key", usage, false);
            try { fail.put("items", new JSONArray()); } catch (JSONException ignored) {}
            return fail;
        }
        if (cfg.baseUrl.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, "接口地址（Base URL）未填写", usage, false);
            try { fail.put("items", new JSONArray()); } catch (JSONException ignored) {}
            return fail;
        }
        if (cfg.model.isEmpty()) {
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "rejected");
            JSONObject fail = buildFailureResult("rejected", 400, "未指定模型名", usage, false);
            try { fail.put("items", new JSONArray()); } catch (JSONException ignored) {}
            return fail;
        }

        String replyText = "";
        try {
            replyText = providerFor(cfg).chatStream(
                    cfg, key, EXTRACT_SYSTEM_PROMPT, userPrompt, cfg.maxTokens, true, callback, reqId);
            JSONArray items = parseAndNormalizeExtractedItems(replyText, MAX_EXTRACT_ITEMS);
            if (items == null) {
                writeLastFail(cfg.provider, 200, reqId, System.currentTimeMillis() - t0, "bad-format", "模型返回格式不对", replyText);
                JSONObject usage = buildAndAppendLedger(
                        chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "bad-format");
                JSONObject fail = buildFailureResult("bad-format", 200, "模型返回格式不对", usage, true);
                try { fail.put("items", new JSONArray()); } catch (JSONException ignored) {}
                return fail;
            }
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, true, null);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("items", items);
            ok.put("usage", usage);
            ok.put("error", JSONObject.NULL);
            return ok;
        } catch (ProviderException pe) {
            writeLastFail(cfg.provider, pe.status, reqId, System.currentTimeMillis() - t0, pe.errKind, pe.getMessage(), pe.rawBody);
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, pe.errKind);
            JSONObject fail = buildFailureResult(pe.errKind, pe.status, pe.getMessage(), usage, true);
            try { fail.put("items", new JSONArray()); } catch (JSONException ignored) {}
            return fail;
        } catch (SocketTimeoutException te) {
            String msg = "网络请求超时（offline）";
            writeLastFail(cfg.provider, 0, reqId, System.currentTimeMillis() - t0, "offline", msg, String.valueOf(te.getMessage()));
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, msg, usage, true);
            try { fail.put("items", new JSONArray()); } catch (JSONException ignored) {}
            return fail;
        } catch (IOException ioe) {
            String msg = "网络异常（offline）：" + ioe.getMessage();
            writeLastFail(cfg.provider, 0, reqId, System.currentTimeMillis() - t0, "offline", msg, String.valueOf(ioe.getMessage()));
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, msg, usage, true);
            try { fail.put("items", new JSONArray()); } catch (JSONException ignored) {}
            return fail;
        } catch (Exception e) {
            AtomicFileOps.writeCrashLog(logRootDir, e);
            String msg = "抽取异常（offline）：" + e.getMessage();
            writeLastFail(cfg.provider, 0, reqId, System.currentTimeMillis() - t0, "offline", msg, String.valueOf(e.getMessage()));
            JSONObject usage = buildAndAppendLedger(
                    chapterId, cfg.model, promptChars, replyText.length(), cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            JSONObject fail = buildFailureResult("offline", 0, msg, usage, true);
            try { fail.put("items", new JSONArray()); } catch (JSONException ignored) {}
            return fail;
        }
    }

    /** 解析 AI 抽取的设定条目（兼容顶层数组或 {"items":[...]} 对象）。 */
    static JSONArray parseAndNormalizeExtractedItems(String replyText, int maxItems) {
        if (replyText == null) return null;
        String trimmed = replyText.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            if (firstNl > 0) trimmed = trimmed.substring(firstNl + 1);
            if (trimmed.endsWith("```")) trimmed = trimmed.substring(0, trimmed.length() - 3);
            trimmed = trimmed.trim();
        }
        JSONArray rawArr = null;
        if (trimmed.startsWith("[")) {
            try { rawArr = new JSONArray(trimmed); } catch (Exception ignored) {}
        }
        if (rawArr == null) {
            try {
                JSONObject obj = new JSONObject(trimmed);
                rawArr = obj.optJSONArray("items");
            } catch (Exception e) {
                int lObj = trimmed.indexOf('{');
                int rObj = trimmed.lastIndexOf('}');
                if (lObj >= 0 && rObj > lObj) {
                    try {
                        JSONObject obj = new JSONObject(trimmed.substring(lObj, rObj + 1));
                        rawArr = obj.optJSONArray("items");
                    } catch (Exception ignored) {}
                }
                if (rawArr == null) {
                    int lArr = trimmed.indexOf('[');
                    int rArr = trimmed.lastIndexOf(']');
                    if (lArr >= 0 && rArr > lArr) {
                        try { rawArr = new JSONArray(trimmed.substring(lArr, rArr + 1)); } catch (Exception ignored) {}
                    }
                }
            }
        }
        if (rawArr == null) return null;

        int cap = Math.max(1, Math.min(50, maxItems));
        JSONArray clean = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < rawArr.length() && clean.length() < cap; i++) {
            JSONObject it = rawArr.optJSONObject(i);
            if (it == null) continue;
            String name = it.optString("name", "").trim();
            if (name.isEmpty()) continue;
            String category = it.optString("category", "设定").trim();
            if (category.isEmpty()) category = "设定";
            String desc = it.optString("desc", "").trim();
            String quote = it.optString("quote", "").trim();
            if (desc.length() > 300) desc = desc.substring(0, 300) + "…";
            if (quote.length() > 120) quote = quote.substring(0, 120) + "…";
            String key = category.toLowerCase(Locale.ROOT) + "|" + name.toLowerCase(Locale.ROOT);
            if (seen.contains(key)) continue;
            seen.add(key);
            JSONObject row = new JSONObject();
            try {
                row.put("category", category);
                row.put("name", name);
                row.put("desc", desc);
                row.put("quote", quote);
                clean.put(row);
            } catch (JSONException ignored) {}
        }
        return clean;
    }

    private void writeLastFail(
            String provider,
            int status,
            String reqId,
            long ms,
            String errKind,
            String errorMsg,
            String rawHead
    ) {
        String safeRaw = rawHead == null ? "" : rawHead;
        if (safeRaw.length() > 8192) {
            safeRaw = safeRaw.substring(0, 8192);
        }
        String raw200 = safeRaw.replace('\r', ' ').replace('\n', ' ');
        if (raw200.length() > 200) {
            raw200 = raw200.substring(0, 200);
        }
        AtomicFileOps.writeWarnLog(logRootDir, "AI_FAIL",
                provider + " | HTTP " + status + " | " + ms + "ms | " + errKind + " | " + raw200);

        synchronized (aiLock) {
            try {
                ensureDirs();
                JSONObject obj = new JSONObject();
                obj.put("at", System.currentTimeMillis());
                obj.put("provider", provider == null ? "" : provider);
                obj.put("status", status);
                obj.put("reqId", reqId == null ? "" : reqId);
                obj.put("ms", ms);
                obj.put("errKind", errKind == null ? "" : errKind);
                obj.put("error", errorMsg == null ? "" : errorMsg);
                obj.put("rawHead", safeRaw);
                AtomicFileOps.atomicWriteUtf8(lastFailFile, obj.toString());
            } catch (Exception e) {
                AtomicFileOps.writeCrashLog(logRootDir, e);
            }
        }
    }

    public JSONObject aiGetLastFail() {
        synchronized (aiLock) {
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true);
                if (!lastFailFile.exists() || !lastFailFile.isFile()) {
                    out.put("fail", JSONObject.NULL);
                    return out;
                }
                String raw = new String(AtomicFileOps.readAllBytes(lastFailFile), StandardCharsets.UTF_8);
                out.put("fail", new JSONObject(AtomicFileOps.stripUtf8Bom(raw)));
                return out;
            } catch (Exception e) {
                try {
                    out.put("ok", true);
                    out.put("fail", JSONObject.NULL);
                } catch (JSONException ignored) {
                }
                return out;
            }
        }
    }

    /** 3.1 OpenAI 兼容协议实现（DeepSeek / OpenAI / 阿里百炼 / 自定义）。 */
    private static final class OpenAiCompatProvider implements ChatProvider {

        @Override
        public String chatStream(
                AiCfg cfg,
                String key,
                String systemPrompt,
                String userText,
                int maxTokens,
                boolean jsonMode,
                StreamCallback cb,
                String reqId
        ) throws ProviderException, IOException {
            JSONArray msgs = new JSONArray();
            try {
                msgs.put(new JSONObject().put("role", "user").put("content", userText));
            } catch (JSONException ignored) {
            }
            return chatMessagesStream(cfg, key, systemPrompt, msgs, maxTokens, jsonMode, null, cb, reqId, null);
        }

        @Override
        public String chatMessagesStream(
                AiCfg cfg,
                String key,
                String systemPrompt,
                JSONArray messages,
                int maxTokens,
                boolean jsonMode,
                Boolean deepThinkOverride,
                StreamCallback cb,
                String reqId,
                AtomicBoolean cancelFlag
        ) throws ProviderException, IOException {
            boolean useThinkingParam = jsonMode || deepThinkOverride != null;
            try {
                return doChatStream(cfg, key, systemPrompt, messages, maxTokens, jsonMode, deepThinkOverride, useThinkingParam, cb, reqId, cancelFlag);
            } catch (ProviderException pe) {
                if (useThinkingParam && pe.status == 400 && isUnsupportedParamError(pe.rawBody)) {
                    // 兼容降级：去掉 thinking 与 response_format 再重试一次（仅一次）
                    return doChatStream(cfg, key, systemPrompt, messages, maxTokens, false, null, false, cb, reqId, cancelFlag);
                }
                throw pe;
            }
        }

        private static boolean isUnsupportedParamError(String rawBody) {
            if (rawBody == null) return false;
            String lower = rawBody.toLowerCase(Locale.US);
            return lower.contains("unknown") || lower.contains("unsupported") || lower.contains("unrecognized");
        }

        private String doChatStream(
                AiCfg cfg,
                String key,
                String systemPrompt,
                JSONArray userMessages,
                int maxTokens,
                boolean jsonMode,
                Boolean deepThinkOverride,
                boolean includeThinkingAndFormat,
                StreamCallback cb,
                String reqId,
                AtomicBoolean cancelFlag
        ) throws ProviderException, IOException {
            String endpoint = cfg.baseUrl.replaceAll("/+$", "");
            if (!endpoint.endsWith("/chat/completions")) {
                endpoint = endpoint + "/chat/completions";
            }

            HttpURLConnection conn = null;
            StringBuilder replyBuf = new StringBuilder();
            try {
                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                registerActiveConn(conn);
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(cfg.connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs(cfg));
                conn.setDoInput(true);
                conn.setDoOutput(true);
                conn.setRequestProperty("Authorization", "Bearer " + key);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("Accept", "text/event-stream");

                JSONObject body = new JSONObject();
                try {
                    body.put("model", cfg.model);
                    JSONArray msgs = new JSONArray();
                    if (systemPrompt != null && !systemPrompt.isEmpty()) {
                        msgs.put(new JSONObject().put("role", "system").put("content", systemPrompt));
                    }
                    if (userMessages != null) {
                        for (int i = 0; i < userMessages.length(); i++) {
                            JSONObject m = userMessages.optJSONObject(i);
                            if (m != null) msgs.put(m);
                        }
                    }
                    body.put("messages", msgs);
                    body.put("stream", true);
                    body.put("temperature", cfg.temperature);
                    body.put("max_tokens", maxTokens);
                    if (includeThinkingAndFormat) {
                        if (deepThinkOverride != null) {
                            body.put("thinking", new JSONObject().put("type", deepThinkOverride ? "enabled" : "disabled"));
                        } else if (jsonMode) {
                            body.put("thinking", new JSONObject().put("type", "disabled"));
                        }
                        if (jsonMode) {
                            body.put("response_format", new JSONObject().put("type", "json_object"));
                        }
                    }
                } catch (JSONException ignored) {
                }

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }

                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    String errBody = readStreamLimited(conn.getErrorStream(), 16384);
                    FailureInfo fi = classifyHttpFailure(status, errBody);
                    throw new ProviderException(status, fi.errKind, fi.message, errBody);
                }

                StringBuilder nonSseBuf = new StringBuilder();
                boolean sawSsePrefix = false;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (cancelFlag != null && cancelFlag.get()) break;
                        String trimmed = line.trim();
                        if (trimmed.isEmpty() || trimmed.startsWith(":")) continue;
                        if (trimmed.startsWith("data:")) {
                            sawSsePrefix = true;
                            String data = trimmed.substring(5).trim();
                            if ("[DONE]".equals(data)) break;
                            if (data.isEmpty()) continue;
                            JSONObject ev;
                            try {
                                ev = new JSONObject(data);
                            } catch (JSONException je) {
                                continue;
                            }
                            if (ev.has("error") && !ev.isNull("error")) {
                                String errText = ev.opt("error").toString();
                                FailureInfo fi = classifyHttpFailure(400, errText);
                                throw new ProviderException(400, fi.errKind, fi.message, data);
                            }
                            JSONArray choices = ev.optJSONArray("choices");
                            if (choices != null && choices.length() > 0) {
                                JSONObject ch0 = choices.optJSONObject(0);
                                if (ch0 != null) {
                                    if ("content_filter".equals(ch0.optString("finish_reason", ""))) {
                                        throw new ProviderException(400, "rejected",
                                                "内容触发安全审核拒绝（finish_reason=content_filter）", data);
                                    }
                                    JSONObject deltaObj = ch0.optJSONObject("delta");
                                    if (deltaObj != null && deltaObj.has("content") && !deltaObj.isNull("content")) {
                                        String piece = deltaObj.optString("content", "");
                                        if (!piece.isEmpty()) {
                                            replyBuf.append(piece);
                                            if (cb != null) cb.onChunk(reqId, piece);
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
                            throw new ProviderException(400, fi.errKind, fi.message, whole);
                        }
                        JSONArray choices = obj.optJSONArray("choices");
                        if (choices != null && choices.length() > 0) {
                            JSONObject ch0 = choices.optJSONObject(0);
                            if (ch0 != null && "content_filter".equals(ch0.optString("finish_reason", ""))) {
                                throw new ProviderException(400, "rejected",
                                        "内容触发安全审核拒绝（content_filter）", whole);
                            }
                            JSONObject msg = ch0 != null ? ch0.optJSONObject("message") : null;
                            String content = msg != null ? msg.optString("content", "") : "";
                            if (!content.isEmpty()) {
                                replyBuf.append(content);
                                if (cb != null) cb.onChunk(reqId, content);
                            }
                        }
                    } catch (ProviderException pe) {
                        throw pe;
                    } catch (JSONException je) {
                        throw new ProviderException(200, "bad-format", "模型返回非 JSON 格式内容", whole);
                    } catch (Exception e) {
                        throw new ProviderException(200, "bad-format", "解析模型响应失败：" + e.getMessage(), whole);
                    }
                }
                return replyBuf.toString();
            } finally {
                clearActiveConn(conn);
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }

        @Override
        public List<ModelItem> listModels(AiCfg cfg, String key) throws ProviderException, IOException {
            String endpoint = cfg.baseUrl.replaceAll("/+$", "");
            if (!endpoint.endsWith("/models")) {
                endpoint = endpoint + "/models";
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(MODELS_TIMEOUT_MS);
                conn.setReadTimeout(MODELS_TIMEOUT_MS);
                conn.setRequestProperty("Authorization", "Bearer " + key);
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    String errBody = readStreamLimited(conn.getErrorStream(), 8192);
                    FailureInfo fi = classifyHttpFailure(status, errBody);
                    throw new ProviderException(status, fi.errKind, fi.message, errBody);
                }
                String raw = readStreamLimited(conn.getInputStream(), 256 * 1024);
                JSONObject obj = new JSONObject(raw);
                JSONArray data = obj.optJSONArray("data");
                List<ModelItem> out = new ArrayList<>();
                if (data != null) {
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject item = data.optJSONObject(i);
                        if (item == null) continue;
                        String id = item.optString("id", "").trim();
                        if (!id.isEmpty()) out.add(new ModelItem(id, id));
                    }
                }
                return out;
            } catch (ProviderException pe) {
                throw pe;
            } catch (JSONException je) {
                throw new ProviderException(200, "bad-format", "模型列表返回非 JSON", je.getMessage());
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    /** 3.2 Anthropic Claude 协议实现（POST /v1/messages + GET /v1/models 分页）。 */
    private static final class AnthropicProvider implements ChatProvider {

        private static String baseWithoutV1(String baseUrl) {
            String u = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
            if (u.endsWith("/v1")) return u.substring(0, u.length() - 3);
            return u;
        }

        @Override
        public String chatStream(
                AiCfg cfg,
                String key,
                String systemPrompt,
                String userText,
                int maxTokens,
                boolean jsonMode,
                StreamCallback cb,
                String reqId
        ) throws ProviderException, IOException {
            JSONArray msgs = new JSONArray();
            try {
                msgs.put(new JSONObject().put("role", "user").put("content", userText));
            } catch (JSONException ignored) {
            }
            return chatMessagesStream(cfg, key, systemPrompt, msgs, maxTokens, jsonMode, null, cb, reqId, null);
        }

        @Override
        public String chatMessagesStream(
                AiCfg cfg,
                String key,
                String systemPrompt,
                JSONArray userMessages,
                int maxTokens,
                boolean jsonMode,
                Boolean deepThinkOverride,
                StreamCallback cb,
                String reqId,
                AtomicBoolean cancelFlag
        ) throws ProviderException, IOException {
            String endpoint = baseWithoutV1(cfg.baseUrl) + "/v1/messages";
            HttpURLConnection conn = null;
            StringBuilder replyBuf = new StringBuilder();
            try {
                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                registerActiveConn(conn);
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(cfg.connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs(cfg));
                conn.setDoInput(true);
                conn.setDoOutput(true);
                // Anthropic 官方只认 x-api-key；Authorization: Bearer 兼容部分代理/中转，两个都发
                conn.setRequestProperty("x-api-key", key);
                conn.setRequestProperty("Authorization", "Bearer " + key);
                conn.setRequestProperty("anthropic-version", ANTHROPIC_VERSION);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("Accept", "text/event-stream");

                JSONObject body = new JSONObject();
                try {
                    body.put("model", cfg.model);
                    body.put("max_tokens", maxTokens);
                    if (systemPrompt != null && !systemPrompt.isEmpty()) {
                        body.put("system", systemPrompt);
                    }
                    JSONArray msgs = new JSONArray();
                    if (userMessages != null) {
                        for (int i = 0; i < userMessages.length(); i++) {
                            JSONObject m = userMessages.optJSONObject(i);
                            if (m != null) msgs.put(m);
                        }
                    }
                    body.put("messages", msgs);
                    body.put("stream", true);
                    if (Boolean.TRUE.equals(deepThinkOverride)) {
                        int budget = Math.min(2048, Math.max(1024, maxTokens / 2));
                        body.put("thinking", new JSONObject().put("type", "enabled").put("budget_tokens", budget));
                    } else {
                        if (Boolean.FALSE.equals(deepThinkOverride)) {
                            body.put("thinking", new JSONObject().put("type", "disabled"));
                        }
                        body.put("temperature", cfg.temperature);
                    }
                } catch (JSONException ignored) {
                }

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }

                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    String errBody = readStreamLimited(conn.getErrorStream(), 16384);
                    FailureInfo fi = classifyHttpFailure(status, errBody);
                    throw new ProviderException(status, fi.errKind, fi.message, errBody);
                }

                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (cancelFlag != null && cancelFlag.get()) break;
                        String trimmed = line.trim();
                        if (trimmed.isEmpty() || trimmed.startsWith(":") || trimmed.startsWith("event:")) {
                            continue;
                        }
                        if (!trimmed.startsWith("data:")) continue;
                        String data = trimmed.substring(5).trim();
                        if (data.isEmpty()) continue;
                        JSONObject ev;
                        try {
                            ev = new JSONObject(data);
                        } catch (JSONException je) {
                            continue;
                        }
                        String type = ev.optString("type", "");
                        if ("message_stop".equals(type)) {
                            break;
                        }
                        if ("content_block_delta".equals(type)) {
                            JSONObject delta = ev.optJSONObject("delta");
                            if (delta != null && "text_delta".equals(delta.optString("type", ""))) {
                                String piece = delta.optString("text", "");
                                if (!piece.isEmpty()) {
                                    replyBuf.append(piece);
                                    if (cb != null) cb.onChunk(reqId, piece);
                                }
                            }
                            continue;
                        }
                        if ("error".equals(type)) {
                            JSONObject errObj = ev.optJSONObject("error");
                            String errType = errObj != null ? errObj.optString("type", "") : "";
                            String errMsg = errObj != null ? errObj.optString("message", data) : data;
                            FailureInfo fi = classifyAnthropicStreamError(errType, errMsg);
                            int errStatus = "no-key".equals(fi.errKind) ? 401
                                    : ("rate-limit".equals(fi.errKind) ? 429
                                    : ("rejected".equals(fi.errKind) || "insufficient".equals(fi.errKind) ? 400 : 500));
                            throw new ProviderException(errStatus, fi.errKind, fi.message, data);
                        }
                        // message_start / content_block_start / content_block_stop / message_delta / ping -> 忽略继续读
                    }
                }
                return replyBuf.toString();
            } finally {
                clearActiveConn(conn);
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }

        private static FailureInfo classifyAnthropicStreamError(String errType, String errMsg) {
            if ("overloaded_error".equals(errType) || "rate_limit_error".equals(errType)) {
                return new FailureInfo("rate-limit", "Anthropic 限流或过载（" + errType + "），请稍后重试");
            }
            if ("authentication_error".equals(errType) || "permission_error".equals(errType)) {
                return new FailureInfo("no-key", "Anthropic 鉴权或权限失败（" + errType + "），请检查 API Key");
            }
            if ("invalid_request_error".equals(errType)) {
                String lower = errMsg == null ? "" : errMsg.toLowerCase(Locale.US);
                if (lower.contains("credit") || lower.contains("balance") || lower.contains("billing") || lower.contains("quota")) {
                    return new FailureInfo("insufficient", "Anthropic 余额或配额不足：" + errMsg);
                }
                return new FailureInfo("rejected", "Anthropic 请求被拒绝：" + errMsg);
            }
            return new FailureInfo("offline", "Anthropic 流式中断（" + errType + "）：" + errMsg);
        }

        @Override
        public List<ModelItem> listModels(AiCfg cfg, String key) throws ProviderException, IOException {
            List<ModelItem> out = new ArrayList<>();
            String base = baseWithoutV1(cfg.baseUrl) + "/v1/models?limit=100";
            String afterId = null;
            for (int page = 0; page < 5 && out.size() < 200; page++) {
                String endpoint = afterId == null
                        ? base
                        : base + "&after_id=" + URLEncoder.encode(afterId, "UTF-8");
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(endpoint).openConnection();
                    conn.setRequestMethod("GET");
                    conn.setConnectTimeout(MODELS_TIMEOUT_MS);
                    conn.setReadTimeout(MODELS_TIMEOUT_MS);
                    // 与 chatMessagesStream 保持一致：x-api-key 给官方，Bearer 给代理
                    conn.setRequestProperty("x-api-key", key);
                    conn.setRequestProperty("Authorization", "Bearer " + key);
                    conn.setRequestProperty("anthropic-version", ANTHROPIC_VERSION);
                    int status = conn.getResponseCode();
                    if (status < 200 || status >= 300) {
                        String errBody = readStreamLimited(conn.getErrorStream(), 8192);
                        FailureInfo fi = classifyHttpFailure(status, errBody);
                        throw new ProviderException(status, fi.errKind, fi.message, errBody);
                    }
                    String raw = readStreamLimited(conn.getInputStream(), 256 * 1024);
                    JSONObject obj = new JSONObject(raw);
                    JSONArray data = obj.optJSONArray("data");
                    if (data != null) {
                        for (int i = 0; i < data.length() && out.size() < 200; i++) {
                            JSONObject item = data.optJSONObject(i);
                            if (item == null) continue;
                            String id = item.optString("id", "").trim();
                            String disp = item.optString("display_name", "").trim();
                            if (!id.isEmpty()) {
                                String label = (!disp.isEmpty() && !disp.equals(id)) ? (disp + " (" + id + ")") : id;
                                out.add(new ModelItem(id, label));
                            }
                        }
                    }
                    boolean hasMore = obj.optBoolean("has_more", false);
                    String lastId = obj.optString("last_id", "").trim();
                    if (!hasMore || lastId.isEmpty()) break;
                    afterId = lastId;
                } catch (ProviderException pe) {
                    throw pe;
                } catch (JSONException je) {
                    throw new ProviderException(200, "bad-format", "Anthropic 模型列表返回非 JSON", je.getMessage());
                } finally {
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Throwable ignored) {}
                    }
                }
            }
            return out;
        }
    }

    private static String buildUserPrompt(
            JSONArray sentences,
            String rawText,
            int round,
            JSONArray seenArr,
            Set<String> validKeysOut,
            String lineTpl,
            String extraHint
    ) {
        String tpl = (lineTpl == null || lineTpl.trim().isEmpty()) ? DEFAULT_CHECK_USER_TEMPLATE : lineTpl;
        String hint = (extraHint == null || extraHint.trim().isEmpty()) ? DEFAULT_CHECK_EXTRA : extraHint;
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
                sb.append(renderLine(tpl, p, s, t, "")).append('\n');
            }
        } else if (rawText != null && !rawText.isEmpty()) {
            String[] lines = rawText.replace("\r\n", "\n").split("\n");
            int p = 0;
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                validKeysOut.add(p + "-0");
                sb.append(renderLine(tpl, p, 0, trimmed, "")).append('\n');
                p++;
            }
        }

        if (round > 1 && seenArr != null && seenArr.length() > 0) {
            sb.append('\n').append(hint).append('\n');
            for (int i = 0; i < seenArr.length(); i++) {
                JSONObject si = seenArr.optJSONObject(i);
                if (si == null) continue;
                int p = si.optInt("p", -1);
                int s = si.optInt("s", -1);
                if (p < 0 || s < 0) continue;
                String kind = si.optString("kind", "其他");
                sb.append(renderLine(tpl, p, s, "", kind)).append('\n');
            }
        }
        return sb.toString().trim();
    }

    /** 按模板渲染一行：{p} / {s} / {text} / {kind}；模板缺 {text} 时补在最右，防止句子被吞掉。 */
    private static String renderLine(String tpl, int p, int s, String text, String kind) {
        String out = tpl
                .replace("{p}", String.valueOf(p))
                .replace("{s}", String.valueOf(s))
                .replace("{text}", text == null ? "" : text)
                .replace("{kind}", kind == null ? "" : kind);
        if (tpl.indexOf("{text}") < 0 && text != null && !text.isEmpty()) {
            out = out + '\t' + text;
        }
        return out;
    }

    /** 解析并过滤模型输出的 issues JSON；越界丢弃、同 (p,s) 仅保留第一条、超过 maxIssues 截断。 */
    static JSONArray parseAndNormalizeIssues(String replyText, Set<String> validKeys, int maxIssues) {
        if (replyText == null) return null;
        String trimmed = replyText.trim();
        if (trimmed.isEmpty()) return null;

        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            if (firstNl > 0) trimmed = trimmed.substring(firstNl + 1);
            if (trimmed.endsWith("```")) trimmed = trimmed.substring(0, trimmed.length() - 3);
            trimmed = trimmed.trim();
        }

        JSONObject root;
        try {
            root = new JSONObject(trimmed);
        } catch (Exception e) {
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
            if (validKeys != null && !validKeys.isEmpty() && !validKeys.contains(posKey)) continue;
            if (seenPos.contains(posKey)) continue;
            seenPos.add(posKey);

            String kind = it.optString("kind", "其他").trim();
            if (!VALID_KINDS.contains(kind)) kind = "其他";
            String quote = it.optString("quote", "").trim();
            if (quote.length() > 120) quote = quote.substring(0, 120);
            String scope = it.optString("scope", "").trim().toLowerCase(Locale.ROOT);
            String reason = it.optString("reason", "").trim();
            if (reason.isEmpty()) reason = kind;
            String suggest = it.optString("suggest", "").trim();

            JSONObject norm = new JSONObject();
            try {
                norm.put("p", p);
                norm.put("s", s);
                norm.put("kind", kind);
                if ("word".equals(scope) || "sentence".equals(scope)) {
                    norm.put("scope", scope);
                }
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
        // 鉴权类必须先于额度类判定：401/403 是 key 或权限问题，归 no-key，
        // 否则用户会被引导去充值（402 与 credit/quota/billing 才是余额）。
        if (httpStatus == 401 || httpStatus == 403
                || lower.contains("invalid_api_key")
                || lower.contains("incorrect api key")
                || lower.contains("authentication")
                || lower.contains("unauthorized")
                || raw.contains("鉴权")) {
            return new FailureInfo("no-key", "API Key 鉴权失败（HTTP " + httpStatus + "），请检查密钥与服务商区域");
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
                    try { fos.getFD().sync(); } catch (IOException ignored) {}
                }
                trimLedgerIfNeeded();
            } catch (Exception e) {
                AtomicFileOps.writeCrashLog(logRootDir, e);
            }
        }
        return row;
    }

    private void trimLedgerIfNeeded() {
        if (!ledgerFile.exists() || !ledgerFile.isFile()) return;
        try {
            if (ledgerFile.length() <= MAX_LEDGER_BYTES) return;
            String raw = new String(AtomicFileOps.readAllBytes(ledgerFile), StandardCharsets.UTF_8);
            String[] lines = raw.split("\n");
            List<String> valid = new ArrayList<>();
            for (String line : lines) {
                String t = line.trim();
                if (!t.isEmpty()) valid.add(t);
            }
            if (valid.size() <= MAX_LEDGER_LINES && ledgerFile.length() <= MAX_LEDGER_BYTES) return;
            int start = Math.max(0, valid.size() - KEEP_LEDGER_LINES);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < valid.size(); i++) {
                sb.append(valid.get(i)).append('\n');
            }
            AtomicFileOps.atomicWriteUtf8(ledgerFile, sb.toString());
        } catch (Exception ignored) {
        }
    }

    private static JSONObject buildFailureResult(
            String errKind,
            int status,
            String error,
            JSONObject usage,
            boolean hasFailDetail
    ) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("errKind", errKind);
            out.put("status", status);
            out.put("error", error);
            out.put("hasFailDetail", hasFailDetail);
            out.put("issues", new JSONArray());
            out.put("usage", usage == null ? new JSONObject() : usage);
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** B11：读回最近 N 条成本记账记录（倒序），并返回今日 / 本月 / 累计花费与按模型分摊统计。 */
    public JSONObject aiLedger(int limit) {
        int cap = Math.max(1, Math.min(200, limit));
        synchronized (aiLock) {
            JSONArray items = new JSONArray();
            int totalCalls = 0;
            int okCalls = 0;
            int todayCalls = 0;
            int monthCalls = 0;
            double totalCost = 0d;
            double todayCost = 0d;
            double monthCost = 0d;
            String todayYmd = AtomicFileOps.utcPlus8Ymd(System.currentTimeMillis());
            String todayYm = todayYmd.length() >= 6 ? todayYmd.substring(0, 6) : "";
            Map<String, double[]> byModel = new LinkedHashMap<>();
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
                            boolean isOk = row.optBoolean("ok", false);
                            if (isOk) okCalls++;
                            double c = Math.max(0d, row.optDouble("estCost", 0d));
                            totalCost += c;
                            long at = row.optLong("at", 0L);
                            if (at > 0) {
                                String rowYmd = AtomicFileOps.utcPlus8Ymd(at);
                                if (todayYmd.equals(rowYmd)) {
                                    todayCost += c;
                                    todayCalls++;
                                }
                                if (!todayYm.isEmpty() && rowYmd.startsWith(todayYm)) {
                                    monthCost += c;
                                    monthCalls++;
                                }
                            }
                            String model = row.optString("model", "").trim();
                            if (model.isEmpty()) model = "(未指定)";
                            double[] acc = byModel.get(model);
                            if (acc == null) {
                                acc = new double[5];
                                byModel.put(model, acc);
                            }
                            acc[0] += c;
                            acc[1] += 1d;
                            if (isOk) acc[2] += 1d;
                            acc[3] += Math.max(0d, row.optDouble("estInTok", 0d));
                            acc[4] += Math.max(0d, row.optDouble("estOutTok", 0d));
                            parsed.add(row);
                        } catch (Exception ignored) {
                        }
                    }
                    int start = Math.max(0, parsed.size() - cap);
                    for (int i = parsed.size() - 1; i >= start; i--) items.put(parsed.get(i));
                } catch (Exception e) {
                    AtomicFileOps.writeCrashLog(logRootDir, e);
                }
            }
            JSONArray byModelArr = new JSONArray();
            List<Map.Entry<String, double[]>> modelList = new ArrayList<>(byModel.entrySet());
            Collections.sort(modelList, new Comparator<Map.Entry<String, double[]>>() {
                @Override
                public int compare(Map.Entry<String, double[]> a, Map.Entry<String, double[]> b) {
                    int cmp = Double.compare(b.getValue()[0], a.getValue()[0]);
                    if (cmp != 0) return cmp;
                    return Double.compare(b.getValue()[1], a.getValue()[1]);
                }
            });
            for (Map.Entry<String, double[]> en : modelList) {
                try {
                    double[] acc = en.getValue();
                    JSONObject m = new JSONObject();
                    m.put("model", en.getKey());
                    m.put("cost", Math.round(acc[0] * 1_000_000.0d) / 1_000_000.0d);
                    m.put("calls", (int) Math.round(acc[1]));
                    m.put("okCalls", (int) Math.round(acc[2]));
                    m.put("estInTok", Math.round(acc[3]));
                    m.put("estOutTok", Math.round(acc[4]));
                    byModelArr.put(m);
                } catch (JSONException ignored) {
                }
            }
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true);
                out.put("items", items);
                out.put("totalCalls", totalCalls);
                out.put("okCalls", okCalls);
                out.put("todayCalls", todayCalls);
                out.put("monthCalls", monthCalls);
                out.put("todayYmd", todayYmd);
                out.put("monthYm", todayYm);
                out.put("todayCost", Math.round(todayCost * 1_000_000.0d) / 1_000_000.0d);
                out.put("monthCost", Math.round(monthCost * 1_000_000.0d) / 1_000_000.0d);
                out.put("totalCost", Math.round(totalCost * 1_000_000.0d) / 1_000_000.0d);
                out.put("byModel", byModelArr);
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
                        if (keyIndex.add(k)) merged.add(new JSONObject(e.toString()));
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

                List<String> nextOrder = new ArrayList<>();
                for (int i = 0; i < order.length(); i++) {
                    String id = order.optString(i, "");
                    if (!id.isEmpty() && !id.equals(chapterId)) nextOrder.add(id);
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

    // ==================== 块二 & 块三：自由对话 + 只读工具 + 会话存储 ====================

    public void cancelChat() {
        AtomicBoolean f = activeChatCancel;
        if (f != null) f.set(true);
        final HttpURLConnection conn = activeChatConn.getAndSet(null);
        if (conn != null) {
            Thread t = new Thread(() -> {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }, "writer-chat-cancel");
            t.setDaemon(true);
            t.start();
        }
    }

    private static final class ToolSafeStreamCallback implements StreamCallback {
        private final StreamCallback delegate;
        private final StringBuilder hold = new StringBuilder();
        private boolean suppressed = false;
        private boolean streaming = false;

        ToolSafeStreamCallback(StreamCallback delegate) {
            this.delegate = delegate;
        }

        @Override
        public void onChunk(String reqId, String deltaText) {
            if (delegate == null || suppressed || deltaText == null || deltaText.isEmpty()) return;
            if (streaming) {
                if (deltaText.contains("[[tool:")) {
                    suppressed = true;
                    return;
                }
                delegate.onChunk(reqId, deltaText);
                return;
            }
            hold.append(deltaText);
            String cur = hold.toString();
            String trimmed = cur.trim();
            if (trimmed.contains("[[tool:")) {
                suppressed = true;
                hold.setLength(0);
                return;
            }
            if (trimmed.startsWith("[")) {
                if (cur.length() >= 16 || cur.indexOf('\n') >= 0) {
                    streaming = true;
                    hold.setLength(0);
                    delegate.onChunk(reqId, cur);
                }
                return;
            }
            if (trimmed.length() > 0) {
                streaming = true;
                hold.setLength(0);
                delegate.onChunk(reqId, cur);
            }
        }

        void flushIfNonTool(String reqId) {
            if (delegate != null && !suppressed && !streaming && hold.length() > 0) {
                String cur = hold.toString();
                hold.setLength(0);
                if (!cur.contains("[[tool:")) {
                    delegate.onChunk(reqId, cur);
                }
            }
        }
    }

    /** 自由对话（带只读工具循环，最多 3 次工具调用；深度思考开关仅透传 thinking 参数）。 */
    private static final String EXTERNAL_SYSTEM_PROMPT =
            "你是通用写作助手（外部窗口 · 无上下文模式）。"
            + "你不掌握任何书籍、章节、设定或摘要上下文，也无权读取任何书稿。"
            + "请仅依据用户当前消息给出简洁、结构化、可直接粘贴使用的单点建议或任务书压缩件。"
            + "禁止虚构书中内容，禁止声称已读取任何章节。";

    public JSONObject aiChat(JSONObject payload, ReadOnlyLibrary lib, StreamCallback cb) {
        long t0 = System.currentTimeMillis();
        String reqId = payload != null ? payload.optString("reqId", "") : "";
        boolean deepThink = payload != null && payload.optBoolean("deepThink", false);
        boolean externalMode = payload != null && payload.optBoolean("external", false);
        AiCfg cfg = toAiCfg(readCfgObject(), null);

        cfg = applyDevOverride(cfg, payload != null ? payload.optJSONObject("dev") : null);
        String chatSystem;
        if (externalMode) {
            // v2.0.6 A4：外部窗口强制无上下文、禁用摘要与读章工具
            chatSystem = EXTERNAL_SYSTEM_PROMPT;
        } else {
            chatSystem = (cfg.chatSystem == null || cfg.chatSystem.trim().isEmpty())
                    ? CHAT_SYSTEM_PROMPT : cfg.chatSystem;
            // v2.0.4 A2：自由对话按需附上最近几章摘要（受条数与总字数上限约束）
            String prevSumBlock = formatPrevSummariesBlock(
                    payload != null ? payload.optJSONArray("prevSummaries") : null,
                    payload != null ? payload.optInt("summaryCount", DEFAULT_SUMMARY_COUNT) : DEFAULT_SUMMARY_COUNT,
                    payload != null ? payload.optInt("summaryMaxChars", DEFAULT_SUMMARY_MAX_CHARS) : DEFAULT_SUMMARY_MAX_CHARS
            );
            if (!prevSumBlock.isEmpty()) {
                chatSystem = chatSystem + "\n\n" + prevSumBlock;
            }
        }

        JSONArray inputMsgs = payload != null ? payload.optJSONArray("messages") : null;
        JSONArray convMsgs = new JSONArray();
        int promptChars = chatSystem.length();
        if (inputMsgs != null) {
            for (int i = 0; i < inputMsgs.length(); i++) {
                JSONObject m = inputMsgs.optJSONObject(i);
                if (m == null) continue;
                String role = "assistant".equals(m.optString("role", "")) ? "assistant" : "user";
                String text = m.optString("text", m.optString("content", "")).trim();
                if (text.isEmpty()) continue;
                promptChars += text.length();
                try {
                    convMsgs.put(new JSONObject().put("role", role).put("content", text));
                } catch (JSONException ignored) {
                }
            }
        }

        String key = readKey();
        if (key.isEmpty()) {
            AtomicFileOps.writeWarnLog(logRootDir, "AI_NO_KEY", "对话未配置 key，已阻止网络请求");
            JSONObject usage = buildAndAppendLedger("chat", cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "no-key");
            return buildFailureResult("no-key", 0, "未配置 key，请先到「设置 → AI」填写 API Key", usage, false);
        }
        if (cfg.baseUrl.isEmpty()) {
            JSONObject usage = buildAndAppendLedger("chat", cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildFailureResult("offline", 0, "接口地址（Base URL）未填写", usage, false);
        }
        if (cfg.model.isEmpty()) {
            JSONObject usage = buildAndAppendLedger("chat", cfg.model, promptChars, 0, cfg.inPricePer1k, cfg.outPricePer1k, false, "rejected");
            return buildFailureResult("rejected", 400, "未指定模型名，请先到「设置 → AI」填写", usage, false);
        }

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        activeChatCancel = cancelFlag;
        CHAT_CONN_SLOT.set(activeChatConn);
        JSONArray toolReads = new JSONArray();
        int totalReplyChars = 0;
        String finalReply = "";
        boolean gotFinalAnswer = false;

        int maxToolRounds = externalMode ? 1 : MAX_TOOL_ROUNDS;
        ReadOnlyLibrary effLib = externalMode ? null : lib;
        try {
            for (int toolRound = 0; toolRound < maxToolRounds; toolRound++) {
                if (cancelFlag.get()) break;
                ToolSafeStreamCallback turnCb = new ToolSafeStreamCallback(cb);
                String rawTurn = providerFor(cfg).chatMessagesStream(
                        cfg, key, chatSystem, convMsgs, cfg.maxTokens, false, deepThink, turnCb, reqId, cancelFlag);
                totalReplyChars += rawTurn.length();
                if (cancelFlag.get()) {
                    turnCb.flushIfNonTool(reqId);
                    finalReply = stripToolLines(rawTurn);
                    gotFinalAnswer = true;
                    break;
                }

                if (externalMode) {
                    turnCb.flushIfNonTool(reqId);
                    finalReply = stripToolLines(rawTurn);
                    gotFinalAnswer = true;
                    break;
                }

                Matcher m = TOOL_CALL_PATTERN.matcher(rawTurn);
                if (!m.find()) {
                    turnCb.flushIfNonTool(reqId);
                    finalReply = stripToolLines(rawTurn);
                    gotFinalAnswer = true;
                    break;
                }

                String toolName = m.group(1);
                String toolArgsJson = m.group(2) == null ? "{}" : m.group(2);
                String toolResult = executeReadOnlyTool(toolName, toolArgsJson, effLib, toolReads,
                        cfg.readChapterMaxChars);

                convMsgs.put(new JSONObject().put("role", "assistant").put("content", rawTurn));
                convMsgs.put(new JSONObject().put("role", "user").put("content",
                        "【只读工具返回 " + toolName + "】\n" + toolResult +
                        "\n请基于上述读取结果继续回答；若未找到可纠正参数再查一次，严禁修改或编造正文。"));
                promptChars += toolResult.length();
            }

            if (!gotFinalAnswer && !cancelFlag.get()) {
                finalReply = "我查了几次还没找到，你能说得更具体吗";
                if (cb != null) cb.onChunk(reqId, finalReply);
            }

            if (cancelFlag.get() && finalReply.isEmpty()) {
                finalReply = "（已停止生成）";
            }

            JSONObject usage = buildAndAppendLedger(
                    "chat", cfg.model, promptChars, totalReplyChars, cfg.inPricePer1k, cfg.outPricePer1k, true, null);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("reply", finalReply);
            ok.put("toolReads", toolReads);
            ok.put("cancelled", cancelFlag.get());
            ok.put("usage", usage);
            return ok;
        } catch (ProviderException pe) {
            long ms = System.currentTimeMillis() - t0;
            writeLastFail(cfg.provider, pe.status, reqId, ms, pe.errKind, pe.getMessage(), pe.rawBody);
            JSONObject usage = buildAndAppendLedger("chat", cfg.model, promptChars, totalReplyChars, cfg.inPricePer1k, cfg.outPricePer1k, false, pe.errKind);
            return buildFailureResult(pe.errKind, pe.status, pe.getMessage(), usage, true);
        } catch (SocketTimeoutException te) {
            long ms = System.currentTimeMillis() - t0;
            String msg = "网络请求超时（offline）";
            writeLastFail(cfg.provider, 0, reqId, ms, "offline", msg, String.valueOf(te.getMessage()));
            JSONObject usage = buildAndAppendLedger("chat", cfg.model, promptChars, totalReplyChars, cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildFailureResult("offline", 0, msg, usage, true);
        } catch (IOException ioe) {
            long ms = System.currentTimeMillis() - t0;
            String msg = "网络异常（offline）：" + ioe.getMessage();
            writeLastFail(cfg.provider, 0, reqId, ms, "offline", msg, String.valueOf(ioe.getMessage()));
            JSONObject usage = buildAndAppendLedger("chat", cfg.model, promptChars, totalReplyChars, cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildFailureResult("offline", 0, msg, usage, true);
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            AtomicFileOps.writeCrashLog(logRootDir, e);
            String msg = "对话异常（offline）：" + e.getMessage();
            writeLastFail(cfg.provider, 0, reqId, ms, "offline", msg, String.valueOf(e.getMessage()));
            JSONObject usage = buildAndAppendLedger("chat", cfg.model, promptChars, totalReplyChars, cfg.inPricePer1k, cfg.outPricePer1k, false, "offline");
            return buildFailureResult("offline", 0, msg, usage, true);
        } finally {
            CHAT_CONN_SLOT.remove();
            activeChatConn.set(null);
            if (activeChatCancel == cancelFlag) activeChatCancel = null;
        }
    }

    private static String stripToolLines(String raw) {
        if (raw == null) return "";
        return TOOL_CALL_PATTERN.matcher(raw).replaceAll("").trim();
    }

    /** 执行白名单只读工具（list_books / list_chapters / read_chapter），严禁任何写入。 */
    static String executeReadOnlyTool(
            String toolName,
            String argsJson,
            ReadOnlyLibrary lib,
            JSONArray toolReadsOut,
            int readMaxChars
    ) {
        if (lib == null) return "{\"error\":\"书库未就绪\"}";
        JSONObject args;
        try {
            args = (argsJson == null || argsJson.trim().isEmpty()) ? new JSONObject() : new JSONObject(argsJson);
        } catch (Exception e) {
            args = new JSONObject();
        }

        try {
            if ("list_books".equals(toolName)) {
                JSONArray books = lib.getActiveBooks();
                JSONArray out = new JSONArray();
                if (books != null) {
                    for (int i = 0; i < books.length(); i++) {
                        JSONObject b = books.optJSONObject(i);
                        if (b == null) continue;
                        out.put(new JSONObject()
                                .put("title", b.optString("title", "未命名"))
                                .put("chapters", b.optInt("chaptersCount", 0)));
                    }
                }
                return out.toString();
            }

            if ("list_chapters".equals(toolName)) {
                String q = args.optString("book", "").trim();
                BookMatch bm = matchBookByName(lib.getActiveBooks(), q);
                if (bm.error != null) return new JSONObject().put("error", bm.error).toString();
                int fromSeq = Math.max(1, args.optInt("from", 1));
                int count = Math.max(1, Math.min(50, args.optInt("count", 50)));
                JSONArray out = new JSONArray();
                String shardId = "";
                while (out.length() < count) {
                    JSONObject page = lib.listChapters(bm.book.optString("id", ""), shardId);
                    if (page == null || !page.optBoolean("ok", false)) break;
                    JSONArray chs = page.optJSONArray("chapters");
                    if (chs != null) {
                        for (int i = 0; i < chs.length() && out.length() < count; i++) {
                            JSONObject c = chs.optJSONObject(i);
                            if (c == null) continue;
                            int seq = c.optInt("seq", 0);
                            if (seq >= fromSeq) {
                                out.put(new JSONObject().put("seq", seq).put("title", c.optString("title", "")));
                            }
                        }
                    }
                    if (!page.optBoolean("hasMore", false)) break;
                    shardId = page.optString("nextShardId", "");
                    if (shardId.isEmpty()) break;
                }
                return out.toString();
            }

            if ("read_chapter".equals(toolName)) {
                String q = args.optString("book", "").trim();
                BookMatch bm = matchBookByName(lib.getActiveBooks(), q);
                if (bm.error != null) return new JSONObject().put("error", bm.error).toString();

                int targetSeq = args.optInt("chapter", -1);
                String targetStr = args.optString("chapter", "").trim();
                if (targetSeq <= 0 && !targetStr.isEmpty()) {
                    String digits = targetStr.replaceAll("[^0-9]", "");
                    if (!digits.isEmpty()) {
                        try { targetSeq = Integer.parseInt(digits); } catch (NumberFormatException ignored) {}
                    }
                }

                String matchedChId = null;
                String shardId = "";
                while (matchedChId == null) {
                    JSONObject page = lib.listChapters(bm.book.optString("id", ""), shardId);
                    if (page == null || !page.optBoolean("ok", false)) break;
                    JSONArray chs = page.optJSONArray("chapters");
                    if (chs != null) {
                        for (int i = 0; i < chs.length(); i++) {
                            JSONObject c = chs.optJSONObject(i);
                            if (c == null) continue;
                            if (targetSeq > 0 && c.optInt("seq", 0) == targetSeq) {
                                matchedChId = c.optString("id", "");
                                break;
                            }
                            if (!targetStr.isEmpty() && targetStr.equals(c.optString("title", "").trim())) {
                                matchedChId = c.optString("id", "");
                                break;
                            }
                        }
                    }
                    if (matchedChId != null || !page.optBoolean("hasMore", false)) break;
                    shardId = page.optString("nextShardId", "");
                    if (shardId.isEmpty()) break;
                }

                if (matchedChId == null || matchedChId.isEmpty()) {
                    return new JSONObject().put("error",
                            "在《" + bm.book.optString("title", "") + "》中未找到第 " + targetStr + " 章").toString();
                }

                JSONObject loaded = lib.loadChapter(matchedChId);
                if (loaded == null || !loaded.optBoolean("ok", false) || loaded.optJSONObject("chapter") == null) {
                    return new JSONObject().put("error", "读取章节内容失败").toString();
                }
                JSONObject ch = loaded.optJSONObject("chapter");
                String title = ch.optString("title", "未命名");
                int seq = ch.optInt("seq", targetSeq > 0 ? targetSeq : 0);
                String content = normalizeChapterText(ch.optString("content", ""));
                int words = WriterFileStore.countWords(content);
                int cap = readMaxChars > 0 ? readMaxChars : READ_CHAPTER_MAX_CHARS;
                if (content.length() > cap) {
                    int omitted = content.length() - cap;
                    content = content.substring(0, cap) + "\n（以下省略 " + omitted + " 字）";
                }

                if (toolReadsOut != null) {
                    toolReadsOut.put(new JSONObject()
                            .put("bookTitle", bm.book.optString("title", ""))
                            .put("seq", seq)
                            .put("title", title)
                            .put("words", words)
                            .put("text", content));
                }
                return new JSONObject()
                        .put("title", title)
                        .put("words", words)
                        .put("text", content)
                        .toString();
            }

            return new JSONObject().put("error", "未知工具：" + toolName + "（仅支持 list_books / list_chapters / read_chapter）").toString();
        } catch (Exception e) {
            return "{\"error\":\"工具执行异常\"}";
        }
    }

    /** D2：送 AI 前规范化章节文本（压连续空行、去行尾空白与首尾空行，保留段首全角空格缩进）。 */
    public static String normalizeChapterText(String s) {
        if (s == null || s.isEmpty()) return "";
        String t = s.replace("\r\n", "\n").replace("\r", "\n");
        t = t.replaceAll("(?m)[ \\t\\u3000]+$", "");
        t = t.replaceAll("\\n{3,}", "\n\n");
        t = t.replaceAll("^(?:[ \\t\\u3000]*\\n)+", "");
        t = t.replaceAll("[ \\t\\u3000\\n]+$", "");
        return t;
    }

    private static final class BookMatch {
        final JSONObject book;
        final String error;

        BookMatch(JSONObject book, String error) {
            this.book = book;
            this.error = error;
        }
    }

    private static BookMatch matchBookByName(JSONArray books, String query) {
        if (books == null || books.length() == 0) {
            return new BookMatch(null, "书架当前为空");
        }
        String q = query == null ? "" : query.trim().replace("《", "").replace("》", "");
        if (q.isEmpty()) {
            return new BookMatch(null, "请提供书名");
        }
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b != null && q.equals(b.optString("title", "").trim())) {
                return new BookMatch(b, null);
            }
        }
        List<JSONObject> subMatches = new ArrayList<>();
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b != null && b.optString("title", "").contains(q)) {
                subMatches.add(b);
            }
        }
        if (subMatches.size() == 1) {
            return new BookMatch(subMatches.get(0), null);
        }
        if (subMatches.size() > 1) {
            StringBuilder sb = new StringBuilder("有多本，请指定：");
            for (int i = 0; i < subMatches.size() && i < 6; i++) {
                if (i > 0) sb.append("、");
                sb.append("《").append(subMatches.get(i).optString("title", "")).append("》");
            }
            return new BookMatch(null, sb.toString());
        }
        return new BookMatch(null, "未找到书名包含「" + q + "」的书");
    }

    private File chatSessionFile(String sessionId) {
        String safe = AtomicFileOps.safeFileSegment(sessionId, "default");
        return new File(chatDir, safe + ".json");
    }

    public JSONObject chatListSessions() {
        synchronized (chatLock) {
            ensureDirs();
            List<JSONObject> list = new ArrayList<>();
            File[] files = chatDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile() || !f.getName().endsWith(".json")) continue;
                    AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(f, text -> {
                        try {
                            new JSONObject(text);
                            return true;
                        } catch (Exception e) {
                            return false;
                        }
                    });
                    if (rr.text == null) continue;
                    try {
                        JSONObject s = new JSONObject(rr.text);
                        JSONObject sum = new JSONObject();
                        sum.put("id", s.optString("id", f.getName().replace(".json", "")));
                        sum.put("title", s.optString("title", "新对话"));
                        sum.put("createdAt", s.optLong("createdAt", f.lastModified()));
                        sum.put("updatedAt", s.optLong("updatedAt", f.lastModified()));
                        JSONArray msgs = s.optJSONArray("messages");
                        sum.put("messageCount", msgs == null ? 0 : msgs.length());
                        list.add(sum);
                    } catch (Exception ignored) {
                    }
                }
            }
            Collections.sort(list, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return Long.compare(b.optLong("updatedAt", 0), a.optLong("updatedAt", 0));
                }
            });
            JSONArray arr = new JSONArray();
            for (JSONObject s : list) arr.put(s);
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true);
                out.put("sessions", arr);
            } catch (JSONException ignored) {
            }
            return out;
        }
    }

    public JSONObject chatLoadSession(String sessionId) {
        synchronized (chatLock) {
            JSONObject out = new JSONObject();
            File f = chatSessionFile(sessionId);
            AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(f, text -> {
                try {
                    new JSONObject(text);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            });
            try {
                if (rr.text == null) {
                    out.put("ok", false);
                    out.put("error", "not-found");
                } else {
                    out.put("ok", true);
                    out.put("session", new JSONObject(rr.text));
                }
            } catch (JSONException ignored) {
            }
            return out;
        }
    }

    public JSONObject chatSaveSession(JSONObject session) {
        synchronized (chatLock) {
            JSONObject out = new JSONObject();
            if (session == null) {
                try { out.put("ok", false); } catch (JSONException ignored) {}
                return out;
            }
            try {
                ensureDirs();
                String id = session.optString("id", "").trim();
                if (id.isEmpty()) id = "s_" + System.currentTimeMillis();
                long now = System.currentTimeMillis();
                JSONObject clean = new JSONObject();
                clean.put("id", id);
                clean.put("title", session.optString("title", "新对话"));
                clean.put("createdAt", session.optLong("createdAt", now));
                clean.put("updatedAt", session.optLong("updatedAt", now));
                JSONArray msgs = session.optJSONArray("messages");
                clean.put("messages", msgs != null ? msgs : new JSONArray());

                AtomicFileOps.atomicWriteUtf8(chatSessionFile(id), clean.toString());
                pruneOldChatSessions();

                out.put("ok", true);
                out.put("session", clean);
                return out;
            } catch (Exception e) {
                AtomicFileOps.writeCrashLog(logRootDir, e);
                try { out.put("ok", false); out.put("error", e.getMessage()); } catch (JSONException ignored) {}
                return out;
            }
        }
    }

    public JSONObject chatDeleteSession(String sessionId) {
        synchronized (chatLock) {
            AtomicFileOps.deleteWithBak(chatSessionFile(sessionId));
            JSONObject out = new JSONObject();
            try { out.put("ok", true); } catch (JSONException ignored) {}
            return out;
        }
    }

    private void pruneOldChatSessions() {
        JSONArray all = chatListSessions().optJSONArray("sessions");
        if (all == null || all.length() <= MAX_CHAT_SESSIONS) return;
        for (int i = MAX_CHAT_SESSIONS; i < all.length(); i++) {
            JSONObject s = all.optJSONObject(i);
            if (s != null) {
                AtomicFileOps.deleteWithBak(chatSessionFile(s.optString("id", "")));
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
