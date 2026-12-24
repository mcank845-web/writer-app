package io.github.mcank845.writer;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 码字台 Android WebView 壳（包名固定 io.github.mcank845.writer）。
 * 负责：
 * - 平台适配（关闭 force-dark、edge-to-edge/IME 内边距、单层返回键分发、原生横屏锁定、冷启动占位）
 * - 进程内串行文件存储队列（index.json + chapters/<id>.json + 原子写）
 * - SAF 持久化工作区与每日自动备份（_备份/写作台-YYYYMMDD.json）
 */
public final class MainActivity extends Activity {

    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_PICK_WORKSPACE = 1002;
    private static final int REQ_LEGACY_WRITE_PERM = 1003;
    private static final int REQ_PICK_IMAGE = 1004;

    private final ExecutorService serialIo = Executors.newSingleThreadExecutor();
    private final ExecutorService aiNetExecutor = Executors.newSingleThreadExecutor();
    private WriterFileStore store;
    private WriterAiService aiService;
    private DevDebugServer devDebugServer;
    private final long appStartMs = System.currentTimeMillis();
    private WebView webView;
    private TextView splashOverlay;

    private ValueCallback<Uri[]> pendingFileChooserCb;
    private int pendingTreeReqId = -1;
    private int pendingImageReqId = -1;
    private int pendingDownloadReqId = -1;
    private JSONObject pendingDownloadPayload;
    private long lastBackPressMs = 0L;
    private String lastCrashSummary;
    private volatile int currentOrientation = Configuration.ORIENTATION_UNDEFINED;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final File dataRoot = new File(getFilesDir(), "writer_data");
        Thread.UncaughtExceptionHandler prevHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            AtomicFileOps.writeCrashLog(dataRoot, throwable);
            if (prevHandler != null) prevHandler.uncaughtException(thread, throwable);
        });

        lastCrashSummary = AtomicFileOps.consumeLastCrashSummary(dataRoot);
        currentOrientation = getResources().getConfiguration().orientation;
        store = new WriterFileStore(dataRoot);
        aiService = new WriterAiService(getFilesDir(), dataRoot);
        // v2.0.7 开发者版：本地调试服务默认关闭，仅在用户于设置页手动开启后才监听 127.0.0.1:17890
        String verName = "2.0.7";
        int verCode = 20007;
        try {
            PackageInfo self = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (self.versionName != null) verName = self.versionName;
            verCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? (int) self.getLongVersionCode()
                    : self.versionCode;
        } catch (Throwable ignored) {
        }
        devDebugServer = new DevDebugServer(
                dataRoot,
                getPackageName(),
                verName,
                verCode,
                appStartMs,
                (execId, cmd, argsJson) -> {
                    final String script = "window.__devExec && window.__devExec("
                            + jsQuote(execId) + ","
                            + jsQuote(cmd) + ","
                            + jsQuote(argsJson == null ? "{}" : argsJson) + ")";
                    runOnUiThread(() -> {
                        if (webView != null) {
                            webView.evaluateJavascript(script, null);
                        } else if (devDebugServer != null) {
                            devDebugServer.completeExec(execId, "{\"ok\":false,\"err\":\"webview destroyed\"}");
                        }
                    });
                }
        );

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#F7EFD9"));
        applySystemAndImeInsets(root);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#F5ECD9"));
        configureWebSettings(webView.getSettings());

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // 只允许本地资源页面；不放行外部在线跳转
                Uri u = request.getUrl();
                return u == null || !"file".equalsIgnoreCase(u.getScheme());
            }

            /**
             * v1.4.0 P0-2：插图专用取图通路。
             * 网页里写 https://writer.local/img/<id>，这里直接把 images/<id>.* 以流回给 WebView，
             * 大图不过 base64、不进内存中转，避免 OOM。
             */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request == null ? null : request.getUrl();
                String path = u == null ? null : u.getPath();
                if (u != null && "writer.local".equals(u.getHost()) && path != null && path.startsWith("/img/")) {
                    String id = path.substring("/img/".length());
                    File f = store.imageFile(id);
                    if (f == null || !f.isFile()) {
                        return emptyResource("图片不存在: " + id);
                    }
                    try {
                        WebResourceResponse resp = new WebResourceResponse(
                                imageMimeOf(f.getName()),
                                null,
                                new FileInputStream(f)
                        );
                        Map<String, String> hdr = new HashMap<>();
                        hdr.put("Cache-Control", "public, max-age=31536000, immutable");
                        resp.setResponseHeaders(hdr);
                        return resp;
                    } catch (Throwable t) {
                        return emptyResource("图片读取失败: " + id);
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                hideSplash();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams
            ) {
                if (pendingFileChooserCb != null) {
                    pendingFileChooserCb.onReceiveValue(null);
                }
                pendingFileChooserCb = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    pendingFileChooserCb = null;
                    return false;
                }
            }
        });

        webView.addJavascriptInterface(new WriterJsBridge(), "WriterNative");

        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        splashOverlay = new TextView(this);
        splashOverlay.setText("码字台");
        splashOverlay.setTextSize(18f);
        splashOverlay.setTextColor(Color.parseColor("#8A7F6D"));
        splashOverlay.setBackgroundColor(Color.parseColor("#F5ECD9"));
        splashOverlay.setGravity(Gravity.CENTER);
        root.addView(splashOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(root);
        webView.loadUrl("file:///android_asset/writer.html");
    }

    private void hideSplash() {
        if (splashOverlay != null && splashOverlay.getVisibility() == View.VISIBLE) {
            splashOverlay.postDelayed(() -> {
                if (splashOverlay != null) splashOverlay.setVisibility(View.GONE);
            }, 60);
        }
    }

    private boolean isLandscapeNow(View v) {
        int ori = currentOrientation;
        if (ori == Configuration.ORIENTATION_LANDSCAPE) return true;
        if (ori == Configuration.ORIENTATION_PORTRAIT) return false;
        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private void refreshLayoutAndInsets() {
        View decor = getWindow().getDecorView();
        decor.requestApplyInsets();
        if (webView != null) {
            webView.requestLayout();
            webView.evaluateJavascript("window.__writerOnNativeResize && window.__writerOnNativeResize()", null);
        }
    }

    private void applySystemAndImeInsets(View root) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                boolean landscape = isLandscapeNow(v);
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                int bottom = Math.max(bars.bottom, ime.bottom);
                if (landscape) {
                    // 横屏不给 WebView 容器扣左右 cutout/nav padding，让 WebView 铺满全屏宽；
                    // 仅将 top/bottom 扣掉，其余单侧刘海安全区透传给 CSS env(safe-area-inset-left/right)
                    int top = bars.top;
                    v.setPadding(0, top, 0, bottom);
                    return insets.inset(0, top, 0, bottom);
                }
                // 竖屏：root 消化四周安全区，并明确通过 insets.inset(...) 将子视图 insets 归零，
                // 避免 return CONSUMED 导致横转竖后 WebView 残留旧的 env(safe-area-inset-right)
                int left = Math.max(bars.left, cut.left);
                int top = Math.max(bars.top, cut.top);
                int right = Math.max(bars.right, cut.right);
                int pBottom = Math.max(bottom, cut.bottom);
                v.setPadding(left, top, right, pBottom);
                return insets.inset(left, top, right, pBottom);
            });
        } else {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                boolean landscape = isLandscapeNow(v);
                int top = insets.getSystemWindowInsetTop();
                int bottom = insets.getSystemWindowInsetBottom();
                if (landscape) {
                    v.setPadding(0, top, 0, bottom);
                    return insets.replaceSystemWindowInsets(
                            insets.getSystemWindowInsetLeft(),
                            0,
                            insets.getSystemWindowInsetRight(),
                            0
                    );
                }
                v.setPadding(
                        insets.getSystemWindowInsetLeft(),
                        top,
                        insets.getSystemWindowInsetRight(),
                        bottom
                );
                return insets.replaceSystemWindowInsets(0, 0, 0, 0);
            });
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig != null && newConfig.orientation != Configuration.ORIENTATION_UNDEFINED) {
            currentOrientation = newConfig.orientation;
        }
        if (webView != null) {
            webView.post(this::refreshLayoutAndInsets);
            webView.postDelayed(this::refreshLayoutAndInsets, 100);
            webView.postDelayed(this::refreshLayoutAndInsets, 280);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @SuppressWarnings("deprecation")
    private void configureWebSettings(WebSettings ws) {
        ws.setJavaScriptEnabled(true);
        // 红线：关闭全部浏览器持久化存储，仅留进程内文件桥一份真相
        ws.setDomStorageEnabled(false);
        ws.setDatabaseEnabled(false);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setTextZoom(100);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ws.setAlgorithmicDarkeningAllowed(false);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ws.setForceDark(WebSettings.FORCE_DARK_OFF);
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (webView == null) {
            finish();
            return;
        }
        webView.evaluateJavascript("window.__writerCanGoBack && window.__writerCanGoBack()", value -> {
            if ("true".equals(value)) {
                webView.evaluateJavascript("window.__writerGoBack && window.__writerGoBack()", null);
            } else {
                long now = System.currentTimeMillis();
                if (now - lastBackPressMs < 2000L) {
                    finish();
                } else {
                    lastBackPressMs = now;
                    Toast.makeText(this, "再按一次退出码字台", Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    @Override
    protected void onPause() {
        if (webView != null) {
            webView.evaluateJavascript("window.__writerFlushOnPause && window.__writerFlushOnPause()", null);
        }
        // v2.0.1-developer：切后台时把攒在内存里的诊断日志强 flush（含 fsync），保证不丢现场
        try {
            AtomicFileOps.flushWarnLogSync(new File(getFilesDir(), "writer_data"));
        } catch (Throwable ignored) {
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        // v2.0.1-developer：退出前再强 flush 一次（进程被回收前的最后一次机会）
        try {
            AtomicFileOps.flushWarnLogSync(new File(getFilesDir(), "writer_data"));
        } catch (Throwable ignored) {
        }
        // v2.0.7：退出/销毁时关闭调试服务并立即作废 Token
        if (devDebugServer != null) {
            try { devDebugServer.stop(); } catch (Throwable ignored) {}
            devDebugServer = null;
        }
        if (webView != null) {
            webView.removeJavascriptInterface("WriterNative");
            webView.destroy();
            webView = null;
        }
        serialIo.shutdown();
        aiNetExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQ_FILE_CHOOSER) {
            if (pendingFileChooserCb != null) {
                Uri[] results = null;
                if (resultCode == RESULT_OK && data != null) {
                    if (data.getClipData() != null) {
                        int count = data.getClipData().getItemCount();
                        results = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            results[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    }
                }
                pendingFileChooserCb.onReceiveValue(results);
                pendingFileChooserCb = null;
            }
            return;
        }

        if (requestCode == REQ_PICK_IMAGE) {
            int reqId = pendingImageReqId;
            pendingImageReqId = -1;
            if (reqId < 0) return;
            Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
            if (uri == null) {
                sendJsResult(reqId, true, imageFail("已取消选图", true));
                return;
            }
            // 解码/压缩/落盘都在 IO 线程，主线程只负责拉起选图器
            serialIo.execute(() -> sendJsResult(reqId, true, importImageUri(uri)));
            return;
        }

        if (requestCode == REQ_PICK_WORKSPACE) {
            int reqId = pendingTreeReqId;
            pendingTreeReqId = -1;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri treeUri = data.getData();
                serialIo.execute(() -> {
                    JSONObject res = SafWorkspaceHelper.saveTreePermissionResult(MainActivity.this, treeUri);
                    if (reqId >= 0) sendJsResult(reqId, true, res);
                });
            } else {
                JSONObject res = new JSONObject();
                try {
                    res.put("connected", SafWorkspaceHelper.isConnected(this));
                    res.put("label", SafWorkspaceHelper.getTreeLabel(this));
                } catch (Exception ignored) {
                }
                if (reqId >= 0) sendJsResult(reqId, true, res);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LEGACY_WRITE_PERM) {
            int reqId = pendingDownloadReqId;
            JSONObject payload = pendingDownloadPayload;
            pendingDownloadReqId = -1;
            pendingDownloadPayload = null;
            if (reqId < 0 || payload == null) return;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                serialIo.execute(() -> {
                    byte[] bytes = Base64.decode(payload.optString("base64", ""), Base64.DEFAULT);
                    JSONObject res = SafWorkspaceHelper.exportToDownloads(
                            MainActivity.this,
                            payload.optString("name", "export.txt"),
                            payload.optString("mime", "text/plain"),
                            bytes
                    );
                    sendJsResult(reqId, true, res);
                });
            } else {
                JSONObject res = new JSONObject();
                try {
                    res.put("ok", false);
                    res.put("msg", "未授予存储权限，无法保存到 Download");
                } catch (Exception ignored) {
                }
                sendJsResult(reqId, true, res);
            }
        }
    }

    public static final int MAX_BRIDGE_PAYLOAD = 8 * 1024 * 1024;

    private void sendJsResult(int reqId, boolean ok, Object payload) {
        if (webView == null) return;
        final String jsArg;
        if (payload == null) {
            jsArg = "null";
        } else {
            long estBytes = (payload instanceof JSONObject || payload instanceof JSONArray)
                    ? WriterFileStore.estimateJsonUtf8Bytes(payload)
                    : WriterFileStore.estimateJsonUtf8Bytes(String.valueOf(payload));
            if (estBytes > MAX_BRIDGE_PAYLOAD) {
                String mbStr = String.format(java.util.Locale.US, "%.1f", estBytes / (1024.0d * 1024.0d));
                AtomicFileOps.writeWarnLog(
                        new File(getFilesDir(), "writer_data"),
                        "RESP_TOO_LARGE",
                        "reqId=" + reqId + " 响应约 " + mbStr + " MB（超过 8 MB），已拒绝回传"
                );
                JSONObject errObj = new JSONObject();
                try {
                    errObj.put("ok", false);
                    errObj.put("msg", "响应过大（" + mbStr + " MB），已拒绝回传");
                } catch (org.json.JSONException ignored) {
                }
                jsArg = escapeJsText(errObj.toString());
                ok = true;
            } else if (payload instanceof JSONObject || payload instanceof JSONArray) {
                String raw = payload.toString();
                byte[] utf8 = raw.getBytes(StandardCharsets.UTF_8);
                if (utf8.length > MAX_BRIDGE_PAYLOAD) {
                    String mbStr = String.format(java.util.Locale.US, "%.1f", utf8.length / (1024.0d * 1024.0d));
                    AtomicFileOps.writeWarnLog(
                            new File(getFilesDir(), "writer_data"),
                            "RESP_TOO_LARGE",
                            "reqId=" + reqId + " 序列化后 " + mbStr + " MB（超过 8 MB），已拒绝回传"
                    );
                    JSONObject errObj = new JSONObject();
                    try {
                        errObj.put("ok", false);
                        errObj.put("msg", "响应过大（" + mbStr + " MB），已拒绝回传");
                    } catch (org.json.JSONException ignored) {
                    }
                    jsArg = escapeJsText(errObj.toString());
                    ok = true;
                } else {
                    jsArg = escapeJsText(raw);
                }
            } else {
                jsArg = jsQuote(String.valueOf(payload));
            }
        }
        final String script = "window.__writerCb && window.__writerCb(" + reqId + "," + ok + "," + jsArg + ")";
        webView.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    /** 三处 evaluateJavascript 共用的转义：U+2028/U+2029 在 JS 里是换行符，不转义会截断脚本。 */
    private static String escapeJsText(String s) {
        return s.replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }

    private static String jsQuote(String s) {
        return escapeJsText(JSONObject.quote(s == null ? "" : s));
    }

    // ---------------- v1.4.0 P0-2：行内插图 ----------------

    private static WebResourceResponse emptyResource(String note) {
        return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
    }

    private static String imageMimeOf(String fileName) {
        String n = fileName == null ? "" : fileName.toLowerCase();
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".gif")) return "image/gif";
        return "image/jpeg";
    }

    private static JSONObject imageFail(String msg, boolean cancel) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("msg", msg == null ? "选图失败" : msg);
            if (cancel) out.put("cancel", true);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 从 content:// 读原始字节，硬上限 32 MB，超了直接拒绝（不读到内存爆炸）。 */
    private byte[] readUriBytes(Uri uri, int hardLimit) throws Exception {
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) throw new IllegalStateException("无法读取这张图片");
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = is.read(buf)) >= 0) {
                total += n;
                if (total > hardLimit) throw new IllegalStateException("图片超过 " + (hardLimit / (1024 * 1024)) + " MB，拒绝导入");
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private Bitmap decodeFullBitmap(byte[] raw) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                ImageDecoder.Source src = ImageDecoder.createSource(ByteBuffer.wrap(raw));
                return ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                    decoder.setTargetSampleSize(1);
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                });
            } catch (Throwable ignored) {
                // 落到 BitmapFactory 兜底
            }
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
    }

    /** 超过 8 MB 才走压缩：降分辨率 + 降质量，直到落进 8 MB 以内。dims[0]/dims[1] 回填像素尺寸。 */
    private byte[] compressToJpegUnderLimit(byte[] raw, int[] dims) throws Exception {
        Bitmap bmp = decodeFullBitmap(raw);
        if (bmp == null) throw new IllegalStateException("这张图读不出来（格式不支持）");
        int maxSide = 2000;
        Bitmap cur = bmp;
        try {
            for (int round = 0; round < 4; round++) {
                int longSide = Math.max(cur.getWidth(), cur.getHeight());
                Bitmap work = cur;
                if (longSide > maxSide) {
                    float s = ((float) maxSide) / longSide;
                    int nw = Math.max(1, Math.round(cur.getWidth() * s));
                    int nh = Math.max(1, Math.round(cur.getHeight() * s));
                    work = Bitmap.createScaledBitmap(cur, nw, nh, true);
                }
                for (int q = 85; q >= 55; q -= 10) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    work.compress(Bitmap.CompressFormat.JPEG, q, bos);
                    byte[] data = bos.toByteArray();
                    if (data.length <= WriterFileStore.IMAGE_MAX_BYTES) {
                        dims[0] = work.getWidth();
                        dims[1] = work.getHeight();
                        return data;
                    }
                }
                maxSide = Math.max(600, maxSide * 3 / 4);
            }
        } finally {
            try {
                if (cur != bmp) cur.recycle();
                bmp.recycle();
            } catch (Throwable ignored) {
            }
        }
        throw new IllegalStateException("这张图压缩后仍然超过 8 MB");
    }

    /** 选完图立刻落盘成 images/<uuid>.<ext>，只把 id 与尺寸回给网页；图片本体永远不过桥。 */
    private JSONObject importImageUri(Uri uri) {
        JSONObject out = new JSONObject();
        String id = UUID.randomUUID().toString();
        try {
            String mime = null;
            try {
                mime = getContentResolver().getType(uri);
            } catch (Exception ignored) {
            }
            String ext = ".jpg";
            if (mime != null && mime.startsWith("image/")) {
                String sub = mime.substring("image/".length()).toLowerCase();
                if ("png".equals(sub)) ext = ".png";
                else if ("webp".equals(sub)) ext = ".webp";
                else if ("gif".equals(sub)) ext = ".gif";
                else if ("jpeg".equals(sub) || "jpg".equals(sub)) ext = ".jpg";
            }

            JSONObject stBefore = store.imageStats();
            if (stBefore.optBoolean("ok", true) && stBefore.optLong("remainBytes", WriterFileStore.IMAGE_TOTAL_MAX_BYTES) <= 0L) {
                out.put("ok", false);
                out.put("errKind", "image-quota-exceeded");
                out.put("msg", "插图总容量已满 128 MB（共 " + stBefore.optLong("count", 0L) + " 张），请先清理旧插图后再插入");
                return out;
            }

            byte[] raw = readUriBytes(uri, (int) (WriterFileStore.IMAGE_MAX_BYTES * 4));
            int w = 0, h = 0;
            boolean compressed = false;
            byte[] data = raw;

            if (raw.length > WriterFileStore.IMAGE_MAX_BYTES) {
                int[] dims = new int[2];
                data = compressToJpegUnderLimit(raw, dims);
                w = dims[0];
                h = dims[1];
                ext = ".jpg";
                compressed = true;
                if (data == null || data.length > WriterFileStore.IMAGE_MAX_BYTES) {
                    out.put("ok", false);
                    out.put("errKind", "image-too-large");
                    out.put("msg", "单张插图压缩后仍超过 8 MB 上限，无法插入");
                    return out;
                }
            } else {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
                w = o.outWidth;
                h = o.outHeight;
                if (w <= 0 || h <= 0) throw new IllegalStateException("这张图读不出来（格式不支持）");
            }

            JSONObject saved = store.saveImage(id, ext, data);
            if (!saved.optBoolean("ok", false)) {
                out.put("ok", false);
                if (saved.has("errKind")) out.put("errKind", saved.optString("errKind", ""));
                out.put("msg", saved.optString("msg", "图片写入失败"));
                return out;
            }
            out.put("ok", true);
            out.put("id", id);
            out.put("ext", saved.optString("ext", ext));
            out.put("w", w);
            out.put("h", h);
            out.put("bytes", saved.optLong("bytes", data.length));
            out.put("usedBytes", saved.optLong("usedBytes", 0L));
            out.put("totalMaxBytes", saved.optLong("totalMaxBytes", WriterFileStore.IMAGE_TOTAL_MAX_BYTES));
            out.put("remainBytes", saved.optLong("remainBytes", 0L));
            out.put("compressed", compressed);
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

    /** 导出时把正文引用的图一起搬到目标目录旁边（工作区 <书>/images 或 Download/<书>/images）。 */
    private JSONObject exportImages(String dest, String bookFolder, JSONArray ids) {
        JSONObject out = new JSONObject();
        int okCount = 0;
        int failCount = 0;
        JSONArray failed = new JSONArray();
        try {
            if (ids != null) {
                for (int i = 0; i < ids.length(); i++) {
                    String id = ids.optString(i, "");
                    File f = store.imageFile(id);
                    if (f == null || !f.isFile()) {
                        failCount++;
                        failed.put(id);
                        continue;
                    }
                    byte[] bytes;
                    try {
                        bytes = AtomicFileOps.readAllBytes(f);
                    } catch (Exception e) {
                        failCount++;
                        failed.put(id);
                        continue;
                    }
                    String mime = imageMimeOf(f.getName());
                    String name = f.getName();
                    JSONObject r;
                    if ("download".equals(dest)) {
                        r = SafWorkspaceHelper.exportToDownloadsInFolder(this, bookFolder + "/images", name, mime, bytes);
                    } else {
                        r = SafWorkspaceHelper.writeWorkspaceBytesFile(this, bookFolder + "/images", name, mime, bytes);
                    }
                    if (r.optBoolean("ok", false)) okCount++;
                    else {
                        failCount++;
                        failed.put(id);
                    }
                }
            }
            out.put("ok", failCount == 0 && okCount > 0);
            out.put("okCount", okCount);
            out.put("failCount", failCount);
            out.put("failed", failed);
            out.put("dest", dest);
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

    private void sendAiChunk(String reqId, String delta) {
        if (webView == null || delta == null || delta.isEmpty()) return;
        final String script = "window.__aiChunk && window.__aiChunk(" + jsQuote(reqId) + "," + jsQuote(delta) + ")";
        webView.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private void sendAiDone(String reqId, JSONObject result) {
        if (webView == null || result == null) return;
        final String jsonStr = escapeJsText(result.toString());
        final String script = "window.__aiDone && window.__aiDone(" + jsQuote(reqId) + "," + jsonStr + ")";
        webView.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private void handleDownloadExport(int reqId, String name, String mime, byte[] bytes) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            JSONObject dlPayload = new JSONObject();
            try {
                dlPayload.put("name", name);
                dlPayload.put("mime", mime);
                dlPayload.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
            } catch (org.json.JSONException ignored) {
            }
            runOnUiThread(() -> {
                if (pendingDownloadReqId >= 0) {
                    sendJsResult(reqId, false, "已有进行中的下载导出请求");
                    return;
                }
                pendingDownloadReqId = reqId;
                pendingDownloadPayload = dlPayload;
                requestPermissions(
                        new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                        REQ_LEGACY_WRITE_PERM
                );
            });
            return;
        }
        JSONObject res = SafWorkspaceHelper.exportToDownloads(
                MainActivity.this,
                name,
                mime,
                bytes
        );
        sendJsResult(reqId, true, res);
    }

    @SuppressWarnings("deprecation")
    private void applyFullscreenFlags(boolean fullscreen) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController ctrl = getWindow().getInsetsController();
            if (ctrl != null) {
                if (fullscreen) {
                    ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    ctrl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    ctrl.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            }
        } else {
            View decor = getWindow().getDecorView();
            if (fullscreen) {
                decor.setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                );
            } else {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            }
        }
    }

    private final class WriterJsBridge {
        @JavascriptInterface
        public void devExecResult(String execId, String resultJson) {
            if (devDebugServer != null) {
                devDebugServer.completeExec(execId, resultJson);
            }
        }

        @JavascriptInterface
        public void postMessage(int reqId, String op, String jsonPayload) {
            if ("pickWorkspaceDir".equals(op)) {
                runOnUiThread(() -> {
                    if (pendingTreeReqId >= 0) {
                        sendJsResult(reqId, false, "已有进行中的目录选择请求");
                        return;
                    }
                    pendingTreeReqId = reqId;
                    try {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        intent.addFlags(
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        );
                        startActivityForResult(intent, REQ_PICK_WORKSPACE);
                    } catch (Exception e) {
                        pendingTreeReqId = -1;
                        sendJsResult(reqId, false, "无法打开系统目录选择器");
                    }
                });
                return;
            }

            if ("pickImage".equals(op)) {
                runOnUiThread(() -> {
                    if (pendingImageReqId >= 0) {
                        sendJsResult(reqId, true, imageFail("已有进行中的选图请求", false));
                        return;
                    }
                    pendingImageReqId = reqId;
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("image/*");
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        startActivityForResult(intent, REQ_PICK_IMAGE);
                    } catch (Exception e) {
                        try {
                            Intent pick = new Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
                            pick.setType("image/*");
                            startActivityForResult(pick, REQ_PICK_IMAGE);
                        } catch (Exception e2) {
                            pendingImageReqId = -1;
                            sendJsResult(reqId, true, imageFail("无法打开系统选图器", false));
                        }
                    }
                });
                return;
            }

            if ("setLandscape".equals(op)) {
                runOnUiThread(() -> {
                    try {
                        JSONObject p = new JSONObject(jsonPayload);
                        boolean landscape = p.optBoolean("landscape", false);
                        setRequestedOrientation(landscape
                                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                        applyFullscreenFlags(landscape);
                        if (webView != null) {
                            webView.postDelayed(() -> {
                                View decor = getWindow().getDecorView();
                                decor.requestApplyInsets();
                                if (webView != null) webView.requestLayout();
                            }, 120);
                        }
                        JSONObject ok = new JSONObject();
                        ok.put("ok", true);
                        sendJsResult(reqId, true, ok);
                    } catch (Exception e) {
                        sendJsResult(reqId, false, e.getMessage());
                    }
                });
                return;
            }

            if ("setFullscreen".equals(op)) {
                runOnUiThread(() -> {
                    try {
                        JSONObject p = new JSONObject(jsonPayload);
                        applyFullscreenFlags(p.optBoolean("fullscreen", false));
                        JSONObject ok = new JSONObject();
                        ok.put("ok", true);
                        sendJsResult(reqId, true, ok);
                    } catch (Exception e) {
                        sendJsResult(reqId, false, e.getMessage());
                    }
                });
                return;
            }

            if ("aiCheck".equals(op) || "aiCheckConflicts".equals(op) || "aiSummarize".equals(op) || "aiExtractItems".equals(op) || "aiCompressRange".equals(op)) {
                aiNetExecutor.execute(() -> {
                    String aiReqId = String.valueOf(reqId);
                    try {
                        JSONObject p = (jsonPayload == null || jsonPayload.isEmpty())
                                ? new JSONObject()
                                : new JSONObject(jsonPayload);
                        if (!p.optString("reqId", "").isEmpty()) {
                            aiReqId = p.optString("reqId");
                        } else {
                            p.put("reqId", aiReqId);
                        }
                        final String cbReqId = aiReqId;
                        JSONObject res;
                        if ("aiCheckConflicts".equals(op)) {
                            res = aiService.aiCheckConflicts(p, (id, delta) -> sendAiChunk(id, delta));
                        } else if ("aiSummarize".equals(op)) {
                            res = aiService.aiSummarize(p, (id, delta) -> sendAiChunk(id, delta));
                        } else if ("aiExtractItems".equals(op)) {
                            res = aiService.aiExtractItems(p, (id, delta) -> sendAiChunk(id, delta));
                        } else if ("aiCompressRange".equals(op)) {
                            res = aiService.aiCompressRange(p, (id, delta) -> sendAiChunk(id, delta));
                        } else {
                            res = aiService.aiCheck(p, (id, delta) -> sendAiChunk(id, delta));
                        }
                        sendAiDone(cbReqId, res);
                        sendJsResult(reqId, true, res);
                    } catch (Throwable t) {
                        AtomicFileOps.writeCrashLog(new File(getFilesDir(), "writer_data"), t);
                        JSONObject err = new JSONObject();
                        try {
                            err.put("ok", false);
                            err.put("errKind", "offline");
                            err.put("error", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                            err.put("issues", new JSONArray());
                            err.put("conflicts", new JSONArray());
                            err.put("items", new JSONArray());
                            err.put("summary", "");
                        } catch (Exception ignored) {
                        }
                        sendAiDone(aiReqId, err);
                        sendJsResult(reqId, true, err);
                    }
                });
                return;
            }

            if ("aiCancelChat".equals(op)) {
                aiService.cancelChat();
                JSONObject ok = new JSONObject();
                try { ok.put("ok", true); } catch (Exception ignored) {}
                sendJsResult(reqId, true, ok);
                return;
            }

            if ("aiChat".equals(op)) {
                aiNetExecutor.execute(() -> {
                    String aiReqId = String.valueOf(reqId);
                    try {
                        JSONObject p = (jsonPayload == null || jsonPayload.isEmpty())
                                ? new JSONObject()
                                : new JSONObject(jsonPayload);
                        if (!p.optString("reqId", "").isEmpty()) {
                            aiReqId = p.optString("reqId");
                        } else {
                            p.put("reqId", aiReqId);
                        }
                        final String cbReqId = aiReqId;
                        WriterAiService.ReadOnlyLibrary roLib = new WriterAiService.ReadOnlyLibrary() {
                            @Override
                            public JSONArray getActiveBooks() {
                                return store.snapshotActiveBooks();   // 锁内快照，AI 线程只读自己的副本
                            }

                            @Override
                            public JSONObject listChapters(String bookId, String shardId) {
                                return store.snapshotChapters(bookId, shardId);   // 同上，不把活体交给后台线程
                            }

                            @Override
                            public JSONObject loadChapter(String chapterId) {
                                try {
                                    return store.loadChapter(chapterId);
                                } catch (Exception e) {
                                    return new JSONObject();
                                }
                            }
                        };
                        JSONObject res = aiService.aiChat(p, roLib, (id, delta) -> sendAiChunk(id, delta));
                        sendAiDone(cbReqId, res);
                        sendJsResult(reqId, true, res);
                    } catch (Throwable t) {
                        AtomicFileOps.writeCrashLog(new File(getFilesDir(), "writer_data"), t);
                        JSONObject err = new JSONObject();
                        try {
                            err.put("ok", false);
                            err.put("errKind", "offline");
                            err.put("error", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                        } catch (Exception ignored) {
                        }
                        sendAiDone(aiReqId, err);
                        sendJsResult(reqId, true, err);
                    }
                });
                return;
            }

            if ("aiListModels".equals(op) || "aiTestConn".equals(op)) {
                aiNetExecutor.execute(() -> {
                    try {
                        JSONObject p = (jsonPayload == null || jsonPayload.isEmpty())
                                ? new JSONObject()
                                : new JSONObject(jsonPayload);
                        JSONObject res = "aiListModels".equals(op)
                                ? aiService.aiListModels(p)
                                : aiService.aiTestConn(p);
                        sendJsResult(reqId, true, res);
                    } catch (Throwable t) {
                        AtomicFileOps.writeCrashLog(new File(getFilesDir(), "writer_data"), t);
                        sendJsResult(reqId, false, t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                    }
                });
                return;
            }

            // 所有存储与文件 I/O 全部走单线程串行队列，避免并发覆盖冲突
            serialIo.execute(() -> {
                try {
                    JSONObject p = (jsonPayload == null || jsonPayload.isEmpty())
                            ? new JSONObject()
                            : new JSONObject(jsonPayload);

                    switch (op) {
                        case "initSnapshot": {
                            boolean connected = SafWorkspaceHelper.isConnected(MainActivity.this);
                            String label = connected ? SafWorkspaceHelper.getTreeLabel(MainActivity.this) : "";
                            JSONObject snap = store.initSnapshot(connected, label, lastCrashSummary);
                            lastCrashSummary = null;
                            sendJsResult(reqId, true, snap);
                            break;
                        }
                        case "sAll": {
                            String st = p.optString("store");
                            if ("books".equals(st)) {
                                sendJsResult(reqId, true, store.getActiveBooks());
                            } else if ("chapters".equals(st)) {
                                AtomicFileOps.writeWarnLog(
                                        new File(getFilesDir(), "writer_data"),
                                        "DEPRECATED_SALL",
                                        "前端调用了已废弃的 sAll('chapters')，已返回空数组，请改用 listChapters/loadChapter"
                                );
                                sendJsResult(reqId, true, new JSONArray());
                            } else {
                                sendJsResult(reqId, true, new JSONArray());
                            }
                            break;
                        }
                        case "listChapters": {
                            sendJsResult(reqId, true, store.listChapters(
                                    p.optString("bookId", ""),
                                    p.optString("shardId", "")
                            ));
                            break;
                        }
                        case "loadChapter": {
                            sendJsResult(reqId, true, store.loadChapter(p.optString("chapterId", "")));
                            break;
                        }
                        case "repairIndex": {
                            sendJsResult(reqId, true, store.repairIndexFromChapterFiles());
                            break;
                        }
                        case "getExistingIds": {
                            sendJsResult(reqId, true, store.getExistingIds());
                            break;
                        }
                        case "verifyLibrary": {
                            sendJsResult(reqId, true, store.verifyBooksChapters(p.optJSONArray("expectations")));
                            break;
                        }
                        case "saveImportRollback": {
                            sendJsResult(reqId, true, store.saveImportRollback());
                            break;
                        }
                        case "restoreImportRollback": {
                            sendJsResult(reqId, true, store.restoreImportRollback());
                            break;
                        }
                        case "backupDownload": {
                            String name = p.optString("name", "码字库备份.json");
                            String jsonText = store.buildDailyBackupJson(System.currentTimeMillis());
                            byte[] bytes = jsonText.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            handleDownloadExport(reqId, name, "application/json", bytes);
                            break;
                        }
                        case "sGet": {
                            JSONObject res = store.sGet(p.optString("store"), p.optString("key"));
                            sendJsResult(reqId, true, res);
                            break;
                        }
                        case "sPut": {
                            JSONObject res = store.sPut(p.optString("store"), p.getJSONObject("value"));
                            sendJsResult(reqId, true, res);
                            break;
                        }
                        case "sDel": {
                            JSONObject res = store.sDel(
                                    p.optString("store"),
                                    p.optString("key"),
                                    p.optString("reason", "user")
                            );
                            sendJsResult(reqId, true, res);
                            break;
                        }
                        case "snapshotSave": {
                            sendJsResult(reqId, true, store.snapSave(p));                            break;
                        }
                        case "snapshotCount": {
                            sendJsResult(reqId, true, store.snapCount(p.optString("chapterId", "")));
                            break;
                        }
                        case "snapshotList": {
                            sendJsResult(reqId, true, store.snapList(p.optString("chapterId", "")));
                            break;
                        }
                        case "snapshotRead": {
                            sendJsResult(reqId, true, store.snapRead(
                                    p.optString("chapterId", ""),
                                    p.optString("name", "")
                            ));
                            break;
                        }
                        case "snapshotDelete": {
                            JSONObject dr = store.snapDelete(
                                    p.optString("chapterId", ""),
                                    p.optString("name", "")
                            );
                            sendJsResult(reqId, dr.optBoolean("ok", false), dr);
                            break;
                        }
                        case "snapshotDrill": {
                            JSONObject res = store.snapRestoreDrill(p.optString("chapterId", ""));
                            sendJsResult(reqId, res.optBoolean("ok", false), res);
                            break;
                        }
                        case "replaceLibrary": {
                            JSONObject res = store.replaceLibrary(
                                    p.getJSONArray("books"),
                                    p.getJSONArray("chapters")
                            );
                            sendJsResult(reqId, true, res);
                            break;
                        }
                        case "appendLibrary": {
                            JSONObject res = store.appendLibrary(
                                    p.getJSONArray("books"),
                                    p.getJSONArray("chapters")
                            );
                            sendJsResult(reqId, true, res);
                            break;
                        }
                        case "setPending": {
                            store.setPending(p);
                            JSONObject ok = new JSONObject();
                            ok.put("ok", true);
                            sendJsResult(reqId, true, ok);
                            break;
                        }
                        case "clearPending": {
                            store.clearPending();
                            JSONObject ok = new JSONObject();
                            ok.put("ok", true);
                            sendJsResult(reqId, true, ok);
                            break;
                        }
                        case "deleteImage": {
                            // R5：删除结果一律判返回值，失败要把原因带回前端
                            sendJsResult(reqId, true, store.deleteImage(p.optString("id", "")));
                            break;
                        }
                        case "imageStats": {
                            sendJsResult(reqId, true, store.imageStats());
                            break;
                        }
                        case "exportImages": {
                            sendJsResult(reqId, true, exportImages(
                                    p.optString("dest", "workspace"),
                                    p.optString("bookFolder", "《未命名》"),
                                    p.optJSONArray("ids")
                            ));
                            break;
                        }
                        case "writeWorkspace": {
                            String bookFolder = p.optString("bookFolder", "《未命名》");
                            String fileName = p.optString("fileName", "未命名.txt");
                            String mime = p.optString("mime", "text/plain");
                            String b64 = p.optString("base64", "");
                            JSONObject res;
                            if (!b64.isEmpty()) {
                                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                                res = SafWorkspaceHelper.writeWorkspaceBytesFile(
                                        MainActivity.this,
                                        bookFolder,
                                        fileName,
                                        mime,
                                        bytes
                                );
                            } else {
                                boolean addBom = p.optBoolean("addBom", fileName.toLowerCase().endsWith(".txt"));
                                res = SafWorkspaceHelper.writeWorkspaceTextFile(
                                        MainActivity.this,
                                        bookFolder,
                                        fileName,
                                        mime,
                                        p.optString("text", ""),
                                        addBom
                                );
                            }
                            sendJsResult(reqId, true, res);
                            break;
                        }
                        case "ensureDailyBackup": {
                            if (!SafWorkspaceHelper.isConnected(MainActivity.this)) {
                                JSONObject out = new JSONObject();
                                out.put("ok", false);
                                out.put("notConnected", true);
                                sendJsResult(reqId, true, out);
                                break;
                            }
                            String ymd = p.optString("ymd", "");
                            if (ymd.isEmpty()) {
                                ymd = AtomicFileOps.utcPlus8Ymd(System.currentTimeMillis());
                            }
                            boolean force = p.optBoolean("force", false);
                            String fileName = "写作台-" + ymd + ".json";
                            if (!force && ymd.equals(store.getLastAutoBackupYmd())
                                    && SafWorkspaceHelper.backupFileExists(MainActivity.this, fileName)) {
                                JSONObject out = new JSONObject();
                                out.put("ok", true);
                                out.put("wrote", false);
                                sendJsResult(reqId, true, out);
                                break;
                            }
                            String jsonText = store.buildDailyBackupJson(System.currentTimeMillis());
                            JSONObject wRes = SafWorkspaceHelper.writeWorkspaceTextFile(
                                    MainActivity.this,
                                    SafWorkspaceHelper.BACKUP_SUBDIR,
                                    fileName,
                                    "application/json",
                                    jsonText,
                                    false
                            );
                            if (wRes.optBoolean("ok", false)) {
                                store.setLastAutoBackupYmd(ymd);
                                int keepMax = p.optInt("keep", 30);
                                if (keepMax < 1) keepMax = 1;
                                if (keepMax > 60) keepMax = 60;
                                SafWorkspaceHelper.pruneOldAutoBackups(MainActivity.this, keepMax);
                                wRes.put("wrote", true);
                            }
                            sendJsResult(reqId, true, wRes);
                            break;
                        }
                        case "listAutoBackups": {
                            sendJsResult(reqId, true, SafWorkspaceHelper.listAutoBackups(MainActivity.this));
                            break;
                        }
                        case "readAutoBackup": {
                            sendJsResult(reqId, true, SafWorkspaceHelper.readAutoBackup(
                                    MainActivity.this,
                                    p.optString("name", "")
                            ));
                            break;
                        }
                        case "listRecycle": {
                            sendJsResult(reqId, true, store.listRecycle());
                            break;
                        }
                        case "restoreRecycle": {
                            sendJsResult(reqId, true, store.restoreRecycle(
                                    p.optString("kind", ""),
                                    p.optString("id", "")
                            ));
                            break;
                        }
                        case "purgeRecycle": {
                            sendJsResult(reqId, true, store.purgeRecycle(
                                    p.optString("kind", ""),
                                    p.optString("id", "")
                            ));
                            break;
                        }
                        case "exportDownload": {
                            byte[] bytes = Base64.decode(p.optString("base64", ""), Base64.DEFAULT);
                            handleDownloadExport(
                                    reqId,
                                    p.optString("name", "export.txt"),
                                    p.optString("mime", "text/plain"),
                                    bytes
                            );
                            break;
                        }
                        case "aiGetCfg": {
                            sendJsResult(reqId, true, aiService.aiGetCfg());
                            break;
                        }
                        case "aiSetCfg": {
                            sendJsResult(reqId, true, aiService.aiSetCfg(p));
                            break;
                        }
                        case "aiLedger": {
                            sendJsResult(reqId, true, aiService.aiLedger(p.optInt("limit", 50)));
                            break;
                        }
                        case "aiGetSeen": {
                            sendJsResult(reqId, true, aiService.aiGetSeen(p.optString("chapterId", "")));
                            break;
                        }
                        case "aiAddSeen": {
                            sendJsResult(reqId, true, aiService.aiAddSeen(
                                    p.optString("chapterId", ""),
                                    p.optJSONArray("items"),
                                    p.optBoolean("ignored", false)
                            ));
                            break;
                        }
                        case "aiListHistory": {
                            sendJsResult(reqId, true, aiService.aiListHistory());
                            break;
                        }
                        case "aiAddHistory": {
                            sendJsResult(reqId, true, aiService.aiAddHistory(p));
                            break;
                        }
                        case "aiGetLastFail": {
                            sendJsResult(reqId, true, aiService.aiGetLastFail());
                            break;
                        }
                        case "chatListSessions": {
                            sendJsResult(reqId, true, aiService.chatListSessions());
                            break;
                        }
                        case "chatLoadSession": {
                            sendJsResult(reqId, true, aiService.chatLoadSession(p.optString("sessionId", "")));
                            break;
                        }
                        case "chatSaveSession": {
                            sendJsResult(reqId, true, aiService.chatSaveSession(p.optJSONObject("session")));
                            break;
                        }
                        case "chatDeleteSession": {
                            sendJsResult(reqId, true, aiService.chatDeleteSession(p.optString("sessionId", "")));
                            break;
                        }
                        case "memGet": {
                            sendJsResult(reqId, true, readMemoryFile(p.optString("name", "")));
                            break;
                        }
                        case "memPut": {
                            sendJsResult(reqId, true, writeMemoryFile(p.optString("name", ""), p.optString("text", "")));
                            break;
                        }
                        case "readLogs": {
                            // v2.0.1-developer：先把内存里攒的日志落盘，保证「查看日志」看到最新行
                            AtomicFileOps.flushWarnLog(new File(getFilesDir(), "writer_data"));
                            sendJsResult(reqId, true, readAppLogs());
                            break;
                        }
                        case "logProbe": {
                            String tag = p.optString("tag", "vp");
                            String line = p.optString("line", "");
                            AtomicFileOps.writeWarnLog(
                                    new File(getFilesDir(), "writer_data"),
                                    "VP_" + tag,
                                    line
                            );
                            JSONObject ok = new JSONObject();
                            ok.put("ok", true);
                            sendJsResult(reqId, true, ok);
                            break;
                        }
                        case "logEvent": {
                            // v2.0.1-developer：前端埋点统一入口（JS 侧已按红线裁好，只带结构性信息）
                            String level = p.optString("level", "");
                            String tag = p.optString("tag", "EV");
                            String line = p.optString("line", "");
                            AtomicFileOps.writeWarnLog(
                                    new File(getFilesDir(), "writer_data"),
                                    level,
                                    tag,
                                    line
                            );
                            JSONObject ok = new JSONObject();
                            ok.put("ok", true);
                            sendJsResult(reqId, true, ok);
                            break;
                        }
                        case "debugStatus": {
                            JSONObject st = devDebugServer != null
                                    ? devDebugServer.getStatus()
                                    : new JSONObject().put("ok", false).put("running", false).put("error", "unavailable");
                            sendJsResult(reqId, true, st);
                            break;
                        }
                        case "debugStart": {
                            JSONObject st = devDebugServer != null
                                    ? devDebugServer.start()
                                    : new JSONObject().put("ok", false).put("running", false).put("error", "unavailable");
                            sendJsResult(reqId, true, st);
                            break;
                        }
                        case "debugStop": {
                            JSONObject st = devDebugServer != null
                                    ? devDebugServer.stop()
                                    : new JSONObject().put("ok", true).put("running", false);
                            sendJsResult(reqId, true, st);
                            break;
                        }
                        case "debugCopyToken": {
                            String tok = devDebugServer != null ? devDebugServer.getActiveTokenForClipboard() : null;
                            JSONObject res = new JSONObject();
                            if (tok == null || tok.isEmpty()) {
                                res.put("ok", false);
                                res.put("err", "service not running");
                            } else {
                                final String tokenToCopy = tok;
                                runOnUiThread(() -> {
                                    try {
                                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                                        if (cm != null) {
                                            cm.setPrimaryClip(ClipData.newPlainText("writer-debug-token", tokenToCopy));
                                        }
                                    } catch (Throwable ignored) {}
                                });
                                // 安全红线：仅返回成功标记，不把完整 Token 回传进日志/JS
                                res.put("ok", true);
                            }
                            sendJsResult(reqId, true, res);
                            break;
                        }
                        case "saveLogs": {
                            // v2.0.1-developer：「下载日志」——设备信息 + 各日志文件，落进 Download
                            AtomicFileOps.flushWarnLogSync(new File(getFilesDir(), "writer_data"));
                            JSONObject res;
                            try {
                                res = writeLogsToDownload();
                            } catch (Throwable t) {
                                res = new JSONObject();
                                try {
                                    res.put("ok", false);
                                    res.put("msg", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                                } catch (Exception ignored) {
                                }
                            }
                            sendJsResult(reqId, true, res);
                            break;
                        }
                        default:
                            sendJsResult(reqId, false, "unknown-op:" + op);
                    }
                } catch (Throwable t) {
                    AtomicFileOps.writeCrashLog(new File(getFilesDir(), "writer_data"), t);
                    sendJsResult(reqId, false, t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                }
            });
        }
    }

    private JSONObject readAppLogs() {
        JSONObject out = new JSONObject();
        JSONArray filesArr = new JSONArray();
        try {
            File logsDir = new File(new File(getFilesDir(), "writer_data"), "logs");
            if (logsDir.exists() && logsDir.isDirectory()) {
                File[] list = logsDir.listFiles();
                if (list != null) {
                    Arrays.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                    for (File f : list) {
                        if (!f.isFile()) continue;
                        String text = new String(AtomicFileOps.readAllBytes(f), StandardCharsets.UTF_8);
                        if (text.length() > 16384) {
                            text = "...(已截断前段)\n" + text.substring(text.length() - 16384);
                        }
                        JSONObject fo = new JSONObject();
                        fo.put("name", f.getName());
                        fo.put("content", text);
                        filesArr.put(fo);
                    }
                }
            }
            File lastFail = new File(new File(getFilesDir(), "ai"), "last-fail.json");
            if (lastFail.exists() && lastFail.isFile()) {
                String lfText = new String(AtomicFileOps.readAllBytes(lastFail), StandardCharsets.UTF_8);
                JSONObject lfObj = new JSONObject();
                lfObj.put("name", "ai/last-fail.json");
                lfObj.put("content", lfText);
                filesArr.put(lfObj);
            }
            out.put("ok", true);
            out.put("files", filesArr);
            // v2.0.1-developer：日志里带上设备信息，方便对着真机现场判断机型/WebView 差异
            try {
                out.put("device", buildDeviceInfo());
            } catch (Throwable ignored) {
            }
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** v2.0.1-developer：设备 / 系统 / WebView / 应用版本信息（不含任何用户内容）。 */
    private JSONObject buildDeviceInfo() {
        JSONObject dev = new JSONObject();
        try {
            dev.put("model", Build.MODEL == null ? "-" : Build.MODEL);
            dev.put("manufacturer", Build.MANUFACTURER == null ? "-" : Build.MANUFACTURER);
            dev.put("brand", Build.BRAND == null ? "-" : Build.BRAND);
            dev.put("android", Build.VERSION.RELEASE == null ? "-" : Build.VERSION.RELEASE);
            dev.put("sdk", Build.VERSION.SDK_INT);
            dev.put("securityPatch", Build.VERSION.SECURITY_PATCH == null ? "-" : Build.VERSION.SECURITY_PATCH);
        } catch (Throwable ignored) {
        }
        try {
            PackageInfo wv = WebView.getCurrentWebViewPackage();
            if (wv != null) dev.put("webview", wv.versionName == null ? "-" : wv.versionName);
        } catch (Throwable ignored) {
        }
        try {
            PackageInfo self = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (self != null) {
                dev.put("appVersionName", self.versionName == null ? "-" : self.versionName);
                long code = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                        ? self.getLongVersionCode()
                        : (long) self.versionCode;
                dev.put("appVersionCode", code);
                dev.put("appPackage", getPackageName());
            }
        } catch (Throwable ignored) {
        }
        return dev;
    }

    /** v2.0.1-developer：把「设备信息 + 全部日志文件」拼成一份文本，落进 Download。 */
    private JSONObject writeLogsToDownload() {
        JSONObject r = readAppLogs();
        StringBuilder sb = new StringBuilder(64 * 1024);
        JSONObject dev = r.optJSONObject("device");
        sb.append("=== 设备 ===\n");
        if (dev != null) {
            sb.append("设备型号      ").append(dev.optString("model", "-")).append('\n');
            sb.append("厂商 / 品牌   ").append(dev.optString("manufacturer", "-")).append(" / ")
                    .append(dev.optString("brand", "-")).append('\n');
            sb.append("Android 版本  ").append(dev.optString("android", "-")).append('\n');
            sb.append("API Level     ").append(dev.optInt("sdk", 0)).append('\n');
            sb.append("安全补丁      ").append(dev.optString("securityPatch", "-")).append('\n');
            sb.append("WebView 版本  ").append(dev.optString("webview", "-")).append('\n');
            sb.append("应用版本      v").append(dev.optString("appVersionName", "-"))
                    .append("（").append(dev.optLong("appVersionCode", 0)).append("）\n");
            sb.append("应用包名      ").append(dev.optString("appPackage", "-")).append('\n');
        } else {
            sb.append("(设备信息不可用)\n");
        }
        sb.append('\n');
        JSONArray files = r.optJSONArray("files");
        if (files != null && files.length() > 0) {
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f == null) continue;
                sb.append("=== ").append(f.optString("name", "?"))
                        .append(" ===\n").append(f.optString("content", "")).append("\n\n");
            }
        } else {
            sb.append("暂无日志文件。\n");
        }
        sb.append("=== 说明 ===\n")
                .append("本文件只含结构性诊断信息（点击的控件 id、输入长度/光标位置、页面切换、转屏尺寸、")
                .append("关键函数入参出参、异常栈）。不含任何正文内容、完整章节标题、API Key 或 AI 请求体。\n");

        String name = "码字台日志_" + nowStampMinute() + ".log";
        return SafWorkspaceHelper.exportToDownloads(
                MainActivity.this,
                name,
                "text/plain",
                sb.toString().getBytes(StandardCharsets.UTF_8)
        );
    }

    /** 北京时间 YYYYMMDD_HHMM（给下载日志命名用）。 */
    private static String nowStampMinute() {
        try {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US);
            sdf.setTimeZone(java.util.TimeZone.getTimeZone("GMT+8"));
            return sdf.format(new java.util.Date(System.currentTimeMillis()));
        } catch (Throwable t) {
            return String.valueOf(System.currentTimeMillis());
        }
    }

    /**
     * 记忆板块的存储：只有三份文件，只允许整文件读、整文件写。
     * 名字走白名单，路径固定 files/memory/，不接受前端拼路径。
     */
    private File memoryFile(String name) {
        String file;
        if ("categories".equals(name)) {
            file = "categories.json";
        } else if ("items".equals(name)) {
            file = "items.jsonl";
        } else if ("threads".equals(name)) {
            file = "threads.jsonl";
        } else if ("summaries".equals(name)) {
            file = "summaries.jsonl";
        } else if ("memHistory".equals(name)) {
            file = "mem-history.jsonl";
        } else {
            return null;
        }
        return new File(new File(getFilesDir(), "memory"), file);
    }

    private JSONObject readMemoryFile(String name) {
        JSONObject out = new JSONObject();
        try {
            File f = memoryFile(name);
            if (f == null) {
                out.put("ok", false);
                out.put("msg", "unknown-file");
                return out;
            }
            out.put("ok", true);
            if (!f.exists() || !f.isFile()) {
                out.put("text", "");
                return out;
            }
            String text = new String(AtomicFileOps.readAllBytes(f), StandardCharsets.UTF_8);
            out.put("text", AtomicFileOps.stripUtf8Bom(text));
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("msg", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private JSONObject writeMemoryFile(String name, String text) {
        JSONObject out = new JSONObject();
        try {
            File f = memoryFile(name);
            if (f == null) {
                out.put("ok", false);
                out.put("msg", "unknown-file");
                return out;
            }
            String body = text == null ? "" : text;
            if (body.length() > 8 * 1024 * 1024) {
                out.put("ok", false);
                out.put("msg", "too-large");
                return out;
            }
            AtomicFileOps.ensureDir(f.getParentFile());
            AtomicFileOps.atomicWriteUtf8(f, body);
            out.put("ok", true);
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
