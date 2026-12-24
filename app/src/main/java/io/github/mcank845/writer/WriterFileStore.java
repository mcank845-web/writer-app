package io.github.mcank845.writer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/**
 * 进程内分文件存储引擎：
 * - index.json：schemaVersion + 书目索引 + 章元数据 + 设置/状态 + 软删除标记
 * - chapters/<id>.json：单章正文独立文件，避免 450ms 自动保存重写整库
 * - pending.json：防抖后的未落盘崩溃草稿
 */
public final class WriterFileStore {

    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final long RECYCLE_TTL_MS = 30L * 24L * 3600L * 1000L;

    private final File rootDir;
    private final File indexFile;
    private final File chaptersDir;
    private final File pendingFile;

    private JSONObject indexState;
    private boolean lastLoadRecoveredFromBak = false;

    public WriterFileStore(File dataRootDir) {
        this.rootDir = dataRootDir;
        this.indexFile = new File(dataRootDir, "index.json");
        this.chaptersDir = new File(dataRootDir, "chapters");
        this.pendingFile = new File(dataRootDir, "pending.json");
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

    private synchronized void ensureLoaded() {
        try {
            AtomicFileOps.ensureDir(rootDir);
            AtomicFileOps.ensureDir(chaptersDir);
        } catch (IOException ignored) {
        }

        if (indexState != null) return;

        AtomicFileOps.ReadResult rr = AtomicFileOps.atomicReadWithFallback(indexFile, JSON_OBJECT_VALIDATOR);
        if (rr.recoveredFromBak) {
            lastLoadRecoveredFromBak = true;
        }
        if (rr.text != null) {
            try {
                JSONObject obj = new JSONObject(rr.text);
                int ver = obj.optInt("schemaVersion", 1);
                if (ver <= CURRENT_SCHEMA_VERSION) {
                    indexState = normalizeIndex(obj);
                    purgeExpiredSoftDeletes(System.currentTimeMillis());
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        indexState = newEmptyIndex();
    }

    private JSONObject newEmptyIndex() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("schemaVersion", CURRENT_SCHEMA_VERSION);
            obj.put("books", new JSONArray());
            obj.put("chaptersMeta", new JSONObject());
            obj.put("meta", new JSONObject());
        } catch (JSONException ignored) {
        }
        return obj;
    }

    private JSONObject normalizeIndex(JSONObject obj) {
        try {
            if (!obj.has("schemaVersion")) obj.put("schemaVersion", CURRENT_SCHEMA_VERSION);
            if (!(obj.opt("books") instanceof JSONArray)) obj.put("books", new JSONArray());
            if (!(obj.opt("chaptersMeta") instanceof JSONObject)) obj.put("chaptersMeta", new JSONObject());
            if (!(obj.opt("meta") instanceof JSONObject)) obj.put("meta", new JSONObject());
        } catch (JSONException ignored) {
        }
        return obj;
    }

    private void saveIndex() throws IOException {
        AtomicFileOps.atomicWriteUtf8(indexFile, indexState.toString());
    }

    private File chapterFile(String id) {
        String safe = AtomicFileOps.safeFileSegment(id, "unknown");
        return new File(chaptersDir, safe + ".json");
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
        String id = chapter.optString("id", "");
        if (id.isEmpty()) throw new IOException("Chapter id is empty");
        AtomicFileOps.atomicWriteUtf8(chapterFile(id), chapter.toString());
    }

    private static JSONObject extractChapterMeta(JSONObject ch) {
        JSONObject m = new JSONObject();
        try {
            m.put("id", ch.optString("id", ""));
            m.put("bookId", ch.optString("bookId", ""));
            m.put("title", ch.optString("title", ""));
            m.put("seq", ch.optInt("seq", 0));
            m.put("status", ch.optString("status", "draft"));
            m.put("updatedAt", ch.optLong("updatedAt", 0));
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

    private Set<String> deletedBookIds() {
        Set<String> set = new HashSet<>();
        JSONArray books = indexState.optJSONArray("books");
        if (books == null) return set;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b != null && b.optLong("deletedAt", 0) > 0) {
                set.add(b.optString("id", ""));
            }
        }
        return set;
    }

    private void purgeExpiredSoftDeletes(long nowMs) {
        boolean changed = false;
        Set<String> purgedBooks = new HashSet<>();
        JSONArray books = indexState.optJSONArray("books");
        JSONArray nextBooks = new JSONArray();
        if (books != null) {
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b == null) continue;
                long del = b.optLong("deletedAt", 0);
                if (del > 0 && (nowMs - del) > RECYCLE_TTL_MS) {
                    purgedBooks.add(b.optString("id", ""));
                    changed = true;
                } else {
                    nextBooks.put(b);
                }
            }
        }
        JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
        if (chMeta != null) {
            Iterator<String> it = chMeta.keys();
            Set<String> dropIds = new HashSet<>();
            while (it.hasNext()) {
                String cid = it.next();
                JSONObject cm = chMeta.optJSONObject(cid);
                if (cm == null) continue;
                long del = cm.optLong("deletedAt", 0);
                String bid = cm.optString("bookId", "");
                if (purgedBooks.contains(bid) || (del > 0 && (nowMs - del) > RECYCLE_TTL_MS)) {
                    dropIds.add(cid);
                }
            }
            for (String cid : dropIds) {
                chMeta.remove(cid);
                AtomicFileOps.deleteWithBak(chapterFile(cid));
                changed = true;
            }
        }
        if (changed) {
            try {
                indexState.put("books", nextBooks);
                saveIndex();
            } catch (Exception ignored) {
            }
        }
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

    public synchronized JSONArray getActiveChapters() {
        JSONArray out = new JSONArray();
        Set<String> delBooks = deletedBookIds();
        JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
        if (chMeta == null) return out;
        Iterator<String> it = chMeta.keys();
        while (it.hasNext()) {
            String cid = it.next();
            JSONObject cm = chMeta.optJSONObject(cid);
            if (cm == null) continue;
            if (cm.optLong("deletedAt", 0) > 0 || delBooks.contains(cm.optString("bookId", ""))) {
                continue;
            }
            JSONObject full = readChapterFile(cid);
            if (full != null) {
                if (full.optLong("deletedAt", 0) <= 0) {
                    out.put(full);
                }
            } else {
                out.put(cm);
            }
        }
        return out;
    }

    public synchronized int countRecycleItems() {
        int count = 0;
        Set<String> delBooks = deletedBookIds();
        JSONArray books = indexState.optJSONArray("books");
        if (books != null) {
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b != null && b.optLong("deletedAt", 0) > 0) count++;
            }
        }
        JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
        if (chMeta != null) {
            Iterator<String> it = chMeta.keys();
            while (it.hasNext()) {
                JSONObject cm = chMeta.optJSONObject(it.next());
                if (cm == null) continue;
                if (cm.optLong("deletedAt", 0) > 0 && !delBooks.contains(cm.optString("bookId", ""))) {
                    count++;
                }
            }
        }
        return count;
    }

    public synchronized JSONObject initSnapshot(boolean wsConnected, String wsLabel, String crashSummary) throws JSONException {
        purgeExpiredSoftDeletes(System.currentTimeMillis());
        JSONObject meta = indexState.optJSONObject("meta");
        if (meta == null) meta = new JSONObject();

        JSONObject snap = new JSONObject();
        snap.put("schemaVersion", CURRENT_SCHEMA_VERSION);
        snap.put("books", getActiveBooks());
        snap.put("chapters", getActiveChapters());
        snap.put("cfg", meta.opt("cfg"));
        snap.put("lastBackup", meta.opt("lastBackup"));
        snap.put("importRollback", meta.opt("importRollback"));
        snap.put("evicted", meta.opt("evicted"));
        snap.put("migrationDone", meta.optBoolean("migrationDone", false));
        snap.put("migrationSkipped", meta.optBoolean("migrationSkipped", false));
        snap.put("recycleCount", countRecycleItems());
        snap.put("wsConnected", wsConnected);
        snap.put("wsLabel", wsLabel == null ? "" : wsLabel);
        snap.put("recoveredFromBak", lastLoadRecoveredFromBak);
        snap.put("lastCrash", crashSummary == null ? JSONObject.NULL : crashSummary);

        lastLoadRecoveredFromBak = false;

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
            JSONArray books = indexState.optJSONArray("books");
            if (books == null) return null;
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b != null && key.equals(b.optString("id", "")) && b.optLong("deletedAt", 0) <= 0) {
                    return b;
                }
            }
            return null;
        }
        if ("chapters".equals(store)) {
            JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
            JSONObject cm = chMeta == null ? null : chMeta.optJSONObject(key);
            if (cm != null && cm.optLong("deletedAt", 0) > 0) return null;
            JSONObject full = readChapterFile(key);
            if (full != null && full.optLong("deletedAt", 0) <= 0) return full;
            return null;
        }
        return null;
    }

    public synchronized JSONObject sPut(String store, JSONObject value) {
        JSONObject res = new JSONObject();
        try {
            if ("books".equals(store)) {
                String id = value.optString("id", "");
                if (id.isEmpty()) throw new IllegalArgumentException("book id empty");
                JSONArray books = indexState.optJSONArray("books");
                if (books == null) books = new JSONArray();
                boolean replaced = false;
                for (int i = 0; i < books.length(); i++) {
                    JSONObject b = books.optJSONObject(i);
                    if (b != null && id.equals(b.optString("id", ""))) {
                        // 防止异步防抖写入的旧内存副本把已软删标记抹掉
                        long existingDel = b.optLong("deletedAt", 0);
                        if (existingDel > 0 && value.optLong("deletedAt", 0) <= 0) {
                            value.put("deletedAt", existingDel);
                            if (b.has("deleteReason")) {
                                value.put("deleteReason", b.optString("deleteReason", "user"));
                            }
                        }
                        books.put(i, value);
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) books.put(value);
                indexState.put("books", books);
                saveIndex();
            } else if ("chapters".equals(store)) {
                String id = value.optString("id", "");
                if (id.isEmpty()) throw new IllegalArgumentException("chapter id empty");
                writeChapterFile(value);
                JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
                if (chMeta == null) {
                    chMeta = new JSONObject();
                    indexState.put("chaptersMeta", chMeta);
                }
                chMeta.put(id, extractChapterMeta(value));
                saveIndex();
            } else if ("meta".equals(store)) {
                String k = value.optString("k", "");
                if (k.isEmpty()) throw new IllegalArgumentException("meta key empty");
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
                saveIndex();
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
        long now = System.currentTimeMillis();
        String rsn = (reason == null || reason.isEmpty()) ? "user" : reason;
        try {
            if ("books".equals(store)) {
                JSONArray books = indexState.optJSONArray("books");
                if (books != null) {
                    for (int i = 0; i < books.length(); i++) {
                        JSONObject b = books.optJSONObject(i);
                        if (b != null && key.equals(b.optString("id", ""))) {
                            b.put("deletedAt", now);
                            b.put("deleteReason", rsn);
                        }
                    }
                }
                JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
                if (chMeta != null) {
                    Iterator<String> it = chMeta.keys();
                    while (it.hasNext()) {
                        String cid = it.next();
                        JSONObject cm = chMeta.optJSONObject(cid);
                        if (cm != null && key.equals(cm.optString("bookId", "")) && cm.optLong("deletedAt", 0) <= 0) {
                            cm.put("deletedAt", now);
                            cm.put("deleteReason", rsn);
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
                }
                saveIndex();
            } else if ("chapters".equals(store)) {
                JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
                if (chMeta != null) {
                    JSONObject cm = chMeta.optJSONObject(key);
                    if (cm != null) {
                        cm.put("deletedAt", now);
                        cm.put("deleteReason", rsn);
                    }
                }
                JSONObject full = readChapterFile(key);
                if (full != null) {
                    full.put("deletedAt", now);
                    full.put("deleteReason", rsn);
                    writeChapterFile(full);
                }
                saveIndex();
            } else if ("meta".equals(store)) {
                JSONObject meta = indexState.optJSONObject("meta");
                if (meta != null) {
                    meta.remove(key);
                    saveIndex();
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

    public synchronized JSONObject replaceLibrary(JSONArray newBooks, JSONArray newChapters) {
        JSONObject res = new JSONObject();
        try {
            Set<String> newIds = new HashSet<>();
            JSONObject nextChaptersMeta = new JSONObject();
            for (int i = 0; i < newChapters.length(); i++) {
                JSONObject ch = new JSONObject(newChapters.getJSONObject(i).toString());
                ch.remove("deletedAt");
                ch.remove("deleteReason");
                String id = ch.optString("id", "");
                if (id.isEmpty()) continue;
                newIds.add(id);
                writeChapterFile(ch);
                nextChaptersMeta.put(id, extractChapterMeta(ch));
            }

            // Retain soft-deleted chapters in recycle bin unless explicitly overwritten by same id
            JSONObject oldMeta = indexState.optJSONObject("chaptersMeta");
            if (oldMeta != null) {
                Iterator<String> it = oldMeta.keys();
                while (it.hasNext()) {
                    String oldId = it.next();
                    if (!newIds.contains(oldId)) {
                        JSONObject cm = oldMeta.optJSONObject(oldId);
                        if (cm != null && cm.optLong("deletedAt", 0) > 0) {
                            nextChaptersMeta.put(oldId, cm);
                        } else {
                            AtomicFileOps.deleteWithBak(chapterFile(oldId));
                        }
                    }
                }
            }

            JSONArray nextBooks = new JSONArray();
            for (int i = 0; i < newBooks.length(); i++) {
                JSONObject b = new JSONObject(newBooks.getJSONObject(i).toString());
                b.remove("deletedAt");
                b.remove("deleteReason");
                nextBooks.put(b);
            }
            JSONArray oldBooks = indexState.optJSONArray("books");
            if (oldBooks != null) {
                for (int i = 0; i < oldBooks.length(); i++) {
                    JSONObject ob = oldBooks.optJSONObject(i);
                    if (ob != null && ob.optLong("deletedAt", 0) > 0) {
                        nextBooks.put(ob);
                    }
                }
            }

            indexState.put("books", nextBooks);
            indexState.put("chaptersMeta", nextChaptersMeta);
            saveIndex();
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

    /** 追加合并导入：保留现有书库，仅追加新书与新章（不覆盖已有内容）。 */
    public synchronized JSONObject appendLibrary(JSONArray addBooks, JSONArray addChapters) {
        JSONObject res = new JSONObject();
        try {
            JSONArray books = indexState.optJSONArray("books");
            if (books == null) books = new JSONArray();
            JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
            if (chMeta == null) chMeta = new JSONObject();

            for (int i = 0; i < addChapters.length(); i++) {
                JSONObject ch = new JSONObject(addChapters.getJSONObject(i).toString());
                ch.remove("deletedAt");
                ch.remove("deleteReason");
                String id = ch.optString("id", "");
                if (id.isEmpty()) continue;
                writeChapterFile(ch);
                chMeta.put(id, extractChapterMeta(ch));
            }
            for (int i = 0; i < addBooks.length(); i++) {
                JSONObject b = new JSONObject(addBooks.getJSONObject(i).toString());
                b.remove("deletedAt");
                b.remove("deleteReason");
                books.put(b);
            }
            indexState.put("books", books);
            indexState.put("chaptersMeta", chMeta);
            saveIndex();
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

    public synchronized JSONObject listRecycle() throws JSONException {
        JSONArray bks = new JSONArray();
        Set<String> delBooks = deletedBookIds();
        JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
        JSONArray books = indexState.optJSONArray("books");
        if (books != null) {
            for (int i = 0; i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b != null && b.optLong("deletedAt", 0) > 0) {
                    JSONObject copy = new JSONObject(b.toString());
                    int chCnt = 0;
                    if (chMeta != null) {
                        String bid = b.optString("id", "");
                        Iterator<String> it = chMeta.keys();
                        while (it.hasNext()) {
                            JSONObject cm = chMeta.optJSONObject(it.next());
                            if (cm != null && bid.equals(cm.optString("bookId", "")) && !"evict".equals(cm.optString("deleteReason", ""))) {
                                chCnt++;
                            }
                        }
                    }
                    copy.put("chapterCount", chCnt);
                    bks.put(copy);
                }
            }
        }
        JSONArray chs = new JSONArray();
        if (chMeta != null) {
            Iterator<String> it = chMeta.keys();
            while (it.hasNext()) {
                JSONObject cm = chMeta.optJSONObject(it.next());
                if (cm != null && cm.optLong("deletedAt", 0) > 0 && !delBooks.contains(cm.optString("bookId", ""))) {
                    chs.put(cm);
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
        try {
            if ("book".equals(kind)) {
                JSONArray books = indexState.optJSONArray("books");
                if (books != null) {
                    for (int i = 0; i < books.length(); i++) {
                        JSONObject b = books.optJSONObject(i);
                        if (b != null && id.equals(b.optString("id", ""))) {
                            b.remove("deletedAt");
                            b.remove("deleteReason");
                        }
                    }
                }
                JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
                if (chMeta != null) {
                    Iterator<String> it = chMeta.keys();
                    while (it.hasNext()) {
                        String cid = it.next();
                        JSONObject cm = chMeta.optJSONObject(cid);
                        if (cm != null && id.equals(cm.optString("bookId", "")) && !"evict".equals(cm.optString("deleteReason", ""))) {
                            cm.remove("deletedAt");
                            cm.remove("deleteReason");
                            JSONObject full = readChapterFile(cid);
                            if (full != null) {
                                full.remove("deletedAt");
                                full.remove("deleteReason");
                                writeChapterFile(full);
                            }
                        }
                    }
                }
                saveIndex();
            } else if ("chapter".equals(kind)) {
                JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
                JSONObject cm = chMeta == null ? null : chMeta.optJSONObject(id);
                if (cm != null) {
                    cm.remove("deletedAt");
                    cm.remove("deleteReason");
                    String bookId = cm.optString("bookId", "");
                    // If parent book was deleted, restore parent book too so chapter is visible
                    JSONArray books = indexState.optJSONArray("books");
                    if (books != null) {
                        for (int i = 0; i < books.length(); i++) {
                            JSONObject b = books.optJSONObject(i);
                            if (b != null && bookId.equals(b.optString("id", ""))) {
                                b.remove("deletedAt");
                                b.remove("deleteReason");
                            }
                        }
                    }
                }
                JSONObject full = readChapterFile(id);
                if (full != null) {
                    full.remove("deletedAt");
                    full.remove("deleteReason");
                    writeChapterFile(full);
                }
                saveIndex();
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

    public synchronized JSONObject purgeRecycle(String kind, String id) {
        JSONObject res = new JSONObject();
        try {
            if ("book".equals(kind)) {
                JSONArray books = indexState.optJSONArray("books");
                JSONArray nextBooks = new JSONArray();
                if (books != null) {
                    for (int i = 0; i < books.length(); i++) {
                        JSONObject b = books.optJSONObject(i);
                        if (b != null && !id.equals(b.optString("id", ""))) nextBooks.put(b);
                    }
                }
                indexState.put("books", nextBooks);
                JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
                if (chMeta != null) {
                    Iterator<String> it = chMeta.keys();
                    Set<String> drop = new HashSet<>();
                    while (it.hasNext()) {
                        String cid = it.next();
                        JSONObject cm = chMeta.optJSONObject(cid);
                        if (cm != null && id.equals(cm.optString("bookId", ""))) drop.add(cid);
                    }
                    for (String cid : drop) {
                        chMeta.remove(cid);
                        AtomicFileOps.deleteWithBak(chapterFile(cid));
                    }
                }
                saveIndex();
            } else if ("chapter".equals(kind)) {
                JSONObject chMeta = indexState.optJSONObject("chaptersMeta");
                if (chMeta != null) chMeta.remove(id);
                AtomicFileOps.deleteWithBak(chapterFile(id));
                saveIndex();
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

    public synchronized void setPending(JSONObject pend) throws IOException {
        AtomicFileOps.atomicWriteUtf8(pendingFile, pend.toString());
    }

    public synchronized void clearPending() {
        AtomicFileOps.deleteWithBak(pendingFile);
    }

    public synchronized String buildDailyBackupJson(long nowMs) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("app", "写作台");
        out.put("version", 3);
        out.put("schemaVersion", CURRENT_SCHEMA_VERSION);
        out.put("at", nowMs);
        out.put("books", getActiveBooks());
        out.put("chapters", getActiveChapters());
        JSONObject meta = indexState.optJSONObject("meta");
        if (meta != null && meta.has("cfg")) {
            out.put("cfg", meta.opt("cfg"));
        }
        return out.toString(1);
    }

    public synchronized String getLastAutoBackupYmd() {
        JSONObject meta = indexState.optJSONObject("meta");
        return meta == null ? "" : meta.optString("lastAutoBackupYmd", "");
    }

    public synchronized void setLastAutoBackupYmd(String ymd) {
        try {
            JSONObject meta = indexState.optJSONObject("meta");
            if (meta == null) {
                meta = new JSONObject();
                indexState.put("meta", meta);
            }
            meta.put("lastAutoBackupYmd", ymd);
            saveIndex();
        } catch (Exception ignored) {
        }
    }
}
