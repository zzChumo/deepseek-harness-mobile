package com.dshmobile.app;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.divider.MaterialDivider;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 设置：SD 映射、端口、镜像、日志、服务控制、重置。标准 Material 3 + Material You 动态取色。 */
public class SettingsActivity extends AppCompatActivity {

    private static final int LOG_TAIL_MAX_BYTES = 60_000;
    private static final int LOG_TAIL_MAX_LINES = 100;

    private Prefs prefs;
    private LinearLayout list;
    private TextView statusValueView;
    private MaterialButton toggleBtn;
    private MaterialButton restartBtn;
    private int colorPrimary;
    private int colorSurface;
    private int colorSurfaceContainerHighest;
    private int colorOnSurface;
    private int colorOnSurfaceVariant;
    private int colorOutlineVariant;
    private int colorError;
    private int colorOnError;
    private int selectableBgResId;

    private final Runnable shizukuPermCallback = () -> {
        if (list == null || isFinishing() || isDestroyed()) return;
        new Thread(() -> {
            RootDetector.RootEnv fresh = RootDetector.detectFresh();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                toast(fresh.summary() + (HarnessService.isRunning() ? "（重启服务后生效）" : ""));
                refresh();
            });
        }, "dsh-shizuku-refresh").start();
    };

    private final Runnable serviceStateListener = () -> {
        if (isFinishing() || isDestroyed()) return;
        updateServiceStatusUi();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        Ui.applyTaskDescription(this);
        prefs = Prefs.of(this);
        resolveColors();
        buildUi();
        ShizukuBridge.addPermissionCallback(shizukuPermCallback);
        HarnessService.addStateListener(serviceStateListener);
    }

    private void resolveColors() {
        colorPrimary = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorPrimary, Ui.PRIMARY);
        colorSurface = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorSurface, Ui.bg(this));
        colorSurfaceContainerHighest = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorSurfaceContainerHighest, colorSurface);
        colorOnSurface = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurface, Ui.text(this));
        colorOnSurfaceVariant = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant, Ui.textSecondary(this));
        colorOutlineVariant = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOutlineVariant, Ui.border(this));
        colorError = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorError, Color.parseColor("#B3261E"));
        colorOnError = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnError, Color.WHITE);
        TypedValue out = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, out, true);
        selectableBgResId = out.resourceId;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (list != null) refresh();
        HarnessService.refreshStatusAsync(this);
    }

    @Override
    protected void onDestroy() {
        ShizukuBridge.removePermissionCallback(shizukuPermCallback);
        HarnessService.removeStateListener(serviceStateListener);
        if (list != null) list.removeCallbacks(null);
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colorSurface);
        Ui.applySystemBarInsets(root);

        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle("设置");
        toolbar.setTitleTextColor(colorOnSurface);
        toolbar.setBackgroundColor(colorSurface);
        root.addView(toolbar, Ui.matchWrap());

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(colorSurface);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        int hPad = Ui.dp(this, 16);
        list.setPadding(hPad, Ui.dp(this, 4), hPad, Ui.dp(this, 24));
        scroll.addView(list);

        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(scroll, slp);
        setContentView(root);
        fillRows();
    }

    private void fillRows() {
        // ---- 存储挂载 ----
        addHeader("存储挂载");
        LinearLayout sdCard = addCard();
        boolean allFiles = Environment.isExternalStorageManager();
        addRow(sdCard, "所有文件访问权限",
                allFiles ? "已授权" : "未授权（前往系统设置授予）",
                v -> {
                    if (!Environment.isExternalStorageManager()) {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                            i.setData(Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Exception e) {
                            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                        }
                    }
                });
        sdCard.addView(makeDivider());
        addRow(sdCard, "外部存储挂载点（/mnt/sd）", sdDisplay(), v -> pickSdDir());
        sdCard.addView(makeDivider());
        addRow(sdCard, "共享目录（/mnt/shared）", "/sdcard/dsh-shared -> /mnt/shared", null);

        // ---- 容器服务 ----
        addHeader("容器服务");
        LinearLayout svcCard = addCard();
        addRow(svcCard, "Web 监听端口", String.valueOf(prefs.getPort()),
                v -> promptPort("Web 监听端口", prefs.getPort(), p -> {
                    prefs.setPort(p);
                    toast("配置已保存，重启服务后生效");
                }));
        svcCard.addView(makeDivider());
        statusValueView = addRow(svcCard, "运行状态", "", v -> {
            toast("正在检测服务状态…");
            HarnessService.refreshStatusAsync(this, () -> {
                if (isFinishing() || isDestroyed()) return;
                updateServiceStatusUi();
                HarnessService.Status st = HarnessService.getStatus();
                toast("当前状态：" + (st.detail.isEmpty() ? "已停止" : st.detail));
            });
        });
        svcCard.addView(makeDivider());
        RootDetector.RootEnv rootEnv = RootDetector.getCached();
        if (rootEnv == null) {
            new Thread(() -> {
                RootDetector.detectFresh();
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) refresh();
                });
            }, "dsh-root-probe").start();
        }
        addRow(svcCard, "运行时后端",
                rootEnv != null ? rootEnv.summary() : "正在探测 su / sudo / Shizuku…",
                v -> {
                    if (ShizukuBridge.needsPermission()) {
                        toast("正在请求 Shizuku 授权…");
                        ShizukuBridge.requestPermission(2002);
                        return;
                    }
                    toast("正在重新探测运行时环境…");
                    new Thread(() -> {
                        RootDetector.RootEnv fresh = RootDetector.detectFresh();
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            toast(fresh.summary()
                                    + (HarnessService.isRunning() ? "（重启服务后生效）" : ""));
                            refresh();
                        });
                    }, "dsh-root-reprobe").start();
                });

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleBtn = new MaterialButton(this);
        toggleBtn.setOnClickListener(v -> {
            HarnessService.State st = HarnessService.getStatus().state;
            if (st == HarnessService.State.RUNNING || st == HarnessService.State.STARTING) {
                HarnessService.stopService(this);
            } else if (st == HarnessService.State.STOPPED || st == HarnessService.State.FAILED) {
                HarnessService.startService(this);
            }
        });
        LinearLayout.LayoutParams tbp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        btnRow.addView(toggleBtn, tbp);
        restartBtn = new MaterialButton(this);
        restartBtn.setText("重启服务");
        restartBtn.setOnClickListener(v -> HarnessService.restartService(this));
        LinearLayout.LayoutParams rbp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        rbp.leftMargin = Ui.dp(this, 12);
        btnRow.addView(restartBtn, rbp);
        LinearLayout.LayoutParams brlp = Ui.matchWrap();
        brlp.topMargin = Ui.dp(this, 12);
        list.addView(btnRow, brlp);
        updateServiceStatusUi();

        // ---- SSH 服务 ----
        addHeader("SSH 服务");
        LinearLayout sshCard = addCard();
        addRow(sshCard, "连接命令",
                "本地：ssh dsh@127.0.0.1 -p " + prefs.getSshPort()
                        + "（支持 dsh / root）\nADB 转发：adb forward tcp:"
                        + prefs.getSshPort() + " tcp:" + prefs.getSshPort(),
                null);
        sshCard.addView(makeDivider());
        addRow(sshCard, "登录凭据", "dsh / " + prefs.getSshPassword() + "（点击复制密码）", v -> {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ssh", prefs.getSshPassword()));
            toast("已复制至剪贴板");
        });
        sshCard.addView(makeDivider());
        addRow(sshCard, "监听端口", "127.0.0.1:" + prefs.getSshPort(),
                v -> promptPort("SSH 监听端口", prefs.getSshPort(), p -> {
                    prefs.setSshPort(p);
                    toast("配置已保存，重启服务后生效");
                }));

        // ---- 后台运行 ----
        addHeader("后台运行（启动时需关闭VPN以防线程阻塞）");
        LinearLayout keepCard = addCard();
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        boolean ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        addRow(keepCard, "电池优化豁免",
                ignoring ? "已启用" : "未启用（请求系统豁免）",
                v -> {
                    android.os.PowerManager p = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                    if (p != null && !p.isIgnoringBatteryOptimizations(getPackageName())) {
                        try {
                            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                            i.setData(Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Exception e) {
                            toast("无法打开电池优化设置");
                        }
                    }
                });
        keepCard.addView(makeDivider());
        addRow(keepCard, "应用后台策略",
                "前往系统应用详情配置自启动与后台活动权限",
                v -> {
                    try {
                        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        i.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Exception e) {
                        toast("无法打开应用详情");
                    }
                });
        keepCard.addView(makeDivider());
        addRow(keepCard, "V8 老生代堆上限", v8HeapDisplay(), v -> promptV8HeapLimit());
        keepCard.addView(makeDivider());
        addSwitchRow(keepCard, "HTTP 探活 Watchdog",
                "稳态期每 30 秒探测端口，连续 3 次无响应时自动重启服务",
                prefs.isWebWatchdogEnabled(),
                enabled -> {
                    prefs.setWebWatchdogEnabled(enabled);
                    toast(enabled ? "已开启 Watchdog 稳态探活" : "已关闭 Watchdog 稳态探活");
                });

        // ---- 软件源 ----
        addHeader("软件源（重新初始化时生效）");
        LinearLayout mirrorCard = addCard();
        addRow(mirrorCard, "Ubuntu rootfs URL", prefs.getRootfsUrl(),
                v -> editText("Ubuntu rootfs URL", prefs.getRootfsUrl(), t -> {
                    prefs.setRootfsUrl(t.trim());
                    refresh();
                }));
        mirrorCard.addView(makeDivider());
        addRow(mirrorCard, "Node.js 镜像源", prefs.getNodeMirror(),
                v -> editText("Node.js 镜像源", prefs.getNodeMirror(), t -> {
                    prefs.setNodeMirror(t.trim());
                    refresh();
                }));
        mirrorCard.addView(makeDivider());
        addRow(mirrorCard, "NPM Registry", prefs.getNpmRegistry(),
                v -> editText("NPM Registry", prefs.getNpmRegistry(), t -> {
                    prefs.setNpmRegistry(t.trim());
                    refresh();
                }));

        // ---- 工具与维护 ----
        addHeader("工具与维护");
        MaterialButton fmBtn = filledButton("容器文件管理");
        fmBtn.setOnClickListener(v -> startActivity(new Intent(this, FileManagerActivity.class)));
        list.addView(fmBtn, btnLp());
        MaterialButton termBtn = filledButton("容器终端");
        termBtn.setOnClickListener(v -> startActivity(new Intent(this, TerminalActivity.class)));
        list.addView(termBtn, btnLp());
        MaterialButton logBtn = filledButton("服务日志（dsh-web.log）");
        logBtn.setOnClickListener(v -> showLog("dsh-web.log"));
        list.addView(logBtn, btnLp());
        MaterialButton installLogBtn = filledButton("初始化日志（install.log）");
        installLogBtn.setOnClickListener(v -> showLog("install.log"));
        list.addView(installLogBtn, btnLp());

        MaterialButton resetBtn = new MaterialButton(this);
        resetBtn.setText("重置容器");
        resetBtn.setBackgroundTintList(ColorStateList.valueOf(colorError));
        resetBtn.setTextColor(colorOnError);
        resetBtn.setRippleColor(ColorStateList.valueOf(
                MaterialColors.layer(colorError, colorOnError, 0.16f)));
        resetBtn.setOnClickListener(v -> new MaterialAlertDialogBuilder(this)
                .setTitle("重置容器")
                .setMessage("该操作将删除容器 rootfs 及全部本地数据，并在下次启动时重新初始化。是否继续？")
                .setPositiveButton("确认重置", (d, w) -> {
                    HarnessService.stopService(this);
                    new Thread(() -> {
                        ProotRunner.deletePath(this, ProotRunner.baseDir(this));
                        prefs.setSetupDone(false);
                        runOnUiThread(() -> {
                            startActivity(new Intent(this, SetupActivity.class));
                            finish();
                        });
                    }).start();
                })
                .setNegativeButton("取消", null)
                .show());
        list.addView(resetBtn, btnLp());
    }

    private String sdDisplay() {
        String sd = prefs.getSdPath();
        if (sd == null) return "未配置（默认挂载 /mnt/shared）";
        return sd + (new File(sd).isDirectory() ? "" : "（路径不存在）");
    }

    private String v8HeapDisplay() {
        int custom = prefs.getNodeMaxOldSpaceMb();
        long totalRamMb = Prefs.readTotalPhysicalRamMb(this);
        int defMb = Prefs.computeDefaultNodeMaxOldSpaceMb(this);
        if (custom > 0) {
            return custom + " MB（自定义，默认 " + defMb + " MB）";
        }
        if (totalRamMb > 0L) {
            long scaled = (totalRamMb * Prefs.DEFAULT_NODE_HEAP_RAM_PERCENT) / 100L;
            if (scaled < Prefs.MIN_NODE_MAX_OLD_SPACE_MB) {
                return defMb + " MB（自动下限，物理内存 " + totalRamMb + " MB）";
            }
            return defMb + " MB（自动，物理内存 " + totalRamMb + " MB 的 "
                    + Prefs.DEFAULT_NODE_HEAP_RAM_PERCENT + "%）";
        }
        return defMb + " MB（自动）";
    }

    private void promptV8HeapLimit() {
        int custom = prefs.getNodeMaxOldSpaceMb();
        int defMb = Prefs.computeDefaultNodeMaxOldSpaceMb(this);
        long totalRamMb = Prefs.readTotalPhysicalRamMb(this);

        TextInputLayout til = new TextInputLayout(
                this, null, com.google.android.material.R.attr.textInputFilledStyle);
        til.setHint("V8 老生代堆上限（MB）");
        til.setSuffixText("MB");
        til.setPlaceholderText(String.valueOf(defMb));
        String ramInfo = totalRamMb > 0L
                ? "物理内存 " + totalRamMb + " MB × " + Prefs.DEFAULT_NODE_HEAP_RAM_PERCENT + "% = " + defMb + " MB"
                : "当前自动值 " + defMb + " MB";
        til.setHelperText("留空或恢复自动：" + ramInfo + "（下限 "
                + Prefs.MIN_NODE_MAX_OLD_SPACE_MB + " MB），优先级高于容器环境变量");

        TextInputEditText et = new TextInputEditText(til.getContext());
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setSingleLine(true);
        if (custom > 0) {
            et.setText(String.valueOf(custom));
        }
        til.addView(et, Ui.matchWrap());

        FrameLayout box = new FrameLayout(this);
        int h = Ui.dp(this, 24);
        box.setPadding(h, Ui.dp(this, 8), h, 0);
        box.addView(til, Ui.matchWrap());

        new MaterialAlertDialogBuilder(this)
                .setTitle("V8 老生代堆上限")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    CharSequence raw = et.getText();
                    String s = raw == null ? "" : raw.toString().trim();
                    if (s.isEmpty()) {
                        prefs.setNodeMaxOldSpaceMb(0);
                        toast("已恢复自动配置（" + defMb + " MB），重启服务后生效");
                        refresh();
                        return;
                    }
                    try {
                        int mb = Integer.parseInt(s);
                        if (mb >= Prefs.MIN_NODE_MAX_OLD_SPACE_MB
                                && mb <= Prefs.MAX_NODE_MAX_OLD_SPACE_MB) {
                            prefs.setNodeMaxOldSpaceMb(mb);
                            toast("配置已保存，重启服务后生效");
                            refresh();
                            return;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                    toast("堆上限无效（有效范围 " + Prefs.MIN_NODE_MAX_OLD_SPACE_MB
                            + "-" + Prefs.MAX_NODE_MAX_OLD_SPACE_MB + " MB）");
                })
                .setNeutralButton("恢复自动", (d, w) -> {
                    prefs.setNodeMaxOldSpaceMb(0);
                    toast("已恢复自动配置（" + defMb + " MB），重启服务后生效");
                    refresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickSdDir() {
        if (!Environment.isExternalStorageManager()) {
            toast("请先授予「所有文件访问权限」");
            return;
        }
        List<String> options = new ArrayList<>();
        options.add("禁用外部挂载（仅保留 /mnt/shared）");
        File[] vols = new File("/storage").listFiles();
        if (vols != null) {
            for (File v : vols) {
                if (v.isDirectory() && !v.getName().equals("emulated") && !v.getName().equals("self")) {
                    options.add(v.getAbsolutePath());
                }
            }
        }
        options.add("自定义路径…");
        String[] items = options.toArray(new String[0]);
        new MaterialAlertDialogBuilder(this)
                .setTitle("配置外部存储挂载点")
                .setItems(items, (d, which) -> {
                    String sel = items[which];
                    if (which == 0) {
                        prefs.setSdPath(null);
                        refresh();
                    } else if (sel.startsWith("/storage")) {
                        String dir = sel + "/dsh";
                        //noinspection ResultOfMethodCallIgnored
                        new File(dir).mkdirs();
                        prefs.setSdPath(dir);
                        toast("已配置挂载点：" + dir + " -> /mnt/sd（重启服务后生效）");
                        refresh();
                    } else {
                        editText("宿主目录绝对路径",
                                prefs.getSdPath() == null ? "" : prefs.getSdPath(),
                                t -> {
                                    prefs.setSdPath(t.trim());
                                    refresh();
                                });
                    }
                })
                .show();
    }

    private void showLog(String name) {
        File f = new File(ProotRunner.baseDir(this), name);
        LogTail tail = readLogTail(f, LOG_TAIL_MAX_BYTES, LOG_TAIL_MAX_LINES);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        if (tail.hint != null) {
            TextView hint = new TextView(this);
            hint.setText(tail.hint);
            hint.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
            hint.setTextColor(colorOnSurfaceVariant);
            hint.setSingleLine(true);
            int hPad = Ui.dp(this, 24);
            hint.setPadding(hPad, Ui.dp(this, 2), hPad, Ui.dp(this, 6));
            container.addView(hint, Ui.matchWrap());
        }

        TextView tv = new TextView(this);
        tv.setText(tail.text);
        tv.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(colorOnSurfaceVariant);
        tv.setTextIsSelectable(true);
        int p = Ui.dp(this, 16);
        tv.setPadding(p, tail.hint != null ? Ui.dp(this, 4) : p, p, p);

        ScrollView sv = new ScrollView(this);
        sv.addView(tv, Ui.matchWrap());
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f);
        container.addView(sv, svLp);

        new MaterialAlertDialogBuilder(this)
                .setTitle(name)
                .setView(container)
                .setPositiveButton("关闭", null)
                .show();

        sv.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                if (sv.getHeight() <= 0 || tv.getHeight() <= 0) return;
                sv.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                sv.post(() -> sv.scrollTo(0, Math.max(0, tv.getBottom() - sv.getHeight())));
            }
        });
    }

    private static final class LogTail {
        final String text;
        final String hint;

        LogTail(String text, String hint) {
            this.text = text;
            this.hint = hint;
        }
    }

    /** 仅 seek 读取日志文件尾部并截断至最后 maxLines 行，避免超大日志 OOM 或过长滚动。 */
    private static LogTail readLogTail(File f, int maxBytes, int maxLines) {
        if (!f.isFile()) return new LogTail("暂无日志内容", null);
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            if (len == 0) return new LogTail("暂无日志内容", null);
            long start = Math.max(0L, len - maxBytes);
            boolean truncatedByBytes = start > 0;
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            int minOffset = 0;
            if (truncatedByBytes) {
                // 从截断后的首行边界开始解码，避免首字符 UTF-8 半截乱码
                for (int i = 0; i < buf.length; i++) {
                    if (buf[i] == '\n' && i + 1 < buf.length) {
                        minOffset = i + 1;
                        break;
                    }
                }
            }
            int offset = minOffset;
            boolean truncatedByLines = false;
            if (maxLines > 0 && buf.length > minOffset) {
                int end = buf.length - 1;
                if (buf[end] == '\n') end--;
                int newlines = 0;
                for (int i = end; i >= minOffset; i--) {
                    if (buf[i] == '\n') {
                        newlines++;
                        if (newlines == maxLines) {
                            offset = i + 1;
                            truncatedByLines = true;
                            break;
                        }
                    }
                }
            }
            String text = new String(buf, offset, buf.length - offset, StandardCharsets.UTF_8);
            String hint = null;
            if (truncatedByLines) {
                hint = "仅显示最后 " + maxLines + " 行";
            } else if (truncatedByBytes) {
                hint = "仅显示日志尾部内容";
            }
            return new LogTail(text, hint);
        } catch (Exception e) {
            return new LogTail("日志读取失败：" + e.getMessage(), null);
        }
    }

    private void promptPort(String title, int current, OnPort cb) {
        editText(title, String.valueOf(current), t -> {
            try {
                int p = Integer.parseInt(t.trim());
                if (p > 0 && p < 65536) {
                    cb.accept(p);
                    refresh();
                    return;
                }
            } catch (NumberFormatException ignored) {
            }
            toast("端口号无效（有效范围 1-65535）");
        });
    }

    private interface OnPort {
        void accept(int port);
    }

    private void editText(String title, String current, OnText cb) {
        TextInputLayout til = new TextInputLayout(
                this, null, com.google.android.material.R.attr.textInputFilledStyle);
        til.setHint(title);
        TextInputEditText et = new TextInputEditText(til.getContext());
        et.setText(current);
        et.setSingleLine(true);
        til.addView(et, Ui.matchWrap());

        FrameLayout box = new FrameLayout(this);
        int h = Ui.dp(this, 24);
        box.setPadding(h, Ui.dp(this, 8), h, 0);
        box.addView(til, Ui.matchWrap());

        new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    CharSequence text = et.getText();
                    cb.accept(text == null ? "" : text.toString());
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private interface OnText {
        void accept(String t);
    }

    private void addHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall);
        tv.setTextColor(colorPrimary);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, 20);
        lp.bottomMargin = Ui.dp(this, 8);
        list.addView(tv, lp);
    }

    private LinearLayout addCard() {
        MaterialCardView card = new MaterialCardView(
                this, null, com.google.android.material.R.attr.materialCardViewFilledStyle);
        card.setRadius(Ui.dp(this, 16));
        card.setCardElevation(0f);
        card.setStrokeWidth(0);
        card.setCardBackgroundColor(colorSurfaceContainerHighest);
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        card.addView(inner, Ui.matchWrap());
        list.addView(card, Ui.matchWrap());
        return inner;
    }

    private MaterialDivider makeDivider() {
        MaterialDivider div = new MaterialDivider(this);
        div.setDividerColor(colorOutlineVariant);
        div.setDividerInsetStart(Ui.dp(this, 16));
        div.setDividerInsetEnd(Ui.dp(this, 16));
        return div;
    }

    private void updateServiceStatusUi() {
        if (statusValueView == null || toggleBtn == null || restartBtn == null) return;
        HarnessService.Status st = HarnessService.getStatus();
        String text = st.detail.isEmpty() ? "已停止" : st.detail;
        statusValueView.setText(text);
        switch (st.state) {
            case RUNNING:
                statusValueView.setTextColor(colorPrimary);
                toggleBtn.setText("停止服务");
                toggleBtn.setEnabled(true);
                restartBtn.setEnabled(true);
                break;
            case STARTING:
                statusValueView.setTextColor(colorOnSurfaceVariant);
                toggleBtn.setText("停止服务");
                toggleBtn.setEnabled(true);
                restartBtn.setEnabled(true);
                break;
            case STOPPING:
                statusValueView.setTextColor(colorOnSurfaceVariant);
                toggleBtn.setText("正在停止…");
                toggleBtn.setEnabled(false);
                restartBtn.setEnabled(false);
                break;
            case FAILED:
                statusValueView.setTextColor(colorError);
                toggleBtn.setText("启动服务");
                toggleBtn.setEnabled(true);
                restartBtn.setEnabled(true);
                break;
            case STOPPED:
            default:
                statusValueView.setTextColor(colorOnSurfaceVariant);
                toggleBtn.setText("启动服务");
                toggleBtn.setEnabled(true);
                restartBtn.setEnabled(true);
                break;
        }
    }

    private TextView addRow(LinearLayout parent, String title, String subtitle, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge);
        t.setTextColor(colorOnSurface);
        row.addView(t);
        TextView subView = null;
        if (subtitle != null) {
            subView = new TextView(this);
            subView.setText(subtitle);
            subView.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
            subView.setTextColor(colorOnSurfaceVariant);
            LinearLayout.LayoutParams slp = Ui.matchWrap();
            slp.topMargin = Ui.dp(this, 2);
            row.addView(subView, slp);
        }
        if (click != null) {
            row.setClickable(true);
            row.setFocusable(true);
            row.setBackgroundResource(selectableBgResId);
            row.setOnClickListener(click);
        }
        parent.addView(row, Ui.matchWrap());
        return subView;
    }

    private interface SwitchToggleListener {
        void onToggled(boolean checked);
    }

    private void addSwitchRow(LinearLayout parent, String title, String subtitle,
                              boolean checked, SwitchToggleListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge);
        t.setTextColor(colorOnSurface);
        textCol.addView(t);
        if (subtitle != null) {
            TextView subView = new TextView(this);
            subView.setText(subtitle);
            subView.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
            subView.setTextColor(colorOnSurfaceVariant);
            LinearLayout.LayoutParams slp = Ui.matchWrap();
            slp.topMargin = Ui.dp(this, 2);
            textCol.addView(subView, slp);
        }
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textLp.setMarginEnd(Ui.dp(this, 12));
        row.addView(textCol, textLp);

        MaterialSwitch sw = new MaterialSwitch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (listener != null) listener.onToggled(isChecked);
        });
        row.addView(sw, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        row.setClickable(true);
        row.setFocusable(true);
        row.setBackgroundResource(selectableBgResId);
        row.setOnClickListener(v -> sw.toggle());
        parent.addView(row, Ui.matchWrap());
    }

    private MaterialButton filledButton(String text) {
        MaterialButton b = new MaterialButton(this);
        b.setText(text);
        return b;
    }

    private LinearLayout.LayoutParams btnLp() {
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, 10);
        return lp;
    }

    private void refresh() {
        list.removeAllViews();
        fillRows();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
