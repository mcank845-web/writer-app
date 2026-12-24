package io.github.mcank845.writer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 纯 Java 原子文件操作与崩溃日志/时间辅助（零 Android UI 依赖，可直接桌面 JVM 单测）。
 */
public final class AtomicFileOps {

    public interface TextValidator {
        boolean isValid(String text);
    }

    public static final class ReadResult {
        public final String text;
        public final boolean recoveredFromBak;

        public ReadResult(String text, boolean recoveredFromBak) {
            this.text = text;
            this.recoveredFromBak = recoveredFromBak;
        }
    }

    private AtomicFileOps() {}

    public static void ensureDir(File dir) throws IOException {
        if (dir.exists()) {
            if (!dir.isDirectory()) {
                throw new IOException("Target exists and is not a directory: " + dir);
            }
            return;
        }
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Failed to create directory: " + dir);
        }
    }

    public static void writeSyncedBytes(File file, byte[] bytes) throws IOException {
        ensureDir(file.getParentFile());
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(bytes);
            fos.flush();
            fos.getFD().sync();
        }
    }

    public static byte[] readAllBytes(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    public static String stripUtf8Bom(String s) {
        if (s != null && !s.isEmpty() && s.charAt(0) == '\uFEFF') {
            return s.substring(1);
        }
        return s;
    }

    private static void moveReplace(File src, File dst) throws IOException {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return;
        } catch (Throwable ignored) {
            // Fall back on Android API 24-25 or cross-filesystem cases
        }
        if (dst.exists() && !dst.delete()) {
            throw new IOException("Cannot remove target before rename: " + dst);
        }
        if (!src.renameTo(dst)) {
            throw new IOException("Rename failed: " + src + " -> " + dst);
        }
    }

    /**
     * 原子写入：写 .tmp -> fsync -> 把当前有效版本同步保留到 .bak -> rename 覆盖。
     */
    public static void atomicWriteUtf8(File target, String text) throws IOException {
        File parent = target.getParentFile();
        ensureDir(parent);
        byte[] nextBytes = text.getBytes(StandardCharsets.UTF_8);

        File tmp = new File(parent, target.getName() + ".tmp");
        writeSyncedBytes(tmp, nextBytes);

        if (target.exists() && target.length() > 0) {
            byte[] prevBytes = readAllBytes(target);
            File bakTmp = new File(parent, target.getName() + ".bak.tmp");
            File bak = new File(parent, target.getName() + ".bak");
            writeSyncedBytes(bakTmp, prevBytes);
            moveReplace(bakTmp, bak);
        }

        moveReplace(tmp, target);
    }

    /**
     * 批量导入专用快速原子写入：写 .tmp -> flush -> rename（跳过单文件 fsync 与 .bak，由外层批次在写分片和 index.json 时统一 fsync）。
     */
    public static void atomicWriteUtf8Batch(File target, String text) throws IOException {
        File parent = target.getParentFile();
        ensureDir(parent);
        byte[] nextBytes = text.getBytes(StandardCharsets.UTF_8);
        File tmp = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(nextBytes);
            fos.flush();
        }
        moveReplace(tmp, target);
    }

    /**
     * 原子读取：主文件缺失或校验失败时，自动尝试从 .bak 恢复并写回主文件。
     */
    public static ReadResult atomicReadWithFallback(File target, TextValidator validator) {
        if (target.exists() && target.isFile()) {
            try {
                String text = stripUtf8Bom(new String(readAllBytes(target), StandardCharsets.UTF_8));
                if (validator.isValid(text)) {
                    return new ReadResult(text, false);
                }
            } catch (Exception ignored) {
            }
        }

        File bak = new File(target.getParentFile(), target.getName() + ".bak");
        if (bak.exists() && bak.isFile()) {
            try {
                String bakText = stripUtf8Bom(new String(readAllBytes(bak), StandardCharsets.UTF_8));
                if (validator.isValid(bakText)) {
                    try {
                        File tmp = new File(target.getParentFile(), target.getName() + ".recover.tmp");
                        writeSyncedBytes(tmp, bakText.getBytes(StandardCharsets.UTF_8));
                        moveReplace(tmp, target);
                    } catch (IOException ignored) {
                    }
                    return new ReadResult(bakText, true);
                }
            } catch (Exception ignored) {
            }
        }
        return new ReadResult(null, false);
    }

    public static void deleteWithBak(File target) {
        if (target == null) return;
        File parent = target.getParentFile();
        target.delete();
        if (parent != null) {
            new File(parent, target.getName() + ".bak").delete();
            new File(parent, target.getName() + ".tmp").delete();
            new File(parent, target.getName() + ".bak.tmp").delete();
        }
    }

    /** UTC 时间戳转 +08:00 的 YYYYMMDD（用于每日自动备份命名）。 */
    public static String utcPlus8Ymd(long utcMillis) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("GMT+8"));
        return sdf.format(new Date(utcMillis));
    }

    public static String safeFileSegment(String raw, String fallback) {
        if (raw == null) return fallback;
        // 保留中文书名号《》，只清理文件系统非法字符
        String cleaned = raw
                .replaceAll("[\\\\/:*?\"<>|\\x00-\\x1F]", "_")
                .trim();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).trim();
        }
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    /**
     * 日志专用原子写：tmp 名带线程 id + nanoTime。
     * 原来用固定 "<name>.tmp"，两线程同时写会互相覆盖 / 删掉对方的 tmp；
     * 这里每次用独立 tmp，写完 rename 覆盖目标，失败就清掉自己的 tmp。
     * 两个日志入口都加类锁：writeWarnLog 是读-改-写，光换 tmp 名还会丢行。
     */
    private static synchronized void atomicWriteLogFile(File target, String text) throws IOException {
        File parent = target.getParentFile();
        ensureDir(parent);
        File tmp = new File(parent, target.getName() + "-"
                + Thread.currentThread().getId() + "-" + System.nanoTime() + ".tmp");
        try {
            writeSyncedBytes(tmp, text.getBytes(StandardCharsets.UTF_8));
            moveReplace(tmp, target);
        } catch (IOException e) {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            throw e;
        }
    }

    public static synchronized void writeCrashLog(File rootDir, Throwable t) {
        try {
            File logsDir = new File(rootDir, "logs");
            ensureDir(logsDir);
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            pw.println("UTC=" + System.currentTimeMillis());
            t.printStackTrace(pw);
            pw.flush();
            atomicWriteLogFile(new File(logsDir, "crash-latest.txt"), sw.toString());
        } catch (Throwable ignored) {
        }
    }

    // ================= v2.0.1-developer 诊断日志：追加写 + 批量 flush + 4MB 轮换 =================
    // 旧实现每条都「读全文件 → 拼一行 → 原子重写全文件」，文件一到几 MB 就会把主流程拖死。
    // 这里改成：常开一个 append 流，先攒在内存，凑够 32 行或超过 1.5 秒再 flush 一次（不做每条 fsync）。
    // 单个文件到 4MB 就轮换成 store-warn.1.log … store-warn.16.log，最多保留 16 份历史，第 17 份产生时删最旧的。
    // 接口签名 writeWarnLog(rootDir, tag, msg) 保持不变，原有调用点一个都不用改。

    private static final long WARN_LOG_MAX_BYTES = 4L * 1024L * 1024L;
    private static final int WARN_LOG_MAX_ARCHIVES = 16;
    private static final int WARN_FLUSH_BATCH_LINES = 32;
    private static final long WARN_FLUSH_INTERVAL_MS = 1500L;
    private static final int WARN_LINE_MAX_CHARS = 2000;
    private static final int DEV_RING_CAPACITY = 2000;
    private static final int DEV_LOGS_MAX_BYTES = 64 * 1024;

    private static FileOutputStream warnStream;
    private static File warnStreamFile;
    private static File warnStreamRoot;
    private static final StringBuilder warnPending = new StringBuilder();
    private static int warnPendingLines = 0;
    private static long warnLastFlushMs = 0L;
    private static File warnRootDir;
    private static boolean warnFlusherStarted = false;

    // v2.0.7：结构化 JSONL 事件日志（logs/dev-events.jsonl，4MB × 16 轮换 + 内存环形缓冲供 /logs?since= 增量查询）
    public static final class DevLogEntry {
        public final long seq;
        public final long ts;
        public final String level;
        public final String tag;
        public final String msg;
        public final String jsonLine;

        DevLogEntry(long seq, long ts, String level, String tag, String msg, String jsonLine) {
            this.seq = seq;
            this.ts = ts;
            this.level = level;
            this.tag = tag;
            this.msg = msg;
            this.jsonLine = jsonLine;
        }
    }

    private static final DevLogEntry[] devRing = new DevLogEntry[DEV_RING_CAPACITY];
    private static int devRingHead = 0;
    private static int devRingSize = 0;
    private static long devSeqCounter = 0L;
    private static volatile String devLastError = "";
    private static FileOutputStream devJsonlStream;
    private static File devJsonlFile;
    private static File devJsonlRoot;
    private static final StringBuilder devJsonlPending = new StringBuilder();
    private static int devJsonlPendingLines = 0;

    private static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        String hex = Integer.toHexString(c);
                        sb.append("\\u0000", 0, 6 - hex.length()).append(hex);
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    private static String inferLogLevel(String tag) {
        if (tag == null) return "I";
        String u = tag.toUpperCase(Locale.US);
        if (u.contains("JSERR") || u.contains("JSREJ") || u.contains("CRASH") || u.endsWith("ERR")) return "E";
        if (u.contains("WARN") || u.contains("FAIL") || u.contains("NO_KEY") || u.contains("TOO_LARGE")) return "W";
        return "I";
    }

    private static String normalizeLevel(String raw, String tag) {
        if (raw == null || raw.trim().isEmpty()) return inferLogLevel(tag);
        String u = raw.trim().toUpperCase(Locale.US);
        if (u.startsWith("E")) return "E";
        if (u.startsWith("W")) return "W";
        return "I";
    }

    /** 把一条日志拼成单行，去掉换行与超长内容（日志只留诊断信息，绝不留正文）。 */
    private static String sanitizeLogLine(String msg) {
        String s = msg == null ? "" : msg;
        s = s.replace("\r\n", "\u23CE").replace('\r', '\u23CE').replace('\n', '\u23CE');
        if (s.length() > WARN_LINE_MAX_CHARS) {
            s = s.substring(0, WARN_LINE_MAX_CHARS) + "…(截断)";
        }
        return s;
    }

    private static synchronized void startWarnFlusherIfNeeded() {
        if (warnFlusherStarted) return;
        warnFlusherStarted = true;
        try {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        try {
                            Thread.sleep(WARN_FLUSH_INTERVAL_MS);
                        } catch (InterruptedException ie) {
                            return;
                        }
                        try {
                            flushWarnLogLocked(false);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }, "warn-log-flusher");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignored) {
        }
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        flushWarnLogLocked(true);   // 进程退出（含正常 finish）时强 flush 一次
                    } catch (Throwable ignored) {
                    }
                }
            }, "warn-log-shutdown"));
        } catch (Throwable ignored) {
        }
    }

    private static void closeWarnStreamLocked() {
        try {
            if (warnStream != null) warnStream.close();
        } catch (Throwable ignored) {
        }
        warnStream = null;
        warnStreamFile = null;
        warnStreamRoot = null;
    }

    private static void openWarnStreamLocked(File logsDir, File warnFile, File rootDir) throws IOException {
        closeWarnStreamLocked();
        ensureDir(logsDir);
        warnStream = new FileOutputStream(warnFile, true);   // append=true：追加写，不重写
        warnStreamFile = warnFile;
        warnStreamRoot = rootDir;
    }

    /** 把内存里攒的行写进文件并 flush；sync=true 时额外 fsync（后台/退出用）。 */
    private static void flushWarnLogLocked(boolean sync) {
        if (warnPendingLines <= 0 || warnPending.length() == 0) return;
        File rootDir = warnRootDir;
        if (rootDir == null) {
            warnPending.setLength(0);
            warnPendingLines = 0;
            return;
        }
        try {
            File logsDir = new File(rootDir, "logs");
            File warnFile = new File(logsDir, "store-warn.log");
            if (warnStream == null || warnStreamFile == null || !warnStreamFile.exists()
                    || (warnStreamRoot != null && !warnStreamRoot.equals(rootDir))) {
                openWarnStreamLocked(logsDir, warnFile, rootDir);
            }
            String batch = warnPending.toString();
            warnPending.setLength(0);
            warnPendingLines = 0;
            warnStream.write(batch.getBytes(StandardCharsets.UTF_8));
            warnStream.flush();
            if (sync) {
                try {
                    warnStream.getFD().sync();
                } catch (Throwable ignored) {
                }
            }
            warnLastFlushMs = System.currentTimeMillis();
            maybeRotateWarnLogLocked(logsDir);
        } catch (Throwable t) {
            // 写日志失败绝不影响主流程：丢掉这一批，关流下次重开
            warnPending.setLength(0);
            warnPendingLines = 0;
            closeWarnStreamLocked();
        }
    }

    /** store-warn.log 到 4MB 就轮换：.16 删掉 → .15→.16 … .1→.2 → 当前→.1。 */
    private static void maybeRotateWarnLogLocked(File logsDir) {
        try {
            if (warnStreamFile == null || !warnStreamFile.exists()) return;
            if (warnStreamFile.length() < WARN_LOG_MAX_BYTES) return;
            closeWarnStreamLocked();
            File oldest = new File(logsDir, "store-warn." + WARN_LOG_MAX_ARCHIVES + ".log");
            //noinspection ResultOfMethodCallIgnored
            if (oldest.exists()) oldest.delete();
            for (int i = WARN_LOG_MAX_ARCHIVES - 1; i >= 1; i--) {
                File from = new File(logsDir, "store-warn." + i + ".log");
                File to = new File(logsDir, "store-warn." + (i + 1) + ".log");
                if (!from.exists()) continue;
                //noinspection ResultOfMethodCallIgnored
                if (to.exists()) to.delete();
                //noinspection ResultOfMethodCallIgnored
                from.renameTo(to);
            }
            File cur = new File(logsDir, "store-warn.log");
            if (cur.exists()) {
                //noinspection ResultOfMethodCallIgnored
                cur.renameTo(new File(logsDir, "store-warn.1.log"));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void closeDevJsonlStreamLocked() {
        if (devJsonlStream != null) {
            try { devJsonlStream.close(); } catch (Throwable ignored) {}
            devJsonlStream = null;
            devJsonlFile = null;
        }
    }

    private static void maybeRotateDevJsonlLocked(File logsDir) {
        try {
            if (devJsonlFile == null || !devJsonlFile.exists()) return;
            if (devJsonlFile.length() < WARN_LOG_MAX_BYTES) return;
            closeDevJsonlStreamLocked();
            File oldest = new File(logsDir, "dev-events." + WARN_LOG_MAX_ARCHIVES + ".jsonl");
            if (oldest.exists()) oldest.delete();
            for (int i = WARN_LOG_MAX_ARCHIVES - 1; i >= 1; i--) {
                File from = new File(logsDir, "dev-events." + i + ".jsonl");
                File to = new File(logsDir, "dev-events." + (i + 1) + ".jsonl");
                if (!from.exists()) continue;
                if (to.exists()) to.delete();
                from.renameTo(to);
            }
            File cur = new File(logsDir, "dev-events.jsonl");
            if (cur.exists()) cur.renameTo(new File(logsDir, "dev-events.1.jsonl"));
        } catch (Throwable ignored) {
        }
    }

    private static void flushDevJsonlLocked(boolean sync) {
        if (devJsonlPendingLines <= 0 || devJsonlPending.length() == 0) return;
        File rootDir = warnRootDir;
        if (rootDir == null) {
            devJsonlPending.setLength(0);
            devJsonlPendingLines = 0;
            return;
        }
        try {
            File logsDir = new File(rootDir, "logs");
            File jsonlFile = new File(logsDir, "dev-events.jsonl");
            if (devJsonlStream == null || devJsonlFile == null || !devJsonlFile.exists()
                    || (devJsonlRoot != null && !devJsonlRoot.equals(rootDir))) {
                closeDevJsonlStreamLocked();
                ensureDir(logsDir);
                devJsonlStream = new FileOutputStream(jsonlFile, true);
                devJsonlFile = jsonlFile;
                devJsonlRoot = rootDir;
            }
            String batch = devJsonlPending.toString();
            devJsonlPending.setLength(0);
            devJsonlPendingLines = 0;
            devJsonlStream.write(batch.getBytes(StandardCharsets.UTF_8));
            devJsonlStream.flush();
            if (sync) {
                try { devJsonlStream.getFD().sync(); } catch (Throwable ignored) {}
            }
            maybeRotateDevJsonlLocked(logsDir);
        } catch (Throwable t) {
            devJsonlPending.setLength(0);
            devJsonlPendingLines = 0;
            closeDevJsonlStreamLocked();
        }
    }

    /** 普通 flush（不 fsync）：查看日志 / 下载日志前调一次，保证看到最新行。 */
    public static synchronized void flushWarnLog(File rootDir) {
        if (rootDir != null) warnRootDir = rootDir;
        flushWarnLogLocked(false);
        flushDevJsonlLocked(false);
    }

    /** 强 flush（含 fsync）：切后台 / 退出时调一次，保证不丢最后几行。 */
    public static synchronized void flushWarnLogSync(File rootDir) {
        if (rootDir != null) warnRootDir = rootDir;
        flushWarnLogLocked(true);
        flushDevJsonlLocked(true);
    }

    /** 记录警告/诊断日志到 logs/store-warn.log 与 logs/dev-events.jsonl（追加写 + 批量 flush + 4MB × 16 轮换）。 */
    public static void writeWarnLog(File rootDir, String tag, String msg) {
        writeWarnLog(rootDir, null, tag, msg);
    }

    public static void writeWarnLog(File rootDir, String rawLevel, String tag, String msg) {
        try {
            File logsDir = new File(rootDir, "logs");
            ensureDir(logsDir);
            String cleanTag = tag == null ? "?" : sanitizeLogLine(tag);
            if (cleanTag.length() > 32) cleanTag = cleanTag.substring(0, 32);
            String cleanMsg = sanitizeLogLine(msg);
            String level = normalizeLevel(rawLevel, cleanTag);
            long ts = System.currentTimeMillis();
            // v1.4.20 H3（以 1.4.20 为准）：JS 侧自带完整时间戳，Java 不再重复加日期前缀
            String line = "[" + cleanTag + "] " + cleanMsg + "\n";
            synchronized (AtomicFileOps.class) {
                warnRootDir = rootDir;
                startWarnFlusherIfNeeded();

                long seq = ++devSeqCounter;
                String jsonLine = "{\"seq\":" + seq
                        + ",\"ts\":" + ts
                        + ",\"level\":\"" + level
                        + "\",\"tag\":\"" + jsonEscape(cleanTag)
                        + "\",\"msg\":\"" + jsonEscape(cleanMsg) + "\"}";
                DevLogEntry entry = new DevLogEntry(seq, ts, level, cleanTag, cleanMsg, jsonLine);
                int idx = (devRingHead + devRingSize) % DEV_RING_CAPACITY;
                if (devRingSize < DEV_RING_CAPACITY) {
                    devRing[idx] = entry;
                    devRingSize++;
                } else {
                    devRing[devRingHead] = entry;
                    devRingHead = (devRingHead + 1) % DEV_RING_CAPACITY;
                }
                if ("E".equals(level)) {
                    devLastError = cleanTag + ": " + (cleanMsg.length() > 240 ? cleanMsg.substring(0, 240) : cleanMsg);
                }

                warnPending.append(line);
                warnPendingLines++;
                devJsonlPending.append(jsonLine).append('\n');
                devJsonlPendingLines++;
                if (warnLastFlushMs == 0L
                        || warnPendingLines >= WARN_FLUSH_BATCH_LINES
                        || (ts - warnLastFlushMs) >= WARN_FLUSH_INTERVAL_MS) {
                    flushWarnLogLocked(false);
                    flushDevJsonlLocked(false);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static synchronized long getCurrentLogSeq() {
        return devSeqCounter;
    }

    public static String getLastError() {
        return devLastError == null ? "" : devLastError;
    }

    public static long getTotalLogBytes(File rootDir) {
        long total = 0L;
        try {
            File logsDir = new File(rootDir, "logs");
            if (!logsDir.exists() || !logsDir.isDirectory()) return 0L;
            File[] files = logsDir.listFiles();
            if (files == null) return 0L;
            for (File f : files) {
                if (f != null && f.isFile()) total += f.length();
            }
        } catch (Throwable ignored) {
        }
        return total;
    }

    /** 增量查询结构化 JSONL 日志（供本地调试服务 GET /logs?since=&limit=&level=&tag=），响应严格 ≤ 64KB。 */
    public static String queryDevLogsJson(long since, int limit, String levelFilter, String tagFilter) {
        int effLimit = limit <= 0 ? 100 : Math.min(limit, 500);
        String lvF = (levelFilter == null || levelFilter.trim().isEmpty()) ? null : levelFilter.trim().toUpperCase(Locale.US);
        String tgF = (tagFilter == null || tagFilter.trim().isEmpty()) ? null : tagFilter.trim().toUpperCase(Locale.US);
        StringBuilder linesSb = new StringBuilder(4096);
        long nextSeq;
        boolean truncated = false;
        int count = 0;
        synchronized (AtomicFileOps.class) {
            nextSeq = devSeqCounter;
            int approxBytes = 64;
            for (int i = 0; i < devRingSize; i++) {
                DevLogEntry e = devRing[(devRingHead + i) % DEV_RING_CAPACITY];
                if (e == null || e.seq <= since) continue;
                if (lvF != null && !e.level.equalsIgnoreCase(lvF) && !("ERR".equals(lvF) && "E".equals(e.level))) continue;
                if (tgF != null && !e.tag.toUpperCase(Locale.US).contains(tgF)) continue;
                if (count >= effLimit) {
                    nextSeq = e.seq - 1;
                    truncated = true;
                    break;
                }
                int lineBytes = e.jsonLine.getBytes(StandardCharsets.UTF_8).length + 2;
                if (count > 0 && approxBytes + lineBytes > DEV_LOGS_MAX_BYTES) {
                    nextSeq = e.seq - 1;
                    truncated = true;
                    break;
                }
                if (count > 0) linesSb.append(',');
                linesSb.append(e.jsonLine);
                approxBytes += lineBytes;
                count++;
                nextSeq = e.seq;
            }
        }
        return "{\"ok\":true,\"next\":" + nextSeq
                + ",\"count\":" + count
                + ",\"truncated\":" + (truncated ? "true" : "false")
                + ",\"lines\":[" + linesSb + "]}";
    }

    /** 将 src 原子复制到 dst（不写 dst.bak，专门用于维护 index.json.safe 等安全副本）。 */
    public static void atomicCopyFile(File src, File dst) throws IOException {
        if (src == null || !src.exists() || !src.isFile()) return;
        byte[] bytes = readAllBytes(src);
        File parent = dst.getParentFile();
        ensureDir(parent);
        File tmp = new File(parent, dst.getName() + ".tmp");
        writeSyncedBytes(tmp, bytes);
        moveReplace(tmp, dst);
    }

    public static String consumeLastCrashSummary(File rootDir) {
        try {
            File logsDir = new File(rootDir, "logs");
            File latest = new File(logsDir, "crash-latest.txt");
            if (!latest.exists()) return null;
            String raw = new String(readAllBytes(latest), StandardCharsets.UTF_8);
            String[] lines = raw.split("\\r?\\n");
            String summary = "";
            for (String line : lines) {
                String tr = line.trim();
                if (!tr.isEmpty() && !tr.startsWith("UTC=")) {
                    summary = tr;
                    break;
                }
            }
            moveReplace(latest, new File(logsDir, "crash-prev.txt"));
            return summary.isEmpty() ? "发现上次异常退出日志" : summary;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
