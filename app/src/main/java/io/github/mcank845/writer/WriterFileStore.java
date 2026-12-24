package io.github.mcank845.writer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 进程内分片分文件存储引擎（v1.2.6 / schemaVersion = 2）：
 * - index.json：schemaVersion=2 + books 摘要（chaptersCount/words/boxCount/draftCount/shards）+ meta
 * - meta/<bookId>/<shardId>.json：单书章元数据分片（每片 1000 章）
 * - chapters/<id>.json：单章完整正文与属性独立文件
 * - index.json.bak：原子写轮换备份；index.json.safe：结构变更/启动成功后刷新的安全副本
 * - 三重保护：读失败进只读安全模式绝不写回；索引空但 chapters/ 非空触发孤儿章重建；写索引前维护 .safe
 */
public final class WriterFileStore {

    public static final int CURRENT_SCHEMA_VERSION = 2;
    public static final long MAX_ROLLBACK_BYTES = 2L * 1024L * 1024L;
    public static final int SHARD_SIZE = 1000;
    public static final long RECYCLE_TTL_MS = 30L * 24L * 3600L * 1000L;
    /** v1.4.0 P1-2：每章最多留 10 份保存快照。 */
    public static final int SNAPSHOT_KEEP = 10;
    /** v1.4.0 P0-2 / v2.0.19 B12：单张插图落盘上限 8 MB（8,388,608 B），整库插图总上限 128 MB（134,217,728 B）。 */
    public static final long IMAGE_MAX_BYTES = 8L * 1024L * 1024L;
    public static final long IMAGE_TOTAL_MAX_BYTES = 128L * 1024L * 1024L;
    /** 插图只认这些扩展名（按实际编码挑一个，不改内容）。 */
    public static final String[] IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".webp", ".gif"};

    private final File rootDir;
    private final File indexFile;
    private final File indexBakFile;
    private final File indexSafeFile;
    private final File chaptersDir;
    private final File metaDir;
    private final File pendingFile;
    private final File rollbackFile;
    private final File snapshotsDir;
    /** v1.4.0 P0-2：插图独立目录，章节 JSON 里只有引用标记，绝不塞图片本体。 */
    private final File imagesDir;

    private JSONObject indexState;
    private boolean readonly = false;
    private String loadError = null;
    private int orphanChapters = 0;
    private boolean lastLoadRecoveredFromBak = false;
    private boolean lastLoadRecoveredFromSafe = false;
    private final Map<String, String> chapterShardCache = new HashMap<>();

    public WriterFileStore(File dataRootDir) {
        this.rootDir = dataRootDir;
        this.indexFile = new File(dataRootDir, "index.json");
        this.indexBakFile = new File(dataRootDir, "index.json.bak");
        this.indexSafeFile = new File(dataRootDir, "index.json.safe");
        this.chaptersDir = new File(dataRootDir, "chapters");
        this.metaDir = new File(dataRootDir, "meta");
        this.pendingFile = new File(dataRootDir, "pending.json");
        this.rollbackFile = new File(dataRootDir, "rollback.json");
        this.snapshotsDir = new File(dataRootDir, "snapshots");
        this.imagesDir = new File(dataRootDir, "images");
        ensureLoaded();
    }

    private static final AtomicFileOps.TextValidator JSON_OBJECT_VALIDATOR = text -> {
        try {
            new JSONObject(text);
            return true;
        } catch (Exception e) {
            return false;
        }
    };

    public synchronized boolean isReadonly() {
        return readonly;
    }

    public synchronized String getLoadError() {
        return loadError;
    }

    public synchronized int getOrphanChapters() {
        return orphanChapters;
    }

    /** 与前端 cn(t) 一致：剔除全部空白字符（含中文全角空格 \u3000）后的 UTF-16 长度。 */
    public static int countWords(String text) {
        if (text == null || text.isEmpty()) return 0;
        int n = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c) && c != '\u00A0' && c != '\uFEFF' && c != '\u3000') {
                n++;
            }
        }
        return n;
    }

    private static String formatShardId(int oneBased) {
        return String.format(Locale.US, "%04d", Math.max(1, oneBased));
    }

    private static int parseShardNum(String shardId) {
        if (shardId == null || shardId.isEmpty()) return 0;
        try {
            return Integer.parseInt(shardId);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private File bookMetaDir(String bookId) {
        return new File(metaDir, AtomicFileOps.safeFileSegment(bookId, "unknown"));
    }

    private File shardFile(String bookId, String shardId) {
        String safeShard = AtomicFileOps.safeFileSegment(shardId, "0001");
        return new File(bookMetaDir(bookId), safeShard + ".json");
    }

    private File chapterFile(String id) {
        String safe = AtomicFileOps.safeFileSegment(id, "unknown");
        return new File(chaptersDir, safe + ".json");
    }

    private int countChapterJsonFiles() {
        if (!chaptersDir.exists() || !chaptersDir.isDirectory()) return 0;
        String[] names = chaptersDir.list();
        if (names == null) return 0;
        int cnt = 0;
        for (String name : names) {
            if (name != null && name.endsWith(".json")) {
                cnt++;
            }
        }
        return cnt;
    }

    private boolean isIndexJsonValidFile(File f) {
        if (f == null || !f.exists() || !f.isFile() || f.length() == 0) return false;
        try {
            String raw = AtomicFileOps.stripUtf8Bom(new String(AtomicFileOps.readAllBytes(f), StandardCharsets.UTF_8));
            if (!JSON_OBJECT_VALIDATOR.isValid(raw)) return false;
            JSONObject obj = new JSONObject(raw);
            return obj.optInt("schemaVersion", 1) <= CURRENT_SCHEMA_VERSION;
        } catch (Exception e) {
            return false;
        }
    }

    private void refreshSafeCopyFromDisk() {
        if (readonly) return;
        try {
            if (isIndexJsonValidFile(indexFile)) {
                AtomicFileOps.atomicCopyFile(indexFile, indexSafeFile);
            }
        } catch (Exception e) {
            AtomicFileOps.writeWarnLog(rootDir, "SAFE_COPY", "刷新 index.json.safe 失败: " + e.getMessage());
        }
    }

    private synchronized void ensureLoaded() {
        try {
            AtomicFileOps.ensureDir(rootDir);
            AtomicFileOps.ensureDir(chaptersDir);
            AtomicFileOps.ensureDir(metaDir);
        } catch (IOException ignored) {
        }

        if (indexState != null) return;

        boolean indexArtifactPresent = indexFile.exists() || indexBakFile.exists() || indexSafeFile.exists();
        AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(indexFile, JSON_OBJECT_VALIDATOR);
        if (rr.recoveredFromBak) {
            lastLoadRecoveredFromBak = true;
            AtomicFileOps.writeWarnLog(rootDir, "RECOVER_BAK", "从 index.json.bak 自动恢复主索引");
        }

        String resolvedText = rr.text;
        if (resolvedText == null && indexSafeFile.exists() && indexSafeFile.isFile()) {
            try {
                String safeRaw = AtomicFileOps.stripUtf8Bom(
                        new String(AtomicFileOps.readAllBytes(indexSafeFile), StandardCharsets.UTF_8));
                if (JSON_OBJECT_VALIDATOR.isValid(safeRaw)) {
                    resolvedText = safeRaw;
                    lastLoadRecoveredFromSafe = true;
                    lastLoadRecoveredFromBak = true;
                    try {
                        AtomicFileOps.atomicWriteUtf8(indexFile, safeRaw);
                    } catch (IOException ignored) {
                    }
                    AtomicFileOps.writeWarnLog(rootDir, "PROTECT3_SAFE", "主文件与 .bak 均失效，从 index.json.safe 恢复");
                }
            } catch (Exception e) {
                AtomicFileOps.writeCrashLog(rootDir, e);
            }
        }

        int diskChapterCount = countChapterJsonFiles();

        if (resolvedText == null) {
            if (!indexArtifactPresent && diskChapterCount == 0) {
                // 全新空库
                indexState = newEmptyIndex();
                readonly = false;
                loadError = null;
                orphanChapters = 0;
                return;
            }
            if (indexArtifactPresent) {
                // 保护 1：存在索引痕迹但主文件、.bak、.safe 全部读/校验失败 -> 只读安全模式，绝不写回
                enterReadonlyCorrupt("书库索引读取失败", diskChapterCount,
                        new IOException("index.json / .bak / .safe 均读取或校验失败"));
                return;
            }
            // 保护 2：索引缺失但 chapters/ 目录存在章节文件 -> 进只读模式等待用户触发重建
            readonly = true;
            loadError = null;
            orphanChapters = diskChapterCount;
            indexState = newEmptyIndex();
            AtomicFileOps.writeWarnLog(rootDir, "PROTECT2", "index.json 缺失但 chapters/ 存在 " + diskChapterCount + " 个章文件");
            return;
        }

        try {
            JSONObject obj = new JSONObject(resolvedText);
            int ver = obj.optInt("schemaVersion", 1);
            if (ver > CURRENT_SCHEMA_VERSION) {
                enterReadonlyCorrupt("书库索引版本过高（" + ver + "），请升级应用", diskChapterCount,
                        new IOException("Unsupported schemaVersion=" + ver));
                return;
            }
            if (!(obj.opt("books") instanceof JSONArray)) {
                enterReadonlyCorrupt("书库索引读取失败", diskChapterCount,
                        new IOException("index.json missing valid books array"));
                return;
            }

            if (ver < CURRENT_SCHEMA_VERSION) {
                // 迁移老结构前，先保留一份老有效 index.json 到 .safe
                refreshSafeCopyFromDisk();
                indexState = migrateV1ToV2(obj);
                saveIndex(true);
            } else {
                indexState = normalizeIndexV2(obj);
            }

            // 保护 2：索引声明空（books 为空或所有书均无章索引），但磁盘上 chapters/ 至少有 1 个 .json 文件
            int totalIndexed = countTotalIndexedChaptersAcrossBooks();
            JSONArray books = indexState.optJSONArray("books");
            if ((books == null || books.length() == 0 || totalIndexed == 0) && diskChapterCount >= 1) {
                readonly = true;
                loadError = null;
                orphanChapters = diskChapterCount;
                AtomicFileOps.writeWarnLog(rootDir, "PROTECT2",
                        "索引为空(books=" + (books == null ? 0 : books.length()) + ", indexed=" + totalIndexed + ")，但检测到 " + diskChapterCount + " 个章文件");
                return;
            }

            readonly = false;
            loadError = null;
            orphanChapters = 0;
            purgeExpiredSoftDeletes(System.currentTimeMillis());
            refreshSafeCopyFromDisk();
        } catch (Exception e) {
            enterReadonlyCorrupt("书库索引读取失败", diskChapterCount, e);
        }
    }

    private void enterReadonlyCorrupt(String message, int diskChapters, Throwable cause) {
        this.readonly = true;
        this.loadError = message;
        this.orphanChapters = diskChapters;
        this.indexState = newEmptyIndex();
        if (cause != null) {
            AtomicFileOps.writeCrashLog(rootDir, cause);
        }
        AtomicFileOps.writeWarnLog(rootDir, "PROTECT1_READONLY", message + " (chaptersFiles=" + diskChapters + ")");
    }

    private JSONObject newEmptyIndex() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("schemaVersion", CURRENT_SCHEMA_VERSION);
            obj.put("books", new JSONArray());
            obj.put("meta", new JSONObject());
        } catch (JSONException ignored) {
        }
        return obj;
    }

    private JSONObject normalizeIndexV2(JSONObject obj) {
        try {
            obj.put("schemaVersion", CURRENT_SCHEMA_VERSION);
            if (!(obj.opt("books") instanceof JSONArray)) obj.put("books", new JSONArray());
            if (!(obj.opt("meta") instanceof JSONObject)) obj.put("meta", new JSONObject());
            migrateLegacyBoxSizeCfg(obj.optJSONObject("meta"));
            obj.remove("chaptersMeta");
            JSONArray books = obj.optJSONArray("books");
            if (books != null) {
                for (int i = 0; i < books.length(); i++) {
                    JSONObject b = books.optJSONObject(i);
                    if (b != null) ensureBookSummaryFields(b);
                }
            }
        } catch (JSONException ignored) {
        }
        return obj;
    }

    private static void migrateLegacyBoxSizeCfg(JSONObject meta) {
        if (meta == null) return;
        JSONObject cfg = meta.optJSONObject("cfg");
        if (cfg != null && !cfg.has("boxSize")) {
            try {
                cfg.put("boxSize", 5);
            } catch (JSONException ignored) {
            }
        }
    }

    private static void ensureBookSummaryFields(JSONObject b) {
        try {
            if (!b.has("chaptersCount")) b.put("chaptersCount", 0);
            if (!b.has("words")) b.put("words", 0L);
            if (!b.has("boxCount")) b.put("boxCount", 0);
            if (!b.has("draftCount")) b.put("draftCount", 0);
            if (!b.has("deletedCount")) b.put("deletedCount", 0);
            if (!b.has("maxSeq")) b.put("maxSeq", 0);
            if (!(b.opt("shards") instanceof JSONArray)) b.put("shards", new JSONArray());
        } catch (JSONException ignored) {
        }
    }

    private int countTotalIndexedChaptersAcrossBooks() {
        int total = 0;
        JSONArray books = indexState.optJSONArray("books");
        if (books == null) return 0;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b == null) continue;
            total += Math.max(0, b.optInt("chaptersCount", 0)) + Math.max(0, b.optInt("deletedCount", 0));
        }
        return total;
    }

    /** 将 v1.2.5 (schemaVersion=1, 含 chaptersMeta) 自动迁移为分片结构 schemaVersion=2，零丢章。 */
    private JSONObject migrateV1ToV2(JSONObject v1) throws Exception {
        JSONArray books = v1.optJSONArray("books");
        if (books == null) books = new JSONArray();
        JSONObject chMeta = v1.optJSONObject("chaptersMeta");
        JSONObject meta = v1.optJSONObject("meta");
        if (meta == null) meta = new JSONObject();

        Map<String, List<JSONObject>> byBook = new LinkedHashMap<>();
        if (chMeta != null) {
            Iterator<String> it = chMeta.keys();
            while (it.hasNext()) {
                String cid = it.next();
                JSONObject cm = chMeta.optJSONObject(cid);
                if (cm == null) continue;
                JSONObject copy = new JSONObject(cm.toString());
                if (copy.optString("id", "").isEmpty()) copy.put("id", cid);
                if (!copy.has("words")) {
                    JSONObject full = readChapterFile(cid);
                    copy.put("words", full != null ? countWords(full.optString("content", "")) : 0);
                }
                String bid = copy.optString("bookId", "");
                List<JSONObject> list = byBook.get(bid);
                if (list == null) {
                    list = new ArrayList<>();
                    byBook.put(bid, list);
                }
                list.add(copy);
            }
        }

        // 若旧 meta 里带了庞大 importRollback，只提取摘要挪到 rollback.json（绝不写章节正文）
        if (meta.has("importRollback")) {
            Object rb = meta.remove("importRollback");
            if (rb instanceof JSONObject) {
                try {
                    AtomicFileOps.atomicWriteUtf8(rollbackFile, slimRollbackSummary((JSONObject) rb).toString());
                } catch (IOException ignored) {
                }
            }
        }

        JSONArray nextBooks = new JSONArray();
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b == null) continue;
            JSONObject nb = new JSONObject(b.toString());
            String bid = nb.optString("id", "");
            List<JSONObject> chs = byBook.remove(bid);
            if (chs == null) chs = new ArrayList<>();
            writeAllShardsAndSummarizeBook(nb, chs);
            nextBooks.put(nb);
        }

        // 若存在孤立 bookId 的 chaptersMeta 也为其建兜底书条目，不丢任何一章
        for (Map.Entry<String, List<JSONObject>> e : byBook.entrySet()) {
            String bid = e.getKey();
            if (bid == null || bid.isEmpty()) continue;
            JSONObject fallbackBook = new JSONObject();
            fallbackBook.put("id", bid);
            fallbackBook.put("title", bid);
            fallbackBook.put("createdAt", System.currentTimeMillis());
            fallbackBook.put("updatedAt", System.currentTimeMillis());
            fallbackBook.put("dir", "/sdcard/" + AtomicFileOps.safeFileSegment("《" + bid + "》", "《未命名》") + "/");
            writeAllShardsAndSummarizeBook(fallbackBook, e.getValue());
            nextBooks.put(fallbackBook);
        }

        JSONObject v2 = new JSONObject();
        v2.put("schemaVersion", CURRENT_SCHEMA_VERSION);
        v2.put("books", nextBooks);
        migrateLegacyBoxSizeCfg(meta);
        v2.put("meta", meta);
        AtomicFileOps.writeWarnLog(rootDir, "MIGRATE_V2", "完成 v1 -> v2 分片迁移：books=" + nextBooks.length());
        return v2;
    }

    private void sortChapterMetaList(List<JSONObject> list) {
        Collections.sort(list, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                int s = Integer.compare(a.optInt("seq", 0), b.optInt("seq", 0));
                if (s != 0) return s;
                long u = Long.compare(a.optLong("updatedAt", 0), b.optLong("updatedAt", 0));
                if (u != 0) return (int) u;
                return a.optString("id", "").compareTo(b.optString("id", ""));
            }
        });
    }

    /** 清理某本书旧分片，按 seq 排序切成每片 1000 章写入 meta/<bookId>/<shardId>.json，并计算书摘要。 */
    private void writeAllShardsAndSummarizeBook(JSONObject book, List<JSONObject> chapters) throws IOException, JSONException {
        String bookId = book.optString("id", "");
        deleteBookMetaDir(bookId);
        sortChapterMetaList(chapters);

        JSONArray shardsArr = new JSONArray();
        int activeCount = 0;
        long totalWords = 0;
        int boxCount = 0;
        int draftCount = 0;
        int deletedCount = 0;
        int maxSeq = 0;

        int n = chapters.size();
        for (int start = 0, shardIdx = 1; start < n; start += SHARD_SIZE, shardIdx++) {
            int end = Math.min(n, start + SHARD_SIZE);
            String shardId = formatShardId(shardIdx);
            JSONArray chunk = new JSONArray();
            for (int j = start; j < end; j++) {
                JSONObject cm = chapters.get(j);
                chunk.put(cm);
                String cid = cm.optString("id", "");
                if (!cid.isEmpty()) chapterShardCache.put(cid, shardId);

                if (cm.optLong("deletedAt", 0) > 0) {
                    deletedCount++;
                } else {
                    activeCount++;
                    totalWords += Math.max(0, cm.optInt("words", 0));
                    if ("done".equals(cm.optString("status", "draft"))) {
                        boxCount++;
                    } else {
                        draftCount++;
                    }
                    int seq = cm.optInt("seq", 0);
                    if (seq > maxSeq) maxSeq = seq;
                }
            }
            writeShardFile(bookId, shardId, chunk);
            shardsArr.put(shardId);
        }

        book.put("chaptersCount", activeCount);
        book.put("words", totalWords);
        book.put("boxCount", boxCount);
        book.put("draftCount", draftCount);
        book.put("deletedCount", deletedCount);
        book.put("maxSeq", maxSeq);
        book.put("shards", shardsArr);
    }

    private void deleteBookMetaDir(String bookId) {
        File dir = bookMetaDir(bookId);
        if (!dir.exists() || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                f.delete();
            }
        }
        dir.delete();
    }

    private void writeShardFile(String bookId, String shardId, JSONArray chapters) throws IOException {
        JSONObject obj = new JSONObject();
        try {
            obj.put("bookId", bookId);
            obj.put("shardId", shardId);
            obj.put("chapters", chapters);
        } catch (JSONException ignored) {
        }
        AtomicFileOps.atomicWriteUtf8(shardFile(bookId, shardId), obj.toString());
    }

    private JSONObject readShardObj(String bookId, String shardId) {
        File f = shardFile(bookId, shardId);
        AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(f, JSON_OBJECT_VALIDATOR);
        if (rr.recoveredFromBak) lastLoadRecoveredFromBak = true;
        if (rr.text == null) return null;
        try {
            JSONObject obj = new JSONObject(rr.text);
            JSONArray arr = obj.optJSONArray("chapters");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject cm = arr.optJSONObject(i);
                    if (cm != null) {
                        String cid = cm.optString("id", "");
                        if (!cid.isEmpty()) chapterShardCache.put(cid, shardId);
                    }
                }
            }
            return obj;
        } catch (JSONException e) {
            return null;
        }
    }

    private void saveIndex(boolean refreshSafe) throws IOException {
        if (readonly) {
            throw new IOException(loadError != null ? loadError : "只读安全模式：禁止写入索引");
        }
        if (refreshSafe) {
            refreshSafeCopyFromDisk();
        }
        AtomicFileOps.atomicWriteUtf8(indexFile, indexState.toString());
        if (refreshSafe) {
            refreshSafeCopyFromDisk();
        }
    }

    private JSONObject readChapterFile(String id) {
        File f = chapterFile(id);
        AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(f, JSON_OBJECT_VALIDATOR);
        if (rr.recoveredFromBak) {
            lastLoadRecoveredFromBak = true;
        }
        if (rr.text == null) return null;
        try {
            return new JSONObject(rr.text);
        } catch (JSONException e) {
            return null;
        }
    }

    private void writeChapterFile(JSONObject chapter) throws IOException {
        writeChapterFile(chapter, false);
    }

    private void writeChapterFile(JSONObject chapter, boolean batchMode) throws IOException {
        if (readonly) {
            throw new IOException(loadError != null ? loadError : "只读安全模式：禁止写入章节");
        }
        String id = chapter.optString("id", "");
        if (id.isEmpty()) throw new IOException("Chapter id is empty");
        File f = chapterFile(id);
        if (batchMode && !f.exists()) {
            AtomicFileOps.atomicWriteUtf8Batch(f, chapter.toString());
        } else {
            AtomicFileOps.atomicWriteUtf8(f, chapter.toString());
        }
    }

    private static JSONObject extractChapterMeta(JSONObject ch, int words) {
        JSONObject m = new JSONObject();
        try {
            m.put("id", ch.optString("id", ""));
            m.put("bookId", ch.optString("bookId", ""));
            m.put("title", ch.optString("title", ""));
            m.put("seq", ch.optInt("seq", 0));
            m.put("status", ch.optString("status", "draft"));
            m.put("updatedAt", ch.optLong("updatedAt", 0));
            m.put("words", Math.max(0, words));
            if (ch.has("finalizedAt") && !ch.isNull("finalizedAt")) m.put("finalizedAt", ch.opt("finalizedAt"));
            if (ch.has("exportedAt") && !ch.isNull("exportedAt")) m.put("exportedAt", ch.opt("exportedAt"));
            if (ch.has("sentAt") && !ch.isNull("sentAt")) m.put("sentAt", ch.opt("sentAt"));
            if (ch.optLong("deletedAt", 0) > 0) {
                m.put("deletedAt", ch.optLong("deletedAt", 0));
                if (ch.has("deleteReason")) m.put("deleteReason", ch.optString("deleteReason", "user"));
            }
        } catch (JSONException ignored) {
        }
        return m;
    }

    private JSONObject findBookById(String bookId) {
        if (bookId == null || bookId.isEmpty()) return null;
        JSONArray books = indexState.optJSONArray("books");
        if (books == null) return null;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b != null && bookId.equals(b.optString("id", ""))) {
                return b;
            }
        }
        return null;
    }

    /** 基于某本书全部分片重算单书预存摘要（小成本保障绝不漂移）。 */
    private void recomputeBookSummaryFromShards(JSONObject book) throws JSONException {
        String bookId = book.optString("id", "");
        JSONArray shards = book.optJSONArray("shards");
        int activeCount = 0;
        long totalWords = 0;
        int boxCount = 0;
        int draftCount = 0;
        int deletedCount = 0;
        int maxSeq = 0;

        if (shards != null) {
            for (int si = 0; si < shards.length(); si++) {
                String sid = shards.optString(si, "");
                JSONObject sObj = readShardObj(bookId, sid);
                if (sObj == null) continue;
                JSONArray chs = sObj.optJSONArray("chapters");
                if (chs == null) continue;
                for (int j = 0; j < chs.length(); j++) {
                    JSONObject cm = chs.optJSONObject(j);
                    if (cm == null) continue;
                    if (cm.optLong("deletedAt", 0) > 0) {
                        deletedCount++;
                    } else {
                        activeCount++;
                        totalWords += Math.max(0, cm.optInt("words", 0));
                        if ("done".equals(cm.optString("status", "draft"))) boxCount++;
                        else draftCount++;
                        int seq = cm.optInt("seq", 0);
                        if (seq > maxSeq) maxSeq = seq;
                    }
                }
            }
        }
        book.put("chaptersCount", activeCount);
        book.put("words", totalWords);
        book.put("boxCount", boxCount);
        book.put("draftCount", draftCount);
        book.put("deletedCount", deletedCount);
        book.put("maxSeq", maxSeq);
    }

    private void applyBookSummaryDelta(JSONObject book, JSONObject prevMeta, JSONObject nextMeta) throws JSONException {
        ensureBookSummaryFields(book);
        int activeDelta = 0;
        long wordsDelta = 0;
        int boxDelta = 0;
        int draftDelta = 0;
        int deletedDelta = 0;

        if (prevMeta != null) {
            if (prevMeta.optLong("deletedAt", 0) > 0) {
                deletedDelta--;
            } else {
                activeDelta--;
                wordsDelta -= Math.max(0, prevMeta.optInt("words", 0));
                if ("done".equals(prevMeta.optString("status", "draft"))) boxDelta--;
                else draftDelta--;
            }
        }
        if (nextMeta != null) {
            if (nextMeta.optLong("deletedAt", 0) > 0) {
                deletedDelta++;
            } else {
                activeDelta++;
                wordsDelta += Math.max(0, nextMeta.optInt("words", 0));
                if ("done".equals(nextMeta.optString("status", "draft"))) boxDelta++;
                else draftDelta++;
                int seq = nextMeta.optInt("seq", 0);
                if (seq > book.optInt("maxSeq", 0)) book.put("maxSeq", seq);
            }
        }

        book.put("chaptersCount", Math.max(0, book.optInt("chaptersCount", 0) + activeDelta));
        book.put("words", Math.max(0L, book.optLong("words", 0L) + wordsDelta));
        book.put("boxCount", Math.max(0, book.optInt("boxCount", 0) + boxDelta));
        book.put("draftCount", Math.max(0, book.optInt("draftCount", 0) + draftDelta));
        book.put("deletedCount", Math.max(0, book.optInt("deletedCount", 0) + deletedDelta));
    }

    private void purgeExpiredSoftDeletes(long nowMs) {
        if (readonly) return;
        boolean changed = false;
        JSONArray books = indexState.optJSONArray("books");
        JSONArray nextBooks = new JSONArray();
        if (books != null) {
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b == null) continue;
                String bid = b.optString("id", "");
                long del = b.optLong("deletedAt", 0);
                if (del > 0 && (nowMs - del) > RECYCLE_TTL_MS) {
                    // 整本过期清理
                    JSONArray shards = b.optJSONArray("shards");
                    if (shards != null) {
                        for (int si = 0; si < shards.length(); si++) {
                            JSONObject sObj = readShardObj(bid, shards.optString(si, ""));
                            JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
                            if (arr != null) {
                                for (int j = 0; j < arr.length(); j++) {
                                    JSONObject cm = arr.optJSONObject(j);
                                    if (cm != null) {
                                        String cid = cm.optString("id", "");
                                        chapterShardCache.remove(cid);
                                        AtomicFileOps.deleteWithBak(chapterFile(cid));
                                    }
                                }
                            }
                        }
                    }
                    deleteBookMetaDir(bid);
                    changed = true;
                } else {
                    if (b.optInt("deletedCount", 0) > 0) {
                        if (purgeExpiredBookChapters(b, nowMs)) {
                            changed = true;
                        }
                    }
                    nextBooks.put(b);
                }
            }
        }
        if (changed) {
            try {
                indexState.put("books", nextBooks);
                saveIndex(true);
            } catch (Exception ignored) {
            }
        }
    }

    private boolean purgeExpiredBookChapters(JSONObject book, long nowMs) {
        String bid = book.optString("id", "");
        JSONArray shards = book.optJSONArray("shards");
        if (shards == null) return false;
        boolean bookChanged = false;
        for (int si = 0; si < shards.length(); si++) {
            String sid = shards.optString(si, "");
            JSONObject sObj = readShardObj(bid, sid);
            JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
            if (arr == null) continue;
            JSONArray kept = new JSONArray();
            boolean shardChanged = false;
            for (int j = 0; j < arr.length(); j++) {
                JSONObject cm = arr.optJSONObject(j);
                if (cm == null) continue;
                long del = cm.optLong("deletedAt", 0);
                if (del > 0 && (nowMs - del) > RECYCLE_TTL_MS) {
                    String cid = cm.optString("id", "");
                    chapterShardCache.remove(cid);
                    AtomicFileOps.deleteWithBak(chapterFile(cid));
                    shardChanged = true;
                    bookChanged = true;
                } else {
                    kept.put(cm);
                }
            }
            if (shardChanged) {
                try {
                    writeShardFile(bid, sid, kept);
                } catch (IOException ignored) {
                }
            }
        }
        if (bookChanged) {
            try {
                recomputeBookSummaryFromShards(book);
            } catch (JSONException ignored) {
            }
        }
        return bookChanged;
    }

    public synchronized JSONArray getActiveBooks() {
        JSONArray out = new JSONArray();
        JSONArray books = indexState.optJSONArray("books");
        if (books == null) return out;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b != null && b.optLong("deletedAt", 0) <= 0) {
                out.put(b);
            }
        }
        return out;
    }

    /**
     * 只读快照：给后台 AI 线程一份独立副本。
     * 必须在锁内复制——org.json 的 JSONObject/JSONArray 不是线程安全的，遍历 indexState 活体时
     * 若 serialIo 线程正在 sPut/sDel/applyBookSummaryDelta 改同一棵树，会抛
     * ConcurrentModificationException 或读到半截数据。
     * 语义 = "请求开始那一刻"的书库；请求期间用户改章不影响本次结果（也不锁写，保存不因此变慢）。
     */
    public synchronized JSONArray snapshotActiveBooks() {
        try {
            return new JSONArray(getActiveBooks().toString());
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /** listChapters 的同款快照：章节元数据与 shards 数组都复制，AI 线程不碰活体。 */
    public synchronized JSONObject snapshotChapters(String bookId, String requestedShardId) {
        try {
            return new JSONObject(listChapters(bookId, requestedShardId).toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** 仅供 Java 测试与全库备份内部调用；前端严禁在启动时调用，改走 listChapters/loadChapter。 */
    public synchronized JSONArray getActiveChapters() {
        JSONArray out = new JSONArray();
        JSONArray books = indexState.optJSONArray("books");
        if (books == null) return out;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b == null || b.optLong("deletedAt", 0) > 0) continue;
            String bid = b.optString("id", "");
            JSONArray shards = b.optJSONArray("shards");
            if (shards == null) continue;
            for (int si = 0; si < shards.length(); si++) {
                JSONObject sObj = readShardObj(bid, shards.optString(si, ""));
                JSONArray chs = sObj == null ? null : sObj.optJSONArray("chapters");
                if (chs == null) continue;
                for (int j = 0; j < chs.length(); j++) {
                    JSONObject cm = chs.optJSONObject(j);
                    if (cm == null || cm.optLong("deletedAt", 0) > 0) continue;
                    String cid = cm.optString("id", "");
                    JSONObject full = readChapterFile(cid);
                    if (full != null) {
                        if (full.optLong("deletedAt", 0) <= 0) out.put(full);
                    } else {
                        out.put(cm);
                    }
                }
            }
        }
        return out;
    }

    public synchronized int countRecycleItems() {
        int count = 0;
        JSONArray books = indexState.optJSONArray("books");
        if (books != null) {
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b == null) continue;
                if (b.optLong("deletedAt", 0) > 0) {
                    count++;
                } else {
                    count += Math.max(0, b.optInt("deletedCount", 0));
                }
            }
        }
        return count;
    }

    /** 启动快照：仅返回 books 摘要（含预存 chaptersCount/words/boxCount/draftCount/shards）+ meta，绝不加载章节明细。 */
    public synchronized JSONObject initSnapshot(boolean wsConnected, String wsLabel, String crashSummary) throws JSONException {
        if (!readonly) {
            purgeExpiredSoftDeletes(System.currentTimeMillis());
        }
        JSONObject meta = indexState.optJSONObject("meta");
        if (meta == null) meta = new JSONObject();

        JSONObject snap = new JSONObject();
        snap.put("schemaVersion", CURRENT_SCHEMA_VERSION);
        snap.put("readonly", readonly);
        snap.put("loadError", loadError == null ? JSONObject.NULL : loadError);
        snap.put("orphanChapters", orphanChapters);

        if (readonly) {
            snap.put("books", new JSONArray());
            snap.put("recycleCount", 0);
        } else {
            snap.put("books", getActiveBooks());
            snap.put("recycleCount", countRecycleItems());
        }

        snap.put("cfg", meta.opt("cfg"));
        snap.put("lastBackup", meta.opt("lastBackup"));
        if (rollbackFile.exists() && rollbackFile.isFile()) {
            long rbBytes = rollbackFile.length();
            if (rbBytes > MAX_ROLLBACK_BYTES) {
                AtomicFileOps.writeWarnLog(rootDir, "ROLLBACK_SKIPPED",
                        "rollback.json 过大（" + rbBytes + " 字节），已跳过解析以防 OOM");
                JSONObject rbCorrupt = new JSONObject();
                rbCorrupt.put("corrupt", true);
                rbCorrupt.put("size", rbBytes);
                snap.put("importRollback", rbCorrupt);
            } else {
                try {
                    String rbRaw = AtomicFileOps.stripUtf8Bom(
                            new String(AtomicFileOps.readAllBytes(rollbackFile), StandardCharsets.UTF_8));
                    JSONObject rbObj = new JSONObject(rbRaw);
                    snap.put("importRollback", slimRollbackSummary(rbObj));
                } catch (Exception e) {
                    snap.put("importRollback", JSONObject.NULL);
                }
            }
        } else {
            Object metaRb = meta.opt("importRollback");
            if (metaRb instanceof JSONObject) {
                snap.put("importRollback", slimRollbackSummary((JSONObject) metaRb));
            } else {
                snap.put("importRollback", JSONObject.NULL);
            }
        }

        snap.put("evicted", meta.opt("evicted"));
        snap.put("migrationDone", meta.optBoolean("migrationDone", false));
        snap.put("migrationSkipped", meta.optBoolean("migrationSkipped", false));
        snap.put("wsConnected", wsConnected);
        snap.put("wsLabel", wsLabel == null ? "" : wsLabel);
        snap.put("recoveredFromBak", lastLoadRecoveredFromBak);
        snap.put("recoveredFromSafe", lastLoadRecoveredFromSafe);
        snap.put("lastCrash", crashSummary == null ? JSONObject.NULL : crashSummary);

        lastLoadRecoveredFromBak = false;
        lastLoadRecoveredFromSafe = false;

        AtomicFileOps.ReadResult pendRr = AtomicFileOps.atomicReadWithFallback(pendingFile, JSON_OBJECT_VALIDATOR);
        if (pendRr.text != null) {
            try {
                snap.put("pending", new JSONObject(pendRr.text));
            } catch (JSONException e) {
                snap.put("pending", JSONObject.NULL);
            }
        } else {
            snap.put("pending", JSONObject.NULL);
        }
        return snap;
    }

    /** 按需加载单本书某个分片的章元数据（默认首片，前端滚动到底再传下一个 shardId）。 */
    public synchronized JSONObject listChapters(String bookId, String requestedShardId) throws JSONException {
        JSONObject out = new JSONObject();
        JSONObject book = findBookById(bookId);
        if (book == null || book.optLong("deletedAt", 0) > 0) {
            out.put("ok", false);
            out.put("msg", "book-not-found");
            out.put("chapters", new JSONArray());
            out.put("shards", new JSONArray());
            out.put("hasMore", false);
            return out;
        }
        JSONArray shards = book.optJSONArray("shards");
        if (shards == null || shards.length() == 0) {
            out.put("ok", true);
            out.put("bookId", bookId);
            out.put("shardId", JSONObject.NULL);
            out.put("nextShardId", JSONObject.NULL);
            out.put("shards", new JSONArray());
            out.put("chapters", new JSONArray());
            out.put("hasMore", false);
            out.put("bookSummary", book);
            return out;
        }

        int idx = -1;
        String targetShard = (requestedShardId == null || requestedShardId.isEmpty())
                ? shards.optString(0, "0001")
                : requestedShardId;
        for (int i = 0; i < shards.length(); i++) {
            if (targetShard.equals(shards.optString(i, ""))) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            out.put("ok", true);
            out.put("bookId", bookId);
            out.put("shardId", targetShard);
            out.put("nextShardId", JSONObject.NULL);
            out.put("shards", shards);
            out.put("chapters", new JSONArray());
            out.put("hasMore", false);
            out.put("bookSummary", book);
            return out;
        }

        JSONObject sObj = readShardObj(bookId, targetShard);
        JSONArray rawChs = sObj == null ? null : sObj.optJSONArray("chapters");
        JSONArray activeChs = new JSONArray();
        if (rawChs != null) {
            for (int i = 0; i < rawChs.length(); i++) {
                JSONObject cm = rawChs.optJSONObject(i);
                if (cm != null && cm.optLong("deletedAt", 0) <= 0) {
                    activeChs.put(cm);
                }
            }
        }
        boolean hasMore = (idx + 1) < shards.length();
        String nextShardId = hasMore ? shards.optString(idx + 1, "") : null;

        out.put("ok", true);
        out.put("bookId", bookId);
        out.put("shardId", targetShard);
        out.put("nextShardId", nextShardId == null ? JSONObject.NULL : nextShardId);
        out.put("shards", shards);
        out.put("chapters", activeChs);
        out.put("hasMore", hasMore);
        out.put("bookSummary", book);
        return out;
    }

    /** 按需加载单章完整内容（含正文）。 */
    public synchronized JSONObject loadChapter(String chapterId) throws JSONException {
        JSONObject out = new JSONObject();
        if (chapterId == null || chapterId.isEmpty()) {
            out.put("ok", false);
            out.put("msg", "empty-chapter-id");
            return out;
        }
        JSONObject full = readChapterFile(chapterId);
        if (full == null || full.optLong("deletedAt", 0) > 0) {
            out.put("ok", false);
            out.put("msg", "chapter-not-found");
            return out;
        }
        JSONObject parentBook = findBookById(full.optString("bookId", ""));
        if (parentBook != null && parentBook.optLong("deletedAt", 0) > 0) {
            out.put("ok", false);
            out.put("msg", "book-deleted");
            return out;
        }
        out.put("ok", true);
        out.put("chapter", full);
        return out;
    }

    /**
     * 保护 2：扫描 files/chapters/*.json 从章文件重建索引、分片与书本摘要。
     */
    public synchronized JSONObject repairIndexFromChapterFiles() {
        JSONObject res = new JSONObject();
        try {
            File[] files = chaptersDir.listFiles();
            Map<String, List<JSONObject>> grouped = new LinkedHashMap<>();
            Map<String, JSONObject> existingBookInfo = new HashMap<>();

            // 先尝试从当前/bak/safe 读取尚存的书名、目录等元数据作补充
            collectBookHintsFromFile(indexFile, existingBookInfo);
            collectBookHintsFromFile(indexBakFile, existingBookInfo);
            collectBookHintsFromFile(indexSafeFile, existingBookInfo);
            JSONArray curBooks = indexState == null ? null : indexState.optJSONArray("books");
            if (curBooks != null) {
                for (int i = 0; i < curBooks.length(); i++) {
                    JSONObject b = curBooks.optJSONObject(i);
                    if (b != null) {
                        String bid = b.optString("id", "");
                        if (!bid.isEmpty() && !existingBookInfo.containsKey(bid)) {
                            existingBookInfo.put(bid, b);
                        }
                    }
                }
            }

            int totalChapters = 0;
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile() || !f.getName().endsWith(".json")) continue;
                    String cidFallback = f.getName().substring(0, f.getName().length() - 5);
                    AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(f, JSON_OBJECT_VALIDATOR);
                    if (rr.text == null) continue;
                    try {
                        JSONObject full = new JSONObject(rr.text);
                        String cid = full.optString("id", "");
                        if (cid.isEmpty()) {
                            cid = cidFallback;
                            full.put("id", cid);
                        }
                        String bid = full.optString("bookId", "");
                        if (bid.isEmpty()) {
                            bid = "recovered-default";
                            full.put("bookId", bid);
                        }
                        int w = countWords(full.optString("content", ""));
                        JSONObject cm = extractChapterMeta(full, w);
                        List<JSONObject> list = grouped.get(bid);
                        if (list == null) {
                            list = new ArrayList<>();
                            grouped.put(bid, list);
                        }
                        list.add(cm);
                        if (cm.optLong("deletedAt", 0) <= 0) {
                            totalChapters++;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }

            // 清空现有 meta/ 后按 bookId 重建分片与 books 数组
            chapterShardCache.clear();
            JSONArray rebuiltBooks = new JSONArray();
            long now = System.currentTimeMillis();
            int activeBookCount = 0;
            for (Map.Entry<String, List<JSONObject>> entry : grouped.entrySet()) {
                String bid = entry.getKey();
                List<JSONObject> chs = entry.getValue();
                JSONObject hint = existingBookInfo.get(bid);
                JSONObject book = hint != null ? new JSONObject(hint.toString()) : new JSONObject();
                book.put("id", bid);
                if (book.optString("title", "").isEmpty()) {
                    book.put("title", bid);
                }
                if (book.optLong("createdAt", 0) <= 0) book.put("createdAt", now);
                long maxUpd = book.optLong("updatedAt", 0);
                for (JSONObject cm : chs) {
                    long u = cm.optLong("updatedAt", 0);
                    if (u > maxUpd) maxUpd = u;
                }
                book.put("updatedAt", maxUpd > 0 ? maxUpd : now);
                if (book.optString("dir", "").isEmpty()) {
                    String safeT = AtomicFileOps.safeFileSegment("《" + book.optString("title", bid) + "》", "《未命名》");
                    book.put("dir", "/sdcard/" + safeT + "/");
                }
                writeAllShardsAndSummarizeBook(book, chs);
                rebuiltBooks.put(book);
                if (book.optLong("deletedAt", 0) <= 0) activeBookCount++;
            }

            if (indexState == null) indexState = newEmptyIndex();
            JSONObject meta = indexState.optJSONObject("meta");
            if (meta == null) meta = new JSONObject();
            indexState = new JSONObject();
            indexState.put("schemaVersion", CURRENT_SCHEMA_VERSION);
            indexState.put("books", rebuiltBooks);
            indexState.put("meta", meta);

            // 解除只读并原子写入新 index.json（保留原 index.json 到 .bak，并刷新 .safe）
            readonly = false;
            loadError = null;
            orphanChapters = 0;
            AtomicFileOps.atomicWriteUtf8(indexFile, indexState.toString());
            refreshSafeCopyFromDisk();
            AtomicFileOps.writeWarnLog(rootDir, "PROTECT2_REBUILD",
                    "重建索引完成：books=" + activeBookCount + ", chapters=" + totalChapters);

            res.put("ok", true);
            res.put("bookCount", activeBookCount);
            res.put("chapterCount", totalChapters);
            res.put("books", getActiveBooks());
            res.put("recycleCount", countRecycleItems());
        } catch (Exception e) {
            AtomicFileOps.writeCrashLog(rootDir, e);
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    private void collectBookHintsFromFile(File f, Map<String, JSONObject> out) {
        if (f == null || !f.exists() || !f.isFile()) return;
        try {
            String raw = AtomicFileOps.stripUtf8Bom(new String(AtomicFileOps.readAllBytes(f), StandardCharsets.UTF_8));
            JSONObject obj = new JSONObject(raw);
            JSONArray books = obj.optJSONArray("books");
            if (books == null) return;
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b != null) {
                    String bid = b.optString("id", "");
                    if (!bid.isEmpty() && !out.containsKey(bid)) {
                        out.put(bid, b);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized JSONObject getExistingIds() throws JSONException {
        JSONArray bIds = new JSONArray();
        JSONArray cIds = new JSONArray();
        JSONArray books = indexState.optJSONArray("books");
        if (books != null) {
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b == null) continue;
                String bid = b.optString("id", "");
                if (!bid.isEmpty()) bIds.put(bid);
                JSONArray shards = b.optJSONArray("shards");
                if (shards != null) {
                    for (int si = 0; si < shards.length(); si++) {
                        JSONObject sObj = readShardObj(bid, shards.optString(si, ""));
                        JSONArray chs = sObj == null ? null : sObj.optJSONArray("chapters");
                        if (chs != null) {
                            for (int j = 0; j < chs.length(); j++) {
                                JSONObject cm = chs.optJSONObject(j);
                                if (cm != null && !cm.optString("id", "").isEmpty()) {
                                    cIds.put(cm.optString("id", ""));
                                }
                            }
                        }
                    }
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("bookIds", bIds);
        out.put("chapterIds", cIds);
        return out;
    }

    /**
     * 校验 index 摘要中的 chaptersCount 与实际磁盘 chapters/*.json 文件数一致（支持传入预期导入数校验）。
     */
    public synchronized JSONObject verifyBooksChapters(JSONArray expectations) throws JSONException {
        Set<String> existingChapterFiles = new HashSet<>();
        File[] files = chaptersDir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".json") && f.length() > 2) {
                    existingChapterFiles.add(f.getName());
                }
            }
        }

        Map<String, Integer> expectedMap = new HashMap<>();
        if (expectations != null) {
            for (int i = 0; i < expectations.length(); i++) {
                JSONObject e = expectations.optJSONObject(i);
                if (e != null && !e.optString("bookId", "").isEmpty()) {
                    expectedMap.put(e.optString("bookId", ""), e.optInt("expectedCount", -1));
                }
            }
        }

        JSONArray diffs = new JSONArray();
        boolean allMatch = true;
        int totalMissing = 0;
        JSONArray books = indexState.optJSONArray("books");
        if (books != null) {
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b == null || b.optLong("deletedAt", 0) > 0) continue;
                String bid = b.optString("id", "");
                int indexCount = b.optInt("chaptersCount", 0);
                int diskCount = 0;
                JSONArray shards = b.optJSONArray("shards");
                if (shards != null) {
                    for (int si = 0; si < shards.length(); si++) {
                        JSONObject sObj = readShardObj(bid, shards.optString(si, ""));
                        JSONArray chs = sObj == null ? null : sObj.optJSONArray("chapters");
                        if (chs == null) continue;
                        for (int j = 0; j < chs.length(); j++) {
                            JSONObject cm = chs.optJSONObject(j);
                            if (cm == null || cm.optLong("deletedAt", 0) > 0) continue;
                            String cid = cm.optString("id", "");
                            String fn = AtomicFileOps.safeFileSegment(cid, "unknown") + ".json";
                            if (existingChapterFiles.contains(fn)) {
                                diskCount++;
                            }
                        }
                    }
                }
                int expectedCount = expectedMap.containsKey(bid) ? expectedMap.get(bid) : indexCount;
                int target = Math.max(indexCount, expectedCount);
                if (indexCount != diskCount || diskCount != target) {
                    allMatch = false;
                    int missing = Math.max(0, target - diskCount);
                    totalMissing += missing;
                    JSONObject d = new JSONObject();
                    d.put("bookId", bid);
                    d.put("title", b.optString("title", bid));
                    d.put("indexCount", indexCount);
                    d.put("diskCount", diskCount);
                    d.put("expectedCount", expectedCount);
                    d.put("missing", missing);
                    diffs.put(d);
                }
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("allMatch", allMatch);
        out.put("totalMissing", totalMissing);
        out.put("diffs", diffs);
        return out;
    }

    // ================= v1.4.0 P1-2：保存箱（每章最多 10 份快照） =================
    // 落盘布局：snapshots/<chapterId>/<13位毫秒时间戳>[-序号].json
    // 每个文件只装这一章的完整正文 + 该章元信息，绝不写全书全量。

    private File snapshotDirOf(String chapterId) {
        return new File(snapshotsDir, AtomicFileOps.safeFileSegment(chapterId, "unknown"));
    }

    private static long snapshotAtOf(File f) {
        String name = f.getName();
        int dash = name.indexOf('-');
        String base = dash > 0 ? name.substring(0, dash) : name;
        try {
            return Long.parseLong(base);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** 按时间戳倒序（新的在前）；同毫秒按文件名倒序。 */
    private File[] listSnapshotFiles(String chapterId) {
        File dir = snapshotDirOf(chapterId);
        if (!dir.exists() || !dir.isDirectory()) return new File[0];
        File[] raw = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (raw == null) return new File[0];
        List<File> list = new ArrayList<>();
        for (File f : raw) {
            if (f.isFile()) list.add(f);
        }
        Collections.sort(list, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                long x = snapshotAtOf(a);
                long y = snapshotAtOf(b);
                if (x != y) return Long.compare(y, x);
                return b.getName().compareTo(a.getName());
            }
        });
        return list.toArray(new File[0]);
    }

    private boolean isSafeSnapshotName(String name) {
        return name != null && name.matches("^[0-9]{13}(-[0-9]{1,6})?\\.json$");
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            char[] out = new char[dig.length * 2];
            for (int i = 0; i < dig.length; i++) {
                int v = dig[i] & 0xFF;
                out[i * 2] = hex[v >>> 4];
                out[i * 2 + 1] = hex[v & 0x0F];
            }
            return new String(out);
        } catch (Throwable t) {
            return String.valueOf((text == null ? "" : text).hashCode());
        }
    }

    /** 读单个快照元结构；主文件坏了自动退 .bak。兼容 v:1 全量与 v:2 增量/引用。 */
    private JSONObject tryReadSnapshot(File f, String chapterId) {
        if (f == null || !f.exists() || !f.isFile()) return null;
        try {
            String text = AtomicFileOps.stripUtf8Bom(new String(AtomicFileOps.readAllBytes(f), StandardCharsets.UTF_8));
            JSONObject o = new JSONObject(text);
            if (!chapterId.equals(o.optString("chapterId", ""))) return null;
            String kind = o.optString("kind", "");
            if ("ref".equals(kind)) {
                return isSafeSnapshotName(o.optString("base", "")) ? o : null;
            }
            if ("diff".equals(kind)) {
                if (!isSafeSnapshotName(o.optString("base", ""))) return null;
                if (!o.has("pfx") || !o.has("sfx") || !(o.opt("mid") instanceof String)) return null;
                return o;
            }
            Object body = o.opt("content");
            if (!(body instanceof String)) return null;
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    private JSONObject readSnapshotFile(File f, String chapterId) {
        JSONObject o = tryReadSnapshot(f, chapterId);
        if (o != null) return o;
        File bak = new File(f.getParentFile(), f.getName() + ".bak");
        return tryReadSnapshot(bak, chapterId);
    }

    private String resolveSnapshotContent(File f, String chapterId, Set<String> visiting, int depth) {
        if (f == null || depth > 16) return null;
        String name = f.getName();
        if (!visiting.add(name)) return null;
        try {
            JSONObject o = readSnapshotFile(f, chapterId);
            if (o == null) return null;
            String kind = o.optString("kind", "");
            String out;
            if ("ref".equals(kind)) {
                String baseName = o.optString("base", "");
                out = resolveSnapshotContent(new File(f.getParentFile(), baseName), chapterId, visiting, depth + 1);
            } else if ("diff".equals(kind)) {
                String baseName = o.optString("base", "");
                String baseText = resolveSnapshotContent(new File(f.getParentFile(), baseName), chapterId, visiting, depth + 1);
                if (baseText == null) return null;
                int pfx = Math.max(0, o.optInt("pfx", 0));
                int sfx = Math.max(0, o.optInt("sfx", 0));
                if (pfx + sfx > baseText.length()) return null;
                String mid = o.optString("mid", "");
                out = baseText.substring(0, pfx) + mid + baseText.substring(baseText.length() - sfx);
            } else {
                out = o.optString("content", "");
            }
            if (out == null) return null;
            String expHash = o.optString("sha256", "");
            if (!expHash.isEmpty() && !expHash.equals(sha256Hex(out))) {
                return null;
            }
            return out;
        } finally {
            visiting.remove(name);
        }
    }

    /** 找出一个最适合作为新增量基准的已保存快照（优先已有 full 且链路浅的）。 */
    private File findBestBaseSnapshot(String chapterId, File[] existing) {
        if (existing == null || existing.length == 0) return null;
        File bestFull = null;
        for (File f : existing) {
            JSONObject o = readSnapshotFile(f, chapterId);
            if (o == null) continue;
            String kind = o.optString("kind", "");
            if (!"ref".equals(kind) && !"diff".equals(kind)) {
                bestFull = f;
                break;
            }
        }
        if (bestFull != null) return bestFull;
        return existing[0];
    }

    /** 删除被淘汰旧快照前，若保留区里仍有依赖它作为 base 的增量/引用快照，先将其物化为独立全量，绝不造成悬空引用。 */
    private void materializeDependentsBeforeDelete(String chapterId, File[] files, int keepLimit, File victim) {
        String vName = victim.getName();
        int limit = Math.min(files.length, keepLimit);
        for (int i = 0; i < limit; i++) {
            File keptFile = files[i];
            if (keptFile == null || keptFile.getName().equals(vName)) continue;
            JSONObject meta = readSnapshotFile(keptFile, chapterId);
            if (meta == null) continue;
            String kind = meta.optString("kind", "");
            if ((!"ref".equals(kind) && !"diff".equals(kind)) || !vName.equals(meta.optString("base", ""))) continue;
            String fullBody = resolveSnapshotContent(keptFile, chapterId, new HashSet<String>(), 0);
            if (fullBody == null) continue;
            try {
                JSONObject upgraded = new JSONObject();
                upgraded.put("v", 2);
                upgraded.put("kind", "full");
                upgraded.put("sha256", sha256Hex(fullBody));
                upgraded.put("chapterId", chapterId);
                upgraded.put("bookId", meta.optString("bookId", ""));
                upgraded.put("title", meta.optString("title", ""));
                upgraded.put("status", meta.optString("status", "draft"));
                upgraded.put("words", meta.optInt("words", countWords(fullBody)));
                upgraded.put("at", meta.optLong("at", snapshotAtOf(keptFile)));
                upgraded.put("content", fullBody);
                AtomicFileOps.atomicWriteUtf8(keptFile, upgraded.toString());
            } catch (Exception ignored) {
            }
        }
    }

    /** 写一份快照（v2 增量策略：正文未改写 ref，局部改动写前后缀 diff，大改退化为 full），写成功后再裁到 10 份。 */
    public synchronized JSONObject snapSave(JSONObject in) {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
                res.put("msg", loadError != null ? loadError : "只读安全模式：禁止写入快照");
            } catch (JSONException ignored) {
            }
            return res;
        }
        String chapterId = in == null ? "" : in.optString("chapterId", "");
        if (chapterId.isEmpty()) {
            try {
                res.put("ok", false);
                res.put("msg", "chapterId 为空");
            } catch (JSONException ignored) {
            }
            return res;
        }
        long at = System.currentTimeMillis();
        try {
            String content = in.optString("content", "");
            String curHash = sha256Hex(content);
            int curWords = in.has("words") ? in.optInt("words", countWords(content)) : countWords(content);

            JSONObject snap = new JSONObject();
            snap.put("v", 2);
            snap.put("sha256", curHash);
            snap.put("chapterId", chapterId);
            snap.put("bookId", in.optString("bookId", ""));
            snap.put("title", in.optString("title", ""));
            snap.put("status", in.optString("status", "draft"));
            snap.put("words", curWords);
            snap.put("at", at);

            String chosenKind = "full";
            File[] existing = listSnapshotFiles(chapterId);
            File baseFile = findBestBaseSnapshot(chapterId, existing);
            String baseText = baseFile != null ? resolveSnapshotContent(baseFile, chapterId, new HashSet<String>(), 0) : null;
            if (baseFile != null && baseText != null) {
                if (curHash.equals(sha256Hex(baseText)) && content.equals(baseText)) {
                    chosenKind = "ref";
                    snap.put("kind", "ref");
                    snap.put("base", baseFile.getName());
                } else {
                    int n1 = baseText.length();
                    int n2 = content.length();
                    int pfx = 0;
                    int minLen = Math.min(n1, n2);
                    while (pfx < minLen && baseText.charAt(pfx) == content.charAt(pfx)) pfx++;
                    int sfx = 0;
                    int maxSfx = minLen - pfx;
                    while (sfx < maxSfx && baseText.charAt(n1 - 1 - sfx) == content.charAt(n2 - 1 - sfx)) sfx++;
                    String mid = content.substring(pfx, n2 - sfx);
                    if ((mid.length() + 140) < (n2 * 7 / 10)) {
                        chosenKind = "diff";
                        snap.put("kind", "diff");
                        snap.put("base", baseFile.getName());
                        snap.put("pfx", pfx);
                        snap.put("sfx", sfx);
                        snap.put("mid", mid);
                    } else {
                        snap.put("kind", "full");
                        snap.put("content", content);
                    }
                }
            } else {
                snap.put("kind", "full");
                snap.put("content", content);
            }

            File dir = snapshotDirOf(chapterId);
            AtomicFileOps.ensureDir(dir);
            File target = new File(dir, String.format(Locale.US, "%013d", at) + ".json");
            int seq = 1;
            while (target.exists()) {
                target = new File(dir, String.format(Locale.US, "%013d", at) + "-" + seq + ".json");
                seq++;
            }
            AtomicFileOps.atomicWriteUtf8(target, snap.toString());
            int kept = pruneSnapshots(chapterId);
            res.put("ok", true);
            res.put("name", target.getName());
            res.put("kind", chosenKind);
            res.put("bytes", target.length());
            res.put("at", at);
            res.put("kept", kept);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage() == null ? "快照写入失败" : e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    private int pruneSnapshots(String chapterId) {
        File[] files = listSnapshotFiles(chapterId);
        int kept = 0;
        for (File f : files) {
            if (kept < SNAPSHOT_KEEP) {
                kept++;
                continue;
            }
            materializeDependentsBeforeDelete(chapterId, files, SNAPSHOT_KEEP, f);
            AtomicFileOps.deleteWithBak(f);
        }
        return Math.min(kept, SNAPSHOT_KEEP);
    }

    public synchronized JSONObject snapCount(String chapterId) {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("count", chapterId == null || chapterId.isEmpty() ? 0 : listSnapshotFiles(chapterId).length);
            res.put("cap", SNAPSHOT_KEEP);
        } catch (JSONException ignored) {
        }
        return res;
    }

    /**
     * B10：从保存箱单独删除某一条历史快照。
     * 先将依赖它的 ref/diff 快照物化为全量，绝不造成悬空引用，也绝不碰任何章节正文。
     */
    public synchronized JSONObject snapDelete(String chapterId, String name) {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
                res.put("msg", loadError != null ? loadError : "只读安全模式：禁止删除快照");
            } catch (JSONException ignored) {
            }
            return res;
        }
        if (chapterId == null || chapterId.isEmpty() || !isSafeSnapshotName(name)) {
            try {
                res.put("ok", false);
                res.put("msg", "参数非法");
            } catch (JSONException ignored) {
            }
            return res;
        }
        try {
            File[] files = listSnapshotFiles(chapterId);
            File target = null;
            for (File f : files) {
                if (f != null && name.equals(f.getName())) {
                    target = f;
                    break;
                }
            }
            if (target == null || !target.exists()) {
                res.put("ok", false);
                res.put("msg", "快照不存在");
                return res;
            }
            materializeDependentsBeforeDelete(chapterId, files, files.length, target);
            AtomicFileOps.deleteWithBak(target);
            if (target.exists()) {
                AtomicFileOps.writeWarnLog(rootDir, "SNAPSHOT_DELETE_FAIL", "chapter=" + chapterId + " name=" + name);
                res.put("ok", false);
                res.put("msg", "快照删除失败（文件被占用或权限不足）");
                return res;
            }
            int remaining = listSnapshotFiles(chapterId).length;
            res.put("ok", true);
            res.put("chapterId", chapterId);
            res.put("deleted", name);
            res.put("count", remaining);
            return res;
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } catch (JSONException ignored) {
            }
            return res;
        }
    }

    public synchronized JSONObject snapList(String chapterId) {
        JSONObject res = new JSONObject();
        JSONArray items = new JSONArray();
        long totalBytes = 0L;
        long fullEquivBytes = 0L;
        try {
            if (chapterId != null && !chapterId.isEmpty()) {
                for (File f : listSnapshotFiles(chapterId)) {
                    long fBytes = f.length();
                    totalBytes += fBytes;
                    JSONObject item = new JSONObject();
                    item.put("name", f.getName());
                    item.put("at", snapshotAtOf(f));
                    item.put("bytes", fBytes);
                    JSONObject snap = readSnapshotFile(f, chapterId);
                    if (snap == null) {
                        item.put("ok", false);
                    } else {
                        String kind = snap.optString("kind", "");
                        if (kind.isEmpty()) kind = "full";
                        item.put("ok", true);
                        item.put("kind", kind);
                        item.put("words", snap.optInt("words", 0));
                        item.put("title", snap.optString("title", ""));
                        item.put("status", snap.optString("status", "draft"));
                        String resolved = resolveSnapshotContent(f, chapterId, new HashSet<String>(), 0);
                        if (resolved != null) {
                            fullEquivBytes += (resolved.getBytes(StandardCharsets.UTF_8).length + 140L);
                        } else {
                            item.put("ok", false);
                            fullEquivBytes += fBytes;
                        }
                    }
                    items.put(item);
                }
            }
            res.put("ok", true);
            res.put("items", items);
            res.put("totalBytes", totalBytes);
            res.put("fullEquivBytes", fullEquivBytes);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    /** 单份快照正文读取（支持 v1 全量与 v2 增量/引用自动还原）。损坏明确返回 ok=false。 */
    public synchronized JSONObject snapRead(String chapterId, String name) {
        JSONObject res = new JSONObject();
        try {
            if (chapterId == null || chapterId.isEmpty() || !isSafeSnapshotName(name)) {
                res.put("ok", false);
                res.put("msg", "快照名不合法");
                return res;
            }
            File f = new File(snapshotDirOf(chapterId), name);
            if (!f.exists()) {
                res.put("ok", false);
                res.put("msg", "快照不存在（可能已被自动清理）");
                return res;
            }
            JSONObject snap = readSnapshotFile(f, chapterId);
            if (snap == null) {
                res.put("ok", false);
                res.put("msg", "快照文件损坏");
                return res;
            }
            String content = resolveSnapshotContent(f, chapterId, new HashSet<String>(), 0);
            if (content == null) {
                res.put("ok", false);
                res.put("msg", "增量快照基准缺失或校验失败");
                return res;
            }
            res.put("ok", true);
            res.put("name", name);
            res.put("kind", snap.optString("kind", "full"));
            res.put("at", snap.optLong("at", snapshotAtOf(f)));
            res.put("title", snap.optString("title", ""));
            res.put("status", snap.optString("status", "draft"));
            res.put("words", snap.optInt("words", countWords(content)));
            res.put("content", content);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    /**
     * B13：保存箱恢复演练。
     * 按 chapterId 演练单章（传空时扫描全库所有快照章节）：
     * 1) 解析元信息与增量/引用链还原完整正文；
     * 2) 校验 SHA-256（v2 必有）；
     * 3) 在隔离临时目录 _drill_tmp 完成一次章节 JSON 序列化写入+读回比对，随后清理临时区；
     * 绝不修改任何真实章节正文、索引或既有快照。
     */
    public synchronized JSONObject snapRestoreDrill(String chapterId) {
        long t0 = System.currentTimeMillis();
        JSONObject out = new JSONObject();
        JSONArray reportItems = new JSONArray();
        List<String> targetChapters = new ArrayList<>();
        String scope = chapterId == null ? "" : chapterId.trim();
        if (!scope.isEmpty()) {
            targetChapters.add(scope);
        } else if (snapshotsDir != null && snapshotsDir.exists() && snapshotsDir.isDirectory()) {
            File[] dirs = snapshotsDir.listFiles();
            if (dirs != null) {
                java.util.Arrays.sort(dirs, new Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        return a.getName().compareTo(b.getName());
                    }
                });
                for (File d : dirs) {
                    if (d != null && d.isDirectory() && !"_drill_tmp".equals(d.getName())) {
                        targetChapters.add(d.getName());
                    }
                }
            }
        }

        int totalSnapshots = 0;
        int passedCount = 0;
        int failedCount = 0;
        long totalBytes = 0L;
        File drillTmpDir = new File(snapshotsDir, "_drill_tmp");
        try {
            AtomicFileOps.ensureDir(drillTmpDir);
            for (String cid : targetChapters) {
                File[] files = listSnapshotFiles(cid);
                for (File f : files) {
                    if (f == null || !f.isFile()) continue;
                    totalSnapshots++;
                    totalBytes += Math.max(0L, f.length());
                    JSONObject item = new JSONObject();
                    boolean pass = false;
                    boolean shaMatch = false;
                    boolean tempRoundtripOk = false;
                    String reason = "";
                    String chTitle = "";
                    String kind = "unknown";
                    long at = snapshotAtOf(f);
                    int words = 0;
                    try {
                        JSONObject meta = readSnapshotFile(f, cid);
                        if (meta == null) {
                            reason = "快照元信息无法读取或 JSON 解析失败";
                        } else {
                            kind = meta.optString("kind", "");
                            if (kind.isEmpty()) kind = "full";
                            chTitle = meta.optString("title", "");
                            at = meta.optLong("at", at);
                            String resolved = resolveSnapshotContent(f, cid, new HashSet<String>(), 0);
                            if (resolved == null) {
                                reason = "增量链基准缺失或校验失败，无法还原";
                            } else {
                                words = countWords(resolved);
                                String expectedSha = meta.optString("sha256", "");
                                String actualSha = sha256Hex(resolved);
                                shaMatch = expectedSha.isEmpty() || expectedSha.equals(actualSha);
                                File tmpFile = new File(drillTmpDir, "drill_" + totalSnapshots + ".json");
                                JSONObject simObj = new JSONObject();
                                simObj.put("id", cid);
                                simObj.put("title", chTitle);
                                simObj.put("words", words);
                                simObj.put("content", resolved);
                                AtomicFileOps.atomicWriteUtf8(tmpFile, simObj.toString());
                                if (tmpFile.isFile()) {
                                    String backRaw = new String(AtomicFileOps.readAllBytes(tmpFile), StandardCharsets.UTF_8);
                                    JSONObject backObj = new JSONObject(backRaw);
                                    tempRoundtripOk = resolved.equals(backObj.optString("content", null));
                                    AtomicFileOps.deleteWithBak(tmpFile);
                                }
                                if (shaMatch && tempRoundtripOk) {
                                    pass = true;
                                    reason = "还原与临时区回写校验通过";
                                } else if (!shaMatch) {
                                    reason = "SHA-256 校验不一致";
                                } else {
                                    reason = "临时区回写比对不一致";
                                }
                            }
                        }
                    } catch (Throwable ex) {
                        reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                    }
                    if (pass) passedCount++;
                    else failedCount++;
                    if (reportItems.length() < 80) {
                        try {
                            item.put("chapterId", cid);
                            item.put("chapterTitle", chTitle);
                            item.put("name", f.getName());
                            item.put("at", at);
                            item.put("kind", kind);
                            item.put("words", words);
                            item.put("pass", pass);
                            item.put("shaMatch", shaMatch);
                            item.put("tempRoundtripOk", tempRoundtripOk);
                            item.put("reason", reason);
                            reportItems.put(item);
                        } catch (JSONException ignored) {
                        }
                    }
                }
            }
            out.put("ok", true);
            out.put("dryRun", true);
            out.put("mutatedRealData", false);
            out.put("scopedChapterId", scope);
            out.put("chaptersChecked", targetChapters.size());
            out.put("totalSnapshots", totalSnapshots);
            out.put("passedCount", passedCount);
            out.put("failedCount", failedCount);
            out.put("totalBytes", totalBytes);
            out.put("elapsedMs", Math.max(0L, System.currentTimeMillis() - t0));
            out.put("reportItems", reportItems);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("dryRun", true);
                out.put("mutatedRealData", false);
                out.put("msg", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            } catch (JSONException ignored) {
            }
        } finally {
            try {
                if (drillTmpDir.exists()) {
                    File[] leftovers = drillTmpDir.listFiles();
                    if (leftovers != null) {
                        for (File lf : leftovers) {
                            if (lf != null && lf.isFile()) {
                                //noinspection ResultOfMethodCallIgnored
                                lf.delete();
                            }
                        }
                    }
                    //noinspection ResultOfMethodCallIgnored
                    drillTmpDir.delete();
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 彻底删除某章时连带清掉它的快照目录。 */
    public synchronized void purgeSnapshotsForChapter(String chapterId) {
        if (readonly || chapterId == null || chapterId.isEmpty()) return;
        File dir = snapshotDirOf(chapterId);
        if (!dir.exists()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    File[] sub = f.listFiles();
                    if (sub != null) for (File s : sub) AtomicFileOps.deleteWithBak(s);
                }
                AtomicFileOps.deleteWithBak(f);
            }
        }
        if (!dir.delete()) {
            AtomicFileOps.writeWarnLog(rootDir, "SNAPSHOT_PURGE", "快照目录未能删除: " + dir.getAbsolutePath());
        }
    }

    public synchronized JSONObject sGet(String store, String key) throws JSONException {
        if ("meta".equals(store)) {
            JSONObject meta = indexState.optJSONObject("meta");
            if (meta == null || !meta.has(key)) return null;
            JSONObject wrapper = new JSONObject();
            wrapper.put("k", key);
            wrapper.put("v", meta.get(key));
            return wrapper;
        }
        if ("books".equals(store)) {
            JSONObject b = findBookById(key);
            if (b != null && b.optLong("deletedAt", 0) <= 0) return b;
            return null;
        }
        if ("chapters".equals(store)) {
            JSONObject full = readChapterFile(key);
            if (full != null && full.optLong("deletedAt", 0) <= 0) {
                JSONObject b = findBookById(full.optString("bookId", ""));
                if (b == null || b.optLong("deletedAt", 0) <= 0) return full;
            }
            return null;
        }
        return null;
    }

    /** 查找章节当前所在分片及下标，返回值：[shardId, indexInShard]，未找到返回 null。 */
    private Object[] locateChapterInShards(JSONObject book, String chapterId) {
        if (book == null || chapterId == null || chapterId.isEmpty()) return null;
        String bookId = book.optString("id", "");
        String cachedShard = chapterShardCache.get(chapterId);
        if (cachedShard != null) {
            JSONObject sObj = readShardObj(bookId, cachedShard);
            JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject cm = arr.optJSONObject(i);
                    if (cm != null && chapterId.equals(cm.optString("id", ""))) {
                        return new Object[]{cachedShard, i, sObj};
                    }
                }
            }
        }
        JSONArray shards = book.optJSONArray("shards");
        if (shards == null) return null;
        for (int si = 0; si < shards.length(); si++) {
            String sid = shards.optString(si, "");
            if (sid.equals(cachedShard)) continue;
            JSONObject sObj = readShardObj(bookId, sid);
            JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject cm = arr.optJSONObject(i);
                    if (cm != null && chapterId.equals(cm.optString("id", ""))) {
                        chapterShardCache.put(chapterId, sid);
                        return new Object[]{sid, i, sObj};
                    }
                }
            }
        }
        return null;
    }

    public synchronized JSONObject sPut(String store, JSONObject value) {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
                res.put("msg", loadError != null ? loadError : "只读安全模式：禁止写入");
            } catch (JSONException ignored) {
            }
            return res;
        }
        try {
            if ("books".equals(store)) {
                String id = value.optString("id", "");
                if (id.isEmpty()) throw new IllegalArgumentException("book id empty");
                JSONArray books = indexState.optJSONArray("books");
                if (books == null) books = new JSONArray();
                boolean replaced = false;
                boolean structural = false;
                for (int i = 0; i < books.length(); i++) {
                    JSONObject b = books.optJSONObject(i);
                    if (b != null && id.equals(b.optString("id", ""))) {
                        JSONObject merged = new JSONObject(value.toString());
                        // 强制保留磁盘端维护的分片列表与摘要字段（防止前端旧内存副本覆盖分片汇总）
                        if (b.has("shards")) merged.put("shards", b.get("shards"));
                        if (b.has("chaptersCount")) merged.put("chaptersCount", b.getInt("chaptersCount"));
                        if (b.has("words")) merged.put("words", b.getLong("words"));
                        if (b.has("boxCount")) merged.put("boxCount", b.getInt("boxCount"));
                        if (b.has("draftCount")) merged.put("draftCount", b.getInt("draftCount"));
                        if (b.has("deletedCount")) merged.put("deletedCount", b.getInt("deletedCount"));
                        if (b.has("maxSeq")) merged.put("maxSeq", b.getInt("maxSeq"));

                        long existingDel = b.optLong("deletedAt", 0);
                        if (existingDel > 0 && merged.optLong("deletedAt", 0) <= 0) {
                            merged.put("deletedAt", existingDel);
                            if (b.has("deleteReason")) {
                                merged.put("deleteReason", b.optString("deleteReason", "user"));
                            }
                        }
                        books.put(i, merged);
                        value = merged;
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) {
                    ensureBookSummaryFields(value);
                    books.put(value);
                    structural = true;
                }
                indexState.put("books", books);
                saveIndex(structural);
                res.put("bookSummary", value);
            } else if ("chapters".equals(store)) {
                String id = value.optString("id", "");
                if (id.isEmpty()) throw new IllegalArgumentException("chapter id empty");
                JSONObject toWrite = new JSONObject(value.toString());
                // 若前端仅懒加载了元数据（未传 content）进行改名/移动，合并磁盘已有正文防止覆盖清空
                if (!toWrite.has("content")) {
                    JSONObject diskCh = readChapterFile(id);
                    if (diskCh != null && diskCh.has("content")) {
                        toWrite.put("content", diskCh.get("content"));
                    }
                }
                int words = toWrite.has("content")
                        ? countWords(toWrite.optString("content", ""))
                        : toWrite.optInt("words", 0);
                writeChapterFile(toWrite);

                String bookId = toWrite.optString("bookId", "");
                JSONObject book = findBookById(bookId);
                if (book != null) {
                    ensureBookSummaryFields(book);
                    JSONObject newMeta = extractChapterMeta(toWrite, words);
                    Object[] loc = locateChapterInShards(book, id);
                    boolean structural = false;
                    if (loc != null) {
                        String sid = (String) loc[0];
                        int idx = (Integer) loc[1];
                        JSONObject sObj = (JSONObject) loc[2];
                        JSONArray arr = sObj.optJSONArray("chapters");
                        JSONObject prevMeta = arr.optJSONObject(idx);
                        if (prevMeta != null && prevMeta.optLong("deletedAt", 0) > 0 && newMeta.optLong("deletedAt", 0) <= 0) {
                            newMeta.put("deletedAt", prevMeta.optLong("deletedAt", 0));
                            if (prevMeta.has("deleteReason")) newMeta.put("deleteReason", prevMeta.optString("deleteReason", "user"));
                        }
                        arr.put(idx, newMeta);
                        writeShardFile(bookId, sid, arr);
                        applyBookSummaryDelta(book, prevMeta, newMeta);
                        String prevStatus = prevMeta == null ? "" : prevMeta.optString("status", "");
                        if (!prevStatus.equals(newMeta.optString("status", ""))) structural = true;
                    } else {
                        JSONArray shards = book.optJSONArray("shards");
                        if (shards == null) {
                            shards = new JSONArray();
                            book.put("shards", shards);
                        }
                        String targetSid;
                        JSONArray targetArr;
                        if (shards.length() == 0) {
                            targetSid = formatShardId(1);
                            shards.put(targetSid);
                            targetArr = new JSONArray();
                        } else {
                            targetSid = shards.optString(shards.length() - 1, "0001");
                            JSONObject tailObj = readShardObj(bookId, targetSid);
                            targetArr = tailObj == null ? new JSONArray() : tailObj.optJSONArray("chapters");
                            if (targetArr == null) targetArr = new JSONArray();
                            if (targetArr.length() >= SHARD_SIZE) {
                                int nextNum = Math.max(shards.length() + 1, parseShardNum(targetSid) + 1);
                                targetSid = formatShardId(nextNum);
                                shards.put(targetSid);
                                targetArr = new JSONArray();
                            }
                        }
                        targetArr.put(newMeta);
                        writeShardFile(bookId, targetSid, targetArr);
                        chapterShardCache.put(id, targetSid);
                        applyBookSummaryDelta(book, null, newMeta);
                        structural = true;
                    }
                    saveIndex(structural);
                    res.put("bookSummary", book);
                }
            } else if ("meta".equals(store)) {
                String k = value.optString("k", "");
                if (k.isEmpty()) throw new IllegalArgumentException("meta key empty");
                if ("importRollback".equals(k)) {
                    if (value.has("v") && value.opt("v") instanceof JSONObject) {
                        AtomicFileOps.atomicWriteUtf8(rollbackFile, slimRollbackSummary(value.getJSONObject("v")).toString());
                    } else {
                        AtomicFileOps.deleteWithBak(rollbackFile);
                    }
                    res.put("ok", true);
                    return res;
                }
                JSONObject meta = indexState.optJSONObject("meta");
                if (meta == null) {
                    meta = new JSONObject();
                    indexState.put("meta", meta);
                }
                if (value.has("v")) {
                    meta.put(k, value.get("v"));
                } else {
                    meta.remove(k);
                }
                saveIndex(false);
            }
            res.put("ok", true);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    public synchronized JSONObject sDel(String store, String key, String reason) {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
                res.put("msg", loadError != null ? loadError : "只读安全模式：禁止删除");
            } catch (JSONException ignored) {
            }
            return res;
        }
        long now = System.currentTimeMillis();
        String rsn = (reason == null || reason.isEmpty()) ? "user" : reason;
        try {
            if ("books".equals(store)) {
                JSONObject book = findBookById(key);
                if (book != null) {
                    book.put("deletedAt", now);
                    book.put("deleteReason", rsn);
                    JSONArray shards = book.optJSONArray("shards");
                    if (shards != null) {
                        for (int si = 0; si < shards.length(); si++) {
                            String sid = shards.optString(si, "");
                            JSONObject sObj = readShardObj(key, sid);
                            JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
                            if (arr == null) continue;
                            boolean shardChanged = false;
                            for (int j = 0; j < arr.length(); j++) {
                                JSONObject cm = arr.optJSONObject(j);
                                if (cm != null && cm.optLong("deletedAt", 0) <= 0) {
                                    cm.put("deletedAt", now);
                                    cm.put("deleteReason", rsn);
                                    shardChanged = true;
                                    String cid = cm.optString("id", "");
                                    try {
                                        JSONObject full = readChapterFile(cid);
                                        if (full != null) {
                                            full.put("deletedAt", now);
                                            full.put("deleteReason", rsn);
                                            writeChapterFile(full);
                                        }
                                    } catch (Exception ignored) {
                                    }
                                }
                            }
                            if (shardChanged) writeShardFile(key, sid, arr);
                        }
                    }
                    recomputeBookSummaryFromShards(book);
                }
                saveIndex(true);
            } else if ("chapters".equals(store)) {
                JSONObject full = readChapterFile(key);
                String bookId = full == null ? "" : full.optString("bookId", "");
                if (bookId.isEmpty()) {
                    // 兜底在各书中查找
                    JSONArray books = indexState.optJSONArray("books");
                    if (books != null) {
                        for (int i = 0; i < books.length(); i++) {
                            JSONObject b = books.optJSONObject(i);
                            if (b != null && locateChapterInShards(b, key) != null) {
                                bookId = b.optString("id", "");
                                break;
                            }
                        }
                    }
                }
                if (full != null) {
                    full.put("deletedAt", now);
                    full.put("deleteReason", rsn);
                    writeChapterFile(full);
                }
                JSONObject book = findBookById(bookId);
                if (book != null) {
                    Object[] loc = locateChapterInShards(book, key);
                    if (loc != null) {
                        String sid = (String) loc[0];
                        int idx = (Integer) loc[1];
                        JSONObject sObj = (JSONObject) loc[2];
                        JSONArray arr = sObj.optJSONArray("chapters");
                        JSONObject prev = arr.optJSONObject(idx);
                        JSONObject next = new JSONObject(prev.toString());
                        next.put("deletedAt", now);
                        next.put("deleteReason", rsn);
                        arr.put(idx, next);
                        writeShardFile(bookId, sid, arr);
                        applyBookSummaryDelta(book, prev, next);
                    }
                    res.put("bookSummary", book);
                }
                saveIndex(true);
            } else if ("meta".equals(store)) {
                if ("importRollback".equals(key)) {
                    AtomicFileOps.deleteWithBak(rollbackFile);
                } else {
                    JSONObject meta = indexState.optJSONObject("meta");
                    if (meta != null) {
                        meta.remove(key);
                        saveIndex(false);
                    }
                }
            }
            res.put("ok", true);
            res.put("recycleCount", countRecycleItems());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    private static JSONArray slimRollbackBooks(JSONArray books) throws JSONException {
        JSONArray out = new JSONArray();
        if (books == null) return out;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b == null || b.optLong("deletedAt", 0) > 0) continue;
            JSONObject sb = new JSONObject();
            sb.put("id", b.optString("id", ""));
            sb.put("title", b.optString("title", "未命名"));
            sb.put("chaptersCount", b.optInt("chaptersCount", b.optInt("chapterCount", 0)));
            out.put(sb);
        }
        return out;
    }

    private static JSONObject slimRollbackSummary(JSONObject src) throws JSONException {
        JSONObject out = new JSONObject();
        if (src == null) return out;
        out.put("at", src.optLong("at", 0));
        JSONArray slimBooks = slimRollbackBooks(src.optJSONArray("books"));
        int cnt = slimBooks.length();
        if (cnt == 0 && src.optInt("booksCount", 0) > 0) cnt = src.optInt("booksCount", 0);
        out.put("booksCount", cnt);
        out.put("books", slimBooks);
        return out;
    }

    /** 在不执行 JSONObject.toString() 分配大内存的前提下估算 UTF-8 字节大小，用于桥回传 8MB 护栏。 */
    public static long estimateJsonUtf8Bytes(Object obj) {
        if (obj == null || obj == JSONObject.NULL) return 4L;
        if (obj instanceof Boolean) return 5L;
        if (obj instanceof Number) return 20L;
        if (obj instanceof String) {
            String s = (String) obj;
            long bytes = 2L;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < 0x80) {
                    bytes += (c == '"' || c == '\\' || c < 0x20) ? 2L : 1L;
                } else if (c < 0x800) {
                    bytes += 2L;
                } else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                    bytes += 4L;
                    i++;
                } else {
                    bytes += 3L;
                }
            }
            return bytes;
        }
        if (obj instanceof JSONObject) {
            JSONObject jo = (JSONObject) obj;
            long total = 2L;
            java.util.Iterator<String> keys = jo.keys();
            boolean first = true;
            while (keys.hasNext()) {
                String k = keys.next();
                if (!first) total += 1L;
                first = false;
                total += estimateJsonUtf8Bytes(k) + 1L + estimateJsonUtf8Bytes(jo.opt(k));
            }
            return total;
        }
        if (obj instanceof JSONArray) {
            JSONArray ja = (JSONArray) obj;
            long total = 2L;
            for (int i = 0; i < ja.length(); i++) {
                if (i > 0) total += 1L;
                total += estimateJsonUtf8Bytes(ja.opt(i));
            }
            return total;
        }
        return estimateJsonUtf8Bytes(String.valueOf(obj));
    }

    public synchronized JSONObject saveImportRollback() {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
                res.put("msg", loadError != null ? loadError : "只读安全模式");
            } catch (JSONException ignored) {
            }
            return res;
        }
        try {
            JSONObject rb = new JSONObject();
            rb.put("at", System.currentTimeMillis());
            JSONArray activeBooks = getActiveBooks();
            JSONArray slimBooks = slimRollbackBooks(activeBooks);
            rb.put("booksCount", slimBooks.length());
            rb.put("books", slimBooks);
            JSONArray activeIds = new JSONArray();
            JSONArray books = indexState.optJSONArray("books");
            if (books != null) {
                for (int i = 0; i < books.length(); i++) {
                    JSONObject b = books.optJSONObject(i);
                    if (b == null || b.optLong("deletedAt", 0) > 0) continue;
                    String bid = b.optString("id", "");
                    JSONArray shards = b.optJSONArray("shards");
                    if (shards == null) continue;
                    for (int si = 0; si < shards.length(); si++) {
                        JSONObject sObj = readShardObj(bid, shards.optString(si, ""));
                        JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
                        if (arr == null) continue;
                        for (int j = 0; j < arr.length(); j++) {
                            JSONObject cm = arr.optJSONObject(j);
                            if (cm != null && cm.optLong("deletedAt", 0) <= 0) {
                                activeIds.put(cm.optString("id", ""));
                            }
                        }
                    }
                }
            }
            if (activeIds.length() <= 30000) {
                rb.put("chapterIds", activeIds);
            }
            String rbStr = rb.toString();
            if (rbStr.getBytes(StandardCharsets.UTF_8).length > MAX_ROLLBACK_BYTES) {
                // 超出 2MB 时裁掉 chapterIds，严格保持摘要形态
                rb.remove("chapterIds");
                rbStr = rb.toString();
            }
            AtomicFileOps.atomicWriteUtf8(rollbackFile, rbStr);
            res.put("ok", true);
            res.put("booksCount", slimBooks.length());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    public synchronized JSONObject restoreImportRollback() {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
            } catch (JSONException ignored) {
            }
            return res;
        }
        try {
            if (!rollbackFile.exists() || !rollbackFile.isFile()) {
                res.put("ok", false);
                res.put("msg", "没有可用的回滚快照");
                return res;
            }
            long rbBytes = rollbackFile.length();
            if (rbBytes > MAX_ROLLBACK_BYTES) {
                AtomicFileOps.writeWarnLog(rootDir, "ROLLBACK_SKIPPED",
                        "restoreImportRollback 跳过过大 rollback.json（" + rbBytes + " 字节）");
                res.put("ok", false);
                res.put("msg", "回滚快照过大（" + rbBytes + " 字节），已拒绝加载以防内存溢出");
                return res;
            }
            String raw = AtomicFileOps.stripUtf8Bom(
                    new String(AtomicFileOps.readAllBytes(rollbackFile), StandardCharsets.UTF_8));
            JSONObject rb = new JSONObject(raw);
            if (rb.has("chapters")) {
                return replaceLibrary(rb.getJSONArray("books"), rb.getJSONArray("chapters"));
            }
            JSONArray prevBooks = rb.optJSONArray("books");
            JSONArray prevChIds = rb.optJSONArray("chapterIds");
            Set<String> keepChIds = new HashSet<>();
            if (prevChIds != null) {
                for (int i = 0; i < prevChIds.length(); i++) {
                    keepChIds.add(prevChIds.optString(i, ""));
                }
            }
            JSONArray rebuilt = new JSONArray();
            Map<String, List<JSONObject>> byBook = new LinkedHashMap<>();
            if (prevBooks != null) {
                for (int i = 0; i < prevBooks.length(); i++) {
                    JSONObject b = prevBooks.optJSONObject(i);
                    if (b != null) byBook.put(b.optString("id", ""), new ArrayList<JSONObject>());
                }
            }
            for (String cid : keepChIds) {
                JSONObject full = readChapterFile(cid);
                if (full == null || full.optLong("deletedAt", 0) > 0) continue;
                String bid = full.optString("bookId", "");
                List<JSONObject> list = byBook.get(bid);
                if (list != null) {
                    list.add(extractChapterMeta(full, countWords(full.optString("content", ""))));
                }
            }
            chapterShardCache.clear();
            if (prevBooks != null) {
                for (int i = 0; i < prevBooks.length(); i++) {
                    JSONObject b = prevBooks.optJSONObject(i);
                    if (b == null) continue;
                    JSONObject nb = new JSONObject(b.toString());
                    List<JSONObject> list = byBook.get(nb.optString("id", ""));
                    if (list == null) list = new ArrayList<>();
                    writeAllShardsAndSummarizeBook(nb, list);
                    rebuilt.put(nb);
                }
            }
            // 保留回收站中的书
            JSONArray oldBooks = indexState.optJSONArray("books");
            if (oldBooks != null) {
                for (int i = 0; i < oldBooks.length(); i++) {
                    JSONObject ob = oldBooks.optJSONObject(i);
                    if (ob != null && ob.optLong("deletedAt", 0) > 0) rebuilt.put(ob);
                }
            }
            indexState.put("books", rebuilt);
            saveIndex(true);
            AtomicFileOps.deleteWithBak(rollbackFile);
            res.put("ok", true);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    public synchronized JSONObject replaceLibrary(JSONArray newBooks, JSONArray newChapters) {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
                res.put("msg", loadError != null ? loadError : "只读安全模式：禁止覆盖");
            } catch (JSONException ignored) {
            }
            return res;
        }
        try {
            JSONArray nextBooks = new JSONArray();
            Map<String, List<JSONObject>> byBook = new LinkedHashMap<>();

            for (int i = 0; i < newBooks.length(); i++) {
                JSONObject b = new JSONObject(newBooks.getJSONObject(i).toString());
                b.remove("deletedAt");
                b.remove("deleteReason");
                String bid = b.optString("id", "");
                if (!bid.isEmpty()) byBook.put(bid, new ArrayList<JSONObject>());
                nextBooks.put(b);
            }

            Set<String> newIds = new HashSet<>();
            for (int i = 0; i < newChapters.length(); i++) {
                JSONObject ch = new JSONObject(newChapters.getJSONObject(i).toString());
                ch.remove("deletedAt");
                ch.remove("deleteReason");
                String id = ch.optString("id", "");
                if (id.isEmpty()) continue;
                newIds.add(id);
                writeChapterFile(ch, true);
                String bid = ch.optString("bookId", "");
                List<JSONObject> list = byBook.get(bid);
                if (list != null) {
                    list.add(extractChapterMeta(ch, countWords(ch.optString("content", ""))));
                }
            }

            // 清理未被替换的旧活跃章文件，保留回收站中的书与章
            JSONArray oldBooks = indexState.optJSONArray("books");
            if (oldBooks != null) {
                for (int i = 0; i < oldBooks.length(); i++) {
                    JSONObject ob = oldBooks.optJSONObject(i);
                    if (ob == null) continue;
                    String obid = ob.optString("id", "");
                    boolean oldDeleted = ob.optLong("deletedAt", 0) > 0;
                    JSONArray oldShards = ob.optJSONArray("shards");
                    List<JSONObject> deletedChaptersOfActiveBook = new ArrayList<>();
                    if (oldShards != null) {
                        for (int si = 0; si < oldShards.length(); si++) {
                            JSONObject sObj = readShardObj(obid, oldShards.optString(si, ""));
                            JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
                            if (arr == null) continue;
                            for (int j = 0; j < arr.length(); j++) {
                                JSONObject cm = arr.optJSONObject(j);
                                if (cm == null) continue;
                                String cid = cm.optString("id", "");
                                if (cm.optLong("deletedAt", 0) > 0 && !newIds.contains(cid)) {
                                    if (!oldDeleted && byBook.containsKey(obid)) {
                                        deletedChaptersOfActiveBook.add(cm);
                                    }
                                } else if (!newIds.contains(cid)) {
                                    AtomicFileOps.deleteWithBak(chapterFile(cid));
                                }
                            }
                        }
                    }
                    if (!deletedChaptersOfActiveBook.isEmpty()) {
                        byBook.get(obid).addAll(deletedChaptersOfActiveBook);
                    }
                    if (oldDeleted) {
                        nextBooks.put(ob);
                    } else if (!byBook.containsKey(obid)) {
                        deleteBookMetaDir(obid);
                    }
                }
            }

            chapterShardCache.clear();
            for (int i = 0; i < nextBooks.length(); i++) {
                JSONObject nb = nextBooks.optJSONObject(i);
                if (nb == null || nb.optLong("deletedAt", 0) > 0) continue;
                String bid = nb.optString("id", "");
                List<JSONObject> chs = byBook.get(bid);
                if (chs == null) chs = new ArrayList<>();
                writeAllShardsAndSummarizeBook(nb, chs);
            }

            indexState.put("books", nextBooks);
            saveIndex(true);
            res.put("ok", true);
            res.put("books", getActiveBooks());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    /**
     * 追加合并导入（支持分批多次调用）：保留现有书库与已有分片，按 bookId 追加到尾部分片（满 1000 章自动开新分片）。
     */
    public synchronized JSONObject appendLibrary(JSONArray addBooks, JSONArray addChapters) {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
                res.put("msg", loadError != null ? loadError : "只读安全模式：禁止导入");
            } catch (JSONException ignored) {
            }
            return res;
        }
        try {
            JSONArray books = indexState.optJSONArray("books");
            if (books == null) books = new JSONArray();

            Map<String, JSONObject> bookMap = new LinkedHashMap<>();
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b != null) bookMap.put(b.optString("id", ""), b);
            }

            if (addBooks != null) {
                for (int i = 0; i < addBooks.length(); i++) {
                    JSONObject rawB = addBooks.optJSONObject(i);
                    if (rawB == null) continue;
                    String bid = rawB.optString("id", "");
                    if (bid.isEmpty() || bookMap.containsKey(bid)) continue;
                    JSONObject b = new JSONObject(rawB.toString());
                    b.remove("deletedAt");
                    b.remove("deleteReason");
                    ensureBookSummaryFields(b);
                    books.put(b);
                    bookMap.put(bid, b);
                }
            }

            // 先写所有章正文文件，并按 bookId 分组新章元数据
            Map<String, List<JSONObject>> newMetaByBook = new LinkedHashMap<>();
            if (addChapters != null) {
                for (int i = 0; i < addChapters.length(); i++) {
                    JSONObject rawC = addChapters.optJSONObject(i);
                    if (rawC == null) continue;
                    JSONObject ch = new JSONObject(rawC.toString());
                    ch.remove("deletedAt");
                    ch.remove("deleteReason");
                    String id = ch.optString("id", "");
                    String bid = ch.optString("bookId", "");
                    if (id.isEmpty() || bid.isEmpty()) continue;
                    writeChapterFile(ch, true);
                    int w = countWords(ch.optString("content", ""));
                    JSONObject cm = extractChapterMeta(ch, w);
                    List<JSONObject> list = newMetaByBook.get(bid);
                    if (list == null) {
                        list = new ArrayList<>();
                        newMetaByBook.put(bid, list);
                    }
                    list.add(cm);
                }
            }

            // 逐本书追加到尾部分片（O(本批书数 + 尾片写入)，不重读前面已完成分片！）
            for (Map.Entry<String, List<JSONObject>> entry : newMetaByBook.entrySet()) {
                String bid = entry.getKey();
                List<JSONObject> incoming = entry.getValue();
                JSONObject book = bookMap.get(bid);
                if (book == null) continue;
                ensureBookSummaryFields(book);

                JSONArray shards = book.optJSONArray("shards");
                if (shards == null) {
                    shards = new JSONArray();
                    book.put("shards", shards);
                }

                String curShardId;
                JSONArray curArr;
                if (shards.length() == 0) {
                    curShardId = formatShardId(1);
                    shards.put(curShardId);
                    curArr = new JSONArray();
                } else {
                    curShardId = shards.optString(shards.length() - 1, "0001");
                    JSONObject tailObj = readShardObj(bid, curShardId);
                    curArr = tailObj == null ? new JSONArray() : tailObj.optJSONArray("chapters");
                    if (curArr == null) curArr = new JSONArray();
                }

                int addedActive = 0;
                long addedWords = 0;
                int addedBox = 0;
                int addedDraft = 0;
                int maxSeq = book.optInt("maxSeq", 0);

                for (JSONObject cm : incoming) {
                    if (curArr.length() >= SHARD_SIZE) {
                        writeShardFile(bid, curShardId, curArr);
                        int nextNum = Math.max(shards.length() + 1, parseShardNum(curShardId) + 1);
                        curShardId = formatShardId(nextNum);
                        shards.put(curShardId);
                        curArr = new JSONArray();
                    }
                    curArr.put(cm);
                    chapterShardCache.put(cm.optString("id", ""), curShardId);
                    addedActive++;
                    addedWords += Math.max(0, cm.optInt("words", 0));
                    if ("done".equals(cm.optString("status", "draft"))) addedBox++;
                    else addedDraft++;
                    int seq = cm.optInt("seq", 0);
                    if (seq > maxSeq) maxSeq = seq;
                }
                writeShardFile(bid, curShardId, curArr);

                book.put("chaptersCount", book.optInt("chaptersCount", 0) + addedActive);
                book.put("words", book.optLong("words", 0L) + addedWords);
                book.put("boxCount", book.optInt("boxCount", 0) + addedBox);
                book.put("draftCount", book.optInt("draftCount", 0) + addedDraft);
                book.put("maxSeq", maxSeq);
            }

            indexState.put("books", books);
            saveIndex(true);
            res.put("ok", true);
            res.put("books", getActiveBooks());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    public synchronized JSONObject listRecycle() throws JSONException {
        JSONArray bks = new JSONArray();
        JSONArray chs = new JSONArray();
        JSONArray books = indexState.optJSONArray("books");
        if (books != null) {
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b == null) continue;
                String bid = b.optString("id", "");
                boolean bookDeleted = b.optLong("deletedAt", 0) > 0;
                if (!bookDeleted && b.optInt("deletedCount", 0) <= 0) continue;

                int nonEvictDeleted = 0;
                JSONArray shards = b.optJSONArray("shards");
                if (shards != null) {
                    for (int si = 0; si < shards.length(); si++) {
                        JSONObject sObj = readShardObj(bid, shards.optString(si, ""));
                        JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
                        if (arr == null) continue;
                        for (int j = 0; j < arr.length(); j++) {
                            JSONObject cm = arr.optJSONObject(j);
                            if (cm == null) continue;
                            if (cm.optLong("deletedAt", 0) > 0) {
                                if (bookDeleted) {
                                    if (!"evict".equals(cm.optString("deleteReason", ""))) nonEvictDeleted++;
                                } else {
                                    chs.put(cm);
                                }
                            }
                        }
                    }
                }
                if (bookDeleted) {
                    JSONObject copy = new JSONObject(b.toString());
                    copy.put("chapterCount", nonEvictDeleted);
                    bks.put(copy);
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("books", bks);
        out.put("chapters", chs);
        return out;
    }

    public synchronized JSONObject restoreRecycle(String kind, String id) {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
            } catch (JSONException ignored) {
            }
            return res;
        }
        try {
            if ("book".equals(kind)) {
                JSONObject book = findBookById(id);
                if (book != null) {
                    book.remove("deletedAt");
                    book.remove("deleteReason");
                    JSONArray shards = book.optJSONArray("shards");
                    if (shards != null) {
                        for (int si = 0; si < shards.length(); si++) {
                            String sid = shards.optString(si, "");
                            JSONObject sObj = readShardObj(id, sid);
                            JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
                            if (arr == null) continue;
                            boolean shardChanged = false;
                            for (int j = 0; j < arr.length(); j++) {
                                JSONObject cm = arr.optJSONObject(j);
                                if (cm != null && cm.optLong("deletedAt", 0) > 0
                                        && !"evict".equals(cm.optString("deleteReason", ""))) {
                                    cm.remove("deletedAt");
                                    cm.remove("deleteReason");
                                    shardChanged = true;
                                    String cid = cm.optString("id", "");
                                    JSONObject full = readChapterFile(cid);
                                    if (full != null) {
                                        full.remove("deletedAt");
                                        full.remove("deleteReason");
                                        writeChapterFile(full);
                                    }
                                }
                            }
                            if (shardChanged) writeShardFile(id, sid, arr);
                        }
                    }
                    recomputeBookSummaryFromShards(book);
                }
                saveIndex(true);
            } else if ("chapter".equals(kind)) {
                JSONObject full = readChapterFile(id);
                String bookId = full == null ? "" : full.optString("bookId", "");
                if (bookId.isEmpty()) {
                    JSONArray books = indexState.optJSONArray("books");
                    if (books != null) {
                        for (int i = 0; i < books.length(); i++) {
                            JSONObject b = books.optJSONObject(i);
                            if (b != null && locateChapterInShards(b, id) != null) {
                                bookId = b.optString("id", "");
                                break;
                            }
                        }
                    }
                }
                if (full != null) {
                    full.remove("deletedAt");
                    full.remove("deleteReason");
                    writeChapterFile(full);
                }
                JSONObject book = findBookById(bookId);
                if (book != null) {
                    book.remove("deletedAt");
                    book.remove("deleteReason");
                    Object[] loc = locateChapterInShards(book, id);
                    if (loc != null) {
                        String sid = (String) loc[0];
                        int idx = (Integer) loc[1];
                        JSONObject sObj = (JSONObject) loc[2];
                        JSONArray arr = sObj.optJSONArray("chapters");
                        JSONObject prev = arr.optJSONObject(idx);
                        JSONObject next = new JSONObject(prev.toString());
                        next.remove("deletedAt");
                        next.remove("deleteReason");
                        arr.put(idx, next);
                        writeShardFile(bookId, sid, arr);
                        applyBookSummaryDelta(book, prev, next);
                    }
                }
                saveIndex(true);
            }
            res.put("ok", true);
            res.put("books", getActiveBooks());
            res.put("recycleCount", countRecycleItems());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    public synchronized JSONObject purgeRecycle(String kind, String id) {
        JSONObject res = new JSONObject();
        if (readonly) {
            try {
                res.put("ok", false);
                res.put("readonly", true);
            } catch (JSONException ignored) {
            }
            return res;
        }
        try {
            if ("book".equals(kind)) {
                JSONArray books = indexState.optJSONArray("books");
                JSONArray nextBooks = new JSONArray();
                if (books != null) {
                    for (int i = 0; i < books.length(); i++) {
                        JSONObject b = books.optJSONObject(i);
                        if (b == null) continue;
                        if (id.equals(b.optString("id", ""))) {
                            JSONArray shards = b.optJSONArray("shards");
                            if (shards != null) {
                                for (int si = 0; si < shards.length(); si++) {
                                    JSONObject sObj = readShardObj(id, shards.optString(si, ""));
                                    JSONArray arr = sObj == null ? null : sObj.optJSONArray("chapters");
                                    if (arr == null) continue;
                                    for (int j = 0; j < arr.length(); j++) {
                                        JSONObject cm = arr.optJSONObject(j);
                                        if (cm != null) {
                                            String cid = cm.optString("id", "");
                                            chapterShardCache.remove(cid);
                                            AtomicFileOps.deleteWithBak(chapterFile(cid));
                                            purgeSnapshotsForChapter(cid);
                                        }
                                    }
                                }
                            }
                            deleteBookMetaDir(id);
                        } else {
                            nextBooks.put(b);
                        }
                    }
                }
                indexState.put("books", nextBooks);
                saveIndex(true);
            } else if ("chapter".equals(kind)) {
                JSONObject full = readChapterFile(id);
                String bookId = full == null ? "" : full.optString("bookId", "");
                if (bookId.isEmpty()) {
                    JSONArray books = indexState.optJSONArray("books");
                    if (books != null) {
                        for (int i = 0; i < books.length(); i++) {
                            JSONObject b = books.optJSONObject(i);
                            if (b != null && locateChapterInShards(b, id) != null) {
                                bookId = b.optString("id", "");
                                break;
                            }
                        }
                    }
                }
                JSONObject book = findBookById(bookId);
                if (book != null) {
                    Object[] loc = locateChapterInShards(book, id);
                    if (loc != null) {
                        String sid = (String) loc[0];
                        int idx = (Integer) loc[1];
                        JSONObject sObj = (JSONObject) loc[2];
                        JSONArray arr = sObj.optJSONArray("chapters");
                        JSONObject prev = arr.optJSONObject(idx);
                        JSONArray kept = new JSONArray();
                        for (int j = 0; j < arr.length(); j++) {
                            if (j != idx) kept.put(arr.opt(j));
                        }
                        writeShardFile(bookId, sid, kept);
                        applyBookSummaryDelta(book, prev, null);
                    }
                }
                chapterShardCache.remove(id);
                AtomicFileOps.deleteWithBak(chapterFile(id));
                purgeSnapshotsForChapter(id);
                saveIndex(true);
            }
            res.put("ok", true);
            res.put("recycleCount", countRecycleItems());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return res;
    }

    public synchronized void setPending(JSONObject pend) throws IOException {
        if (readonly) throw new IOException("只读安全模式：禁止写入草稿");
        AtomicFileOps.atomicWriteUtf8(pendingFile, pend.toString());
    }

    public synchronized void clearPending() {
        if (readonly) return;
        AtomicFileOps.deleteWithBak(pendingFile);
    }

    public synchronized String buildDailyBackupJson(long nowMs) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("app", "写作台");
        out.put("version", 3);
        out.put("schemaVersion", CURRENT_SCHEMA_VERSION);
        out.put("at", nowMs);
        out.put("books", getActiveBooks());
        JSONArray chs = getActiveChapters();
        out.put("chapters", chs);
        JSONObject meta = indexState.optJSONObject("meta");
        JSONObject cfg = null;
        if (meta != null && meta.has("cfg")) {
            cfg = meta.optJSONObject("cfg");
            out.put("cfg", cfg);
        }
        // ── v1.4.17 H1：备份带上设定与伏笔（原始文本，格式不变）──
        boolean withMemory = true;
        boolean withKey = false;
        if (cfg != null) {
            if (cfg.has("backupWithMemory")) withMemory = cfg.optBoolean("backupWithMemory", true);
            if (cfg.has("backupWithKey")) withKey = cfg.optBoolean("backupWithKey", false);
        }
        if (withMemory) {
            JSONObject mem = new JSONObject();
            mem.put("categories", readMemoryRawText("categories.json"));
            mem.put("items", readMemoryRawText("items.jsonl"));
            mem.put("threads", readMemoryRawText("threads.jsonl"));
            out.put("memory", mem);
        }
        // ── v1.4.18 H4：可选带上 API Key（默认不带）──
        if (withKey) {
            JSONObject ai = new JSONObject();
            String key = readAiKey();
            if (!key.isEmpty()) {
                ai.put("key", key);
                ai.put("provider", cfg != null ? cfg.optString("aiProvider", "") : "");
                ai.put("baseUrl", cfg != null ? cfg.optString("aiBaseUrl", "") : "");
                ai.put("model", cfg != null ? cfg.optString("aiModel", "") : "");
                out.put("ai", ai);
            }
        }
        return chs.length() > 1000 ? out.toString() : out.toString(1);
    }

    /** 记忆目录：filesDir/memory（与 rootDir 同级的 memory 目录）。 */
    private File memoryDir() {
        File parent = rootDir.getAbsoluteFile().getParentFile();
        return parent == null ? rootDir : new File(parent, "memory");
    }

    /** 读记忆文件原始文本（一行一条的格式原样返回，不解析）。 */
    private String readMemoryRawText(String fileName) {
        try {
            File f = new File(memoryDir(), fileName);
            if (!f.exists() || !f.isFile()) return "";
            return new String(AtomicFileOps.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 读 AI Key（writer_data/ai/key.txt，与 WriterAiService 同位置）。 */
    private String readAiKey() {
        try {
            File f = new File(rootDir, "ai/key.txt");
            if (!f.exists() || !f.isFile()) return "";
            String raw = new String(AtomicFileOps.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8);
            return AtomicFileOps.stripUtf8Bom(raw).replace("\r", "").replace("\n", "").trim();
        } catch (Exception e) {
            return "";
        }
    }

    public synchronized String getLastAutoBackupYmd() {
        JSONObject meta = indexState.optJSONObject("meta");
        return meta == null ? "" : meta.optString("lastAutoBackupYmd", "");
    }

    public synchronized void setLastAutoBackupYmd(String ymd) {
        if (readonly) return;
        try {
            JSONObject meta = indexState.optJSONObject("meta");
            if (meta == null) {
                meta = new JSONObject();
                indexState.put("meta", meta);
            }
            meta.put("lastAutoBackupYmd", ymd);
            saveIndex(false);
        } catch (Exception ignored) {
        }
    }

    // ---------------- v1.4.0 P0-2：行内插图（独立 images/ 目录，章节 JSON 只存引用） ----------------

    /** 图片 id 走白名单：只允许 uuid 那种字母数字下划线短横，挡掉路径穿越。 */
    public static boolean isSafeImageId(String id) {
        if (id == null) return false;
        String v = id.trim();
        if (v.length() < 6 || v.length() > 64) return false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    /** 按 id 找现有图片文件（扩展名在落盘时定，读取时逐个试）。找不到返回 null。 */
    public synchronized File imageFile(String id) {
        if (!isSafeImageId(id)) return null;
        for (String ext : IMAGE_EXTS) {
            File f = new File(imagesDir, id.trim() + ext);
            if (f.exists() && f.isFile()) return f;
        }
        return null;
    }

    private static String fmtMb(long bytes) {
        return String.format(java.util.Locale.US, "%.2f MB", Math.max(0L, bytes) / (1024.0 * 1024.0));
    }

    private long[] measureImagesUsageLocked(File excludeFile) {
        long count = 0L;
        long total = 0L;
        if (imagesDir != null && imagesDir.exists() && imagesDir.isDirectory()) {
            File[] files = imagesDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f == null || !f.isFile()) continue;
                    String nm = f.getName();
                    if (nm.endsWith(".tmp") || nm.endsWith(".bak")) continue;
                    if (excludeFile != null && nm.equals(excludeFile.getName())) continue;
                    count++;
                    total += Math.max(0L, f.length());
                }
            }
        }
        return new long[]{count, total};
    }

    /** B12：统计当前插图库占用（张数、已用字节、单张上限 8 MB、总上限 128 MB、剩余可用）。 */
    public synchronized JSONObject imageStats() {
        JSONObject out = new JSONObject();
        try {
            long[] u = measureImagesUsageLocked(null);
            long count = u[0];
            long total = u[1];
            out.put("ok", true);
            out.put("count", count);
            out.put("totalBytes", total);
            out.put("singleMaxBytes", IMAGE_MAX_BYTES);
            out.put("totalMaxBytes", IMAGE_TOTAL_MAX_BYTES);
            out.put("remainBytes", Math.max(0L, IMAGE_TOTAL_MAX_BYTES - total));
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("msg", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /**
     * 落盘一张图：容量护栏（单张 <= 8 MB，总量 <= 128 MB）+ 原子写 + 判长度，失败返回 ok=false。
     * ext 只接受 IMAGE_EXTS 里的值，其它一律按 .jpg 处理。
     */
    public synchronized JSONObject saveImage(String id, String ext, byte[] bytes) {
        JSONObject out = new JSONObject();
        try {
            if (readonly) {
                out.put("ok", false);
                out.put("readonly", true);
                out.put("msg", loadError != null ? loadError : "只读安全模式：禁止写入插图");
                return out;
            }
            if (!isSafeImageId(id)) {
                out.put("ok", false);
                out.put("msg", "图片 id 不合法");
                return out;
            }
            if (bytes == null || bytes.length == 0) {
                out.put("ok", false);
                out.put("msg", "图片内容为空");
                return out;
            }
            if (bytes.length > IMAGE_MAX_BYTES) {
                AtomicFileOps.writeWarnLog(rootDir, "IMAGE_TOO_LARGE",
                        "id=" + id.trim() + " bytes=" + bytes.length + " max=" + IMAGE_MAX_BYTES);
                out.put("ok", false);
                out.put("errKind", "image-too-large");
                out.put("bytes", bytes.length);
                out.put("singleMaxBytes", IMAGE_MAX_BYTES);
                out.put("msg", "单张插图超过 8 MB 上限（当前 " + fmtMb(bytes.length) + "），已拒绝写入");
                return out;
            }
            String useExt = ".jpg";
            if (ext != null) {
                for (String e : IMAGE_EXTS) {
                    if (e.equalsIgnoreCase(ext.trim())) {
                        useExt = e;
                        break;
                    }
                }
            }
            AtomicFileOps.ensureDir(imagesDir);
            File target = new File(imagesDir, id.trim() + useExt);
            long[] u = measureImagesUsageLocked(target);
            long afterTotal = u[1] + bytes.length;
            if (afterTotal > IMAGE_TOTAL_MAX_BYTES) {
                AtomicFileOps.writeWarnLog(rootDir, "IMAGE_QUOTA_EXCEEDED",
                        "used=" + u[1] + " incoming=" + bytes.length + " max=" + IMAGE_TOTAL_MAX_BYTES);
                out.put("ok", false);
                out.put("errKind", "image-quota-exceeded");
                out.put("usedBytes", u[1]);
                out.put("totalMaxBytes", IMAGE_TOTAL_MAX_BYTES);
                out.put("remainBytes", Math.max(0L, IMAGE_TOTAL_MAX_BYTES - u[1]));
                out.put("msg", "插图总容量超出 128 MB 上限（已用 " + fmtMb(u[1]) + "，本次 " + fmtMb(bytes.length) + "），请先清理旧插图后再试");
                return out;
            }
            AtomicFileOps.writeSyncedBytes(target, bytes);
            if (!target.isFile() || target.length() != bytes.length) {
                out.put("ok", false);
                out.put("msg", "图片写入不完整");
                return out;
            }
            out.put("ok", true);
            out.put("id", id.trim());
            out.put("ext", useExt);
            out.put("bytes", target.length());
            out.put("usedBytes", u[1] + target.length());
            out.put("totalMaxBytes", IMAGE_TOTAL_MAX_BYTES);
            out.put("singleMaxBytes", IMAGE_MAX_BYTES);
            out.put("remainBytes", Math.max(0L, IMAGE_TOTAL_MAX_BYTES - (u[1] + target.length())));
            return out;
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("msg", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    /** 删一张图：判 File.delete() 返回值（R5）。不存在也算成功（幂等）。 */
    public synchronized JSONObject deleteImage(String id) {
        JSONObject out = new JSONObject();
        try {
            File f = imageFile(id);
            if (f == null) {
                out.put("ok", true);
                out.put("deleted", false);
                return out;
            }
            if (!f.delete()) {
                out.put("ok", false);
                out.put("msg", "图片删除失败（文件被占用或没有权限）");
                return out;
            }
            out.put("ok", true);
            out.put("deleted", true);
            return out;
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("msg", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    /** 一批图一起删，返回成功张数与失败张数，不抛异常。 */
    public synchronized JSONObject deleteImages(List<String> ids) {
        JSONObject out = new JSONObject();
        int okCount = 0;
        int failCount = 0;
        try {
            if (ids != null) {
                for (String id : ids) {
                    if (deleteImage(id).optBoolean("ok", false)) okCount++;
                    else failCount++;
                }
            }
            out.put("ok", failCount == 0);
            out.put("okCount", okCount);
            out.put("failCount", failCount);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("msg", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out;
    }
}
