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

    private static FileOutputStream warnStream;
    private static File warnStreamFile;
    private static File warnStreamRoot;
    private static final StringBuilder warnPending = new StringBuilder();
    private static int warnPendingLines = 0;
    private static long warnLastFlushMs = 0L;
    private static File warnRootDir;
    private static boolean warnFlusherStarted = false;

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

    /** 普通 flush（不 fsync）：查看日志 / 下载日志前调一次，保证看到最新行。 */
    public static synchronized void flushWarnLog(File rootDir) {
        if (rootDir != null) warnRootDir = rootDir;
        flushWarnLogLocked(false);
    }

    /** 强 flush（含 fsync）：切后台 / 退出时调一次，保证不丢最后几行。 */
    public static synchronized void flushWarnLogSync(File rootDir) {
        if (rootDir != null) warnRootDir = rootDir;
        flushWarnLogLocked(true);
    }

    /** 记录警告/诊断日志到 logs/store-warn.log（追加写 + 批量 flush + 4MB 轮换）。 */
    public static void writeWarnLog(File rootDir, String tag, String msg) {
        try {
            File logsDir = new File(rootDir, "logs");
            ensureDir(logsDir);
            // v1.4.20 H3（以 1.4.20 为准）：JS 侧自带完整时间戳，Java 不再重复加日期前缀
            String line = "[" + (tag == null ? "?" : tag) + "] " + sanitizeLogLine(msg) + "\n";
            synchronized (AtomicFileOps.class) {
                warnRootDir = rootDir;
                startWarnFlusherIfNeeded();
                warnPending.append(line);
                warnPendingLines++;
                long now = System.currentTimeMillis();
                // 首批（warnLastFlushMs==0）立即落盘，方便「查看日志」马上能看到最新行
                if (warnLastFlushMs == 0L
                        || warnPendingLines >= WARN_FLUSH_BATCH_LINES
                        || (now - warnLastFlushMs) >= WARN_FLUSH_INTERVAL_MS) {
                    flushWarnLogLocked(false);
                }
            }
        } catch (Throwable ignored) {
        }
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
