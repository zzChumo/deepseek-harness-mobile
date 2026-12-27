package com.dshmobile.app;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.CircularProgressIndicator;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 主界面：标准 Material 3 启动屏（Material You 动态取色），等待服务就绪后自动跳转 SettingsActivity。 */
public class MainActivity extends AppCompatActivity {

    private FrameLayout splash;
    private TextView splashStatus;
    private Handler handler;
    private volatile boolean stopPolling;
    private volatile Thread pollThread;
    private volatile boolean shizukuRequested;
    private volatile boolean openedSettingsManually;
    private boolean detectingBackend;
    private int port;

    private static final int REQ_SHIZUKU = 2001;
    private final Runnable shizukuPermCallback = () -> {
        if (handler == null || isFinishing() || isDestroyed() || openedSettingsManually) return;
        handler.post(() -> {
            if (isFinishing() || isDestroyed() || openedSettingsManually) return;
            if (ShizukuBridge.isAuthorized()) {
                detectAndStartService();
            } else {
                splashStatus.setText("Shizuku 授权未授予，回退探测…");
                launchDetectedBackend(RootDetector.detectFresh());
            }
        });
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        Ui.applyTaskDescription(this);

        Prefs prefs = Prefs.of(this);
        if (!prefs.isSetupDone()) {
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        port = prefs.getPort();
        handler = new Handler(Looper.getMainLooper());

        // 权限适配：Android 12 及以下请求存储权限（/sdcard/dsh-shared 兜底映射）；
        // Android 13+（含 16）前台服务通知改为主动申请 POST_NOTIFICATIONS——
        // targetSdk 28 虽有系统兜底弹窗，但时机不可控，显式申请更可靠
        java.util.List<String> perms = new java.util.ArrayList<>();
        if (android.os.Build.VERSION.SDK_INT < 33) {
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                perms.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        } else if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            perms.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), 1);
        }

        buildUi();
        ShizukuBridge.addPermissionCallback(shizukuPermCallback);
        checkUpdate();
        detectAndStartService();
    }

    // ---------- 版本更新检查 ----------

    /** 进入 App 时检查 GitHub Releases 最新版本，有新版本弹更新提示。静默失败。 */
    private void checkUpdate() {
        new Thread(() -> {
            java.net.HttpURLConnection c = null;
            try {
                java.net.URL url = new java.net.URL(
                        "https://api.github.com/repos/Ajwyunsx/deepseek-harness-mobile/releases/latest");
                c = (java.net.HttpURLConnection) url.openConnection();
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "dsh-mobile/" + currentVersion());
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(2048);
                try (java.io.InputStream in = c.getInputStream()) {
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
                }
                if (isFinishing() || isDestroyed()) return;
                org.json.JSONObject j = new org.json.JSONObject(buf.toString("UTF-8"));
                String tag = j.optString("tag_name", "");
                String notes = j.optString("body", "");
                handler.post(() -> maybeShowUpdate(tag, notes));
            } catch (Exception ignored) {
                // 断网/GitHub 不可达：静默跳过，不影响使用
            } finally {
                if (c != null) c.disconnect();
            }
        }, "dsh-update-check").start();
    }

    private void maybeShowUpdate(String tag, String notes) {
        if (isFinishing() || isDestroyed() || openedSettingsManually || tag.isEmpty()) return;
        String latest = tag.startsWith("v") ? tag.substring(1) : tag;
        if (compareVersion(latest, currentVersion()) <= 0) return;
        String body = notes == null ? "" : notes.trim();
        if (body.length() > 500) body = body.substring(0, 500) + "…";
        new MaterialAlertDialogBuilder(this)
                .setTitle("发现新版本：" + tag)
                .setMessage(body.isEmpty() ? "当前版本：" + currentVersion() + "\n最新版本：" + tag : body)
                .setPositiveButton("下载更新", (d, w) -> {
                    try {
                        // 固定名资产直链，浏览器下载后用户手动安装
                        startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://github.com/Ajwyunsx/deepseek-harness-mobile/releases/latest/download/dsh-mobile.apk")));
                    } catch (Exception e) {
                        android.widget.Toast.makeText(this, "无法打开下载链接", android.widget.Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 运行时读取自身 versionName（AGP 9 默认不生成 BuildConfig）。 */
    private String currentVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    /** 语义化版本比较：a>b 返回正数，a<b 返回负数，相等 0。 */
    private static int compareVersion(String a, String b) {
        String[] pa = a.split("\\."), pb = b.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int y = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (x != y) return x - y;
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private void buildUi() {
        splash = buildSplash();
        setContentView(splash);
    }

    private FrameLayout buildSplash() {
        FrameLayout fl = new FrameLayout(this);
        Ui.applySystemBarInsets(fl);
        int surfaceColor = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorSurface, Ui.bg(this));
        int onSurfaceColor = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurface, Ui.text(this));
        int onSurfaceVariantColor = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant, Ui.textSecondary(this));
        fl.setBackgroundColor(surfaceColor);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        int pad = Ui.dp(this, 36);
        box.setPadding(pad, pad, pad, pad);

        // DeepSeek Harness 官方鲸鱼标（图标本身含品牌识别，不再配文字）
        // 矢量本体是黑色填充，深色模式下按 M3 onSurface 着色
        ImageView logo = new ImageView(this);
        Drawable d = getResources().getDrawable(R.drawable.ic_dsh_brand, null);
        logo.setImageDrawable(d);
        logo.setImageTintList(ColorStateList.valueOf(onSurfaceColor));
        int logoSize = Ui.dp(this, 96);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(logoSize, logoSize);
        box.addView(logo, llp);

        CircularProgressIndicator pb = new CircularProgressIndicator(this);
        pb.setIndeterminate(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = Ui.dp(this, 32);
        box.addView(pb, plp);

        splashStatus = new TextView(this);
        splashStatus.setText("正在初始化容器运行时…");
        splashStatus.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        splashStatus.setTextColor(onSurfaceVariantColor);
        splashStatus.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stlp = Ui.matchWrap();
        stlp.topMargin = Ui.dp(this, 16);
        box.addView(splashStatus, stlp);

        LinearLayout btns = new LinearLayout(this);
        btns.setGravity(Gravity.CENTER);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Ui.dp(this, 40);

        MaterialButton settings = new MaterialButton(this);
        settings.setText("设置");
        settings.setOnClickListener(v -> {
            if (openedSettingsManually) return;
            openedSettingsManually = true;
            stopServerPolling();
            startActivity(new Intent(this, SettingsActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
            if (!detectingBackend) {
                finish();
            }
        });
        btns.addView(settings);

        // 启动失败时也能进终端排查容器
        MaterialButton term = new MaterialButton(this);
        term.setText("终端");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(this, 12);
        term.setLayoutParams(tlp);
        term.setOnClickListener(v ->
                startActivity(new Intent(this, TerminalActivity.class)));
        btns.addView(term);

        MaterialButton reinstall = new MaterialButton(this);
        reinstall.setText("重新初始化");
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = Ui.dp(this, 12);
        reinstall.setLayoutParams(rlp);
        reinstall.setOnClickListener(v ->
                startActivity(new Intent(this, SetupActivity.class)));
        btns.addView(reinstall);

        box.addView(btns, blp);

        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.gravity = Gravity.CENTER;
        fl.addView(box, flp);
        return fl;
    }

    /** 启动时探测 su / sudo（优先 KernelSU）或 Shizuku，再拉起容器服务。 */
    private void detectAndStartService() {
        detectingBackend = true;
        splashStatus.setText("正在探测容器运行时（su / sudo / Shizuku）…");
        new Thread(() -> {
            final RootDetector.RootEnv env = RootDetector.detectFresh();
            handler.post(() -> {
                detectingBackend = false;
                if (isFinishing() || isDestroyed()) return;
                if (!openedSettingsManually
                        && env.backend == RootDetector.Backend.PROOT
                        && !shizukuRequested
                        && ShizukuBridge.needsPermission()) {
                    shizukuRequested = true;
                    splashStatus.setText("正在请求 Shizuku 授权…");
                    ShizukuBridge.requestPermission(REQ_SHIZUKU);
                    return;
                }
                launchDetectedBackend(env);
            });
        }, "dsh-root-init").start();
    }

    private void launchDetectedBackend(final RootDetector.RootEnv env) {
        if (env.backend == RootDetector.Backend.PROOT && android.os.Build.VERSION.SDK_INT >= 29) {
            if (openedSettingsManually) {
                finish();
                return;
            }
            splashStatus.setText("未检测到 Root 或已授权的 Shizuku，当前无法以非 Root proot 启动");
            return;
        }
        final long beforeGen = HarnessService.currentGeneration();
        splashStatus.setText("正在启动容器服务（" + env.shortLabel() + "）…");
        HarnessService.startService(MainActivity.this);
        if (openedSettingsManually) {
            finish();
            return;
        }
        waitForServerAndLoad(env, beforeGen);
    }

    /** 后台等待受管服务进入就绪状态（同时校验真实 HTTP 可达），就绪后自动跳转设置页。 */
    private void waitForServerAndLoad(final RootDetector.RootEnv env, final long beforeGen) {
        stopPolling = false;
        final String mode = env.shortLabel();
        pollThread = new Thread(() -> {
            long deadline = System.currentTimeMillis() + 120_000;
            boolean up = false;
            String failureMessage = null;
            while (!stopPolling && System.currentTimeMillis() < deadline) {
                HarnessService.Status st = HarnessService.getStatus();
                int probePort = st.port > 0 ? st.port : port;
                if (st.state == HarnessService.State.RUNNING
                        && st.managed
                        && HarnessService.isHttpReady(probePort)) {
                    up = true;
                    break;
                }
                if (st.generation > beforeGen
                        && (st.state == HarnessService.State.FAILED
                        || st.state == HarnessService.State.STOPPED)) {
                    failureMessage = st.detail.isEmpty()
                            ? "服务启动失败（" + mode + "），请查看运行日志。"
                            : st.detail;
                    break;
                }
                final long left = (deadline - System.currentTimeMillis()) / 1000;
                final String stepText = !st.detail.isEmpty()
                        && (st.state == HarnessService.State.STARTING || st.state == HarnessService.State.STOPPING)
                        ? st.detail + "（" + left + "s）"
                        : "正在启动容器服务（" + mode + "，" + left + "s）…";
                handler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        splashStatus.setText(stepText);
                    }
                });
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
            }
            final boolean ok = up;
            final String err = failureMessage;
            handler.post(() -> {
                if (isFinishing() || isDestroyed() || openedSettingsManually) return;
                if (ok) {
                    startActivity(new Intent(MainActivity.this, SettingsActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
                    finish();
                } else if (err != null) {
                    splashStatus.setText(err);
                } else {
                    splashStatus.setText("服务启动超时（" + mode + "）。请查看运行日志或重新初始化容器。");
                }
            });
        }, "dsh-port-poll");
        pollThread.start();
    }

    private void stopServerPolling() {
        stopPolling = true;
        Thread t = pollThread;
        pollThread = null;
        if (t != null) t.interrupt();
    }

    @Override
    protected void onDestroy() {
        ShizukuBridge.removePermissionCallback(shizukuPermCallback);
        stopServerPolling();
        if (handler != null) handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
