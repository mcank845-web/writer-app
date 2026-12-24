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

    public static void writeCrashLog(File rootDir, Throwable t) {
        try {
            File logsDir = new File(rootDir, "logs");
            ensureDir(logsDir);
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            pw.println("UTC=" + System.currentTimeMillis());
            t.printStackTrace(pw);
            pw.flush();
            atomicWriteUtf8(new File(logsDir, "crash-latest.txt"), sw.toString());
        } catch (Throwable ignored) {
        }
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
