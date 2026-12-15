package com.dshmobile.app;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.divider.MaterialDivider;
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
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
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

    private Prefs prefs;
    private LinearLayout list;
    private int colorPrimary;
    private int colorSurface;
    private int colorSurfaceContainerLow;
    private int colorOnSurface;
    private int colorOnSurfaceVariant;
    private int colorOutlineVariant;
    private int colorError;
    private int selectableBgResId;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        Ui.applyTaskDescription(this);
        prefs = Prefs.of(this);
        resolveColors();
        buildUi();
    }

    private void resolveColors() {
        colorPrimary = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorPrimary, Ui.PRIMARY);
        colorSurface = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorSurface, Ui.bg(this));
        colorSurfaceContainerLow = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorSurfaceContainerLow, colorSurface);
        colorOnSurface = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurface, Ui.text(this));
        colorOnSurfaceVariant = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant, Ui.textSecondary(this));
        colorOutlineVariant = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOutlineVariant, Ui.border(this));
        colorError = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorError, Color.parseColor("#B3261E"));
        TypedValue out = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, out, true);
        selectableBgResId = out.resourceId;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (list != null) refresh();
    }

    @Override
    protected void onDestroy() {
        if (list != null) list.removeCallbacks(null);
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colorSurface);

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
        // ---- SD 卡映射 ----
        addHeader("SD 卡映射（容器 /mnt/sd）");
        LinearLayout sdCard = addCard();
        boolean allFiles = Environment.isExternalStorageManager();
        addRow(sdCard, "所有文件访问权限",
                allFiles ? "已授权 ✓" : "未授权 — 点这里去开启",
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
        addRow(sdCard, "外置 SD 目录", sdDisplay(), v -> pickSdDir());
        sdCard.addView(makeDivider());
        addRow(sdCard, "共享存储兜底", "/sdcard/dsh-shared → /mnt/shared（自动创建）", null);

        // ---- 服务 ----
        addHeader("服务");
        LinearLayout svcCard = addCard();
        addRow(svcCard, "Web 端口", String.valueOf(prefs.getPort()),
                v -> promptPort("Web 端口", prefs.getPort(), p -> {
                    prefs.setPort(p);
                    toast("端口已保存，重启服务后生效");
                }));
        svcCard.addView(makeDivider());
        addRow(svcCard, "服务状态", HarnessService.isRunning() ? "运行中" : "已停止", null);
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
        addRow(svcCard, "运行模式（点击重新检测）",
                rootEnv != null ? rootEnv.summary() : "正在检测 su / sudo…",
                v -> {
                    toast("正在重新检测 su / sudo…");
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
        MaterialButton toggle = new MaterialButton(this);
        toggle.setText(HarnessService.isRunning() ? "停止服务" : "启动服务");
        toggle.setOnClickListener(v -> {
            if (HarnessService.isRunning()) {
                HarnessService.stopService(this);
            } else {
                HarnessService.startService(this);
            }
            list.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) refresh();
            }, 800);
        });
        LinearLayout.LayoutParams tbp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        btnRow.addView(toggle, tbp);
        MaterialButton restart = new MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        restart.setText("重启服务");
        restart.setOnClickListener(v -> {
            HarnessService.stopService(this);
            // 停止在独立线程执行（强杀兜底最长 ~3s），等旧容器确实死掉再启动，
            // 否则启动时 isRunning() 仍为 true，runLoop 不会被拉起，服务假死
            list.postDelayed(() -> {
                if (isFinishing() || isDestroyed()) return;
                HarnessService.startService(this);
                refresh();
            }, 4000);
        });
        LinearLayout.LayoutParams rbp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        rbp.leftMargin = Ui.dp(this, 12);
        btnRow.addView(restart, rbp);
        LinearLayout.LayoutParams brlp = Ui.matchWrap();
        brlp.topMargin = Ui.dp(this, 12);
        list.addView(btnRow, brlp);

        // ---- 容器 SSH ----
        addHeader("容器 SSH（随服务自启）");
        LinearLayout sshCard = addCard();
        addRow(sshCard, "连接方式",
                "本机终端/Termux：ssh dsh@127.0.0.1 -p " + prefs.getSshPort()
                        + "（普通用户，PATH 已带 node/npm；root 同密码也可登）；电脑：adb forward tcp:"
                        + prefs.getSshPort() + " tcp:" + prefs.getSshPort(),
                null);
        sshCard.addView(makeDivider());
        addRow(sshCard, "用户名 / 密码", "dsh / " + prefs.getSshPassword() + "（点按复制密码）", v -> {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ssh", prefs.getSshPassword()));
            toast("密码已复制");
        });
        sshCard.addView(makeDivider());
        addRow(sshCard, "SSH 端口", String.valueOf(prefs.getSshPort()) + "（若与本机 Termux 冲突可改）",
                v -> promptPort("SSH 端口", prefs.getSshPort(), p -> {
                    prefs.setSshPort(p);
                    toast("SSH 端口已保存，重启服务后生效");
                }));

        // ---- 后台保活 ----
        // 划卡清任务被杀是 OEM 行为（荣耀/MagicOS 默认杀整进程），App 侧只能
        // 尽量降低被杀概率：电池优化白名单 + 引导用户开「自启动/允许后台活动」。
        addHeader("后台保活（防止划卡后服务被杀）");
        LinearLayout keepCard = addCard();
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        boolean ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        addRow(keepCard, "忽略电池优化",
                ignoring ? "已加入白名单 ✓" : "未加入 — 点这里去开启",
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
        addRow(keepCard, "自启动 / 允许后台活动",
                "荣耀等机型必须手动开启，点这里跳到应用详情：耗电详情/启动管理 → 允许自启动、允许后台活动",
                v -> {
                    try {
                        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        i.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Exception e) {
                        toast("无法打开应用详情页");
                    }
                });

        // ---- 镜像 ----
        addHeader("下载镜像（下次安装生效）");
        LinearLayout mirrorCard = addCard();
        addRow(mirrorCard, "rootfs 地址", prefs.getRootfsUrl(),
                v -> editText("rootfs 地址", prefs.getRootfsUrl(), t -> {
                    prefs.setRootfsUrl(t.trim());
                    refresh();
                }));
        mirrorCard.addView(makeDivider());
        addRow(mirrorCard, "Node.js 镜像", prefs.getNodeMirror(),
                v -> editText("Node.js 镜像", prefs.getNodeMirror(), t -> {
                    prefs.setNodeMirror(t.trim());
                    refresh();
                }));
        mirrorCard.addView(makeDivider());
        addRow(mirrorCard, "npm registry", prefs.getNpmRegistry(),
                v -> editText("npm registry", prefs.getNpmRegistry(), t -> {
                    prefs.setNpmRegistry(t.trim());
                    refresh();
                }));

        // ---- 维护 ----
        addHeader("维护");
        MaterialButton fmBtn = tonalButton("文件管理器（传入/导出）");
        fmBtn.setOnClickListener(v -> startActivity(new Intent(this, FileManagerActivity.class)));
        list.addView(fmBtn, btnLp());
        MaterialButton termBtn = tonalButton("打开容器终端");
        termBtn.setOnClickListener(v -> startActivity(new Intent(this, TerminalActivity.class)));
        list.addView(termBtn, btnLp());
        MaterialButton logBtn = tonalButton("查看运行日志");
        logBtn.setOnClickListener(v -> showLog("dsh-web.log"));
        list.addView(logBtn, btnLp());
        MaterialButton installLogBtn = tonalButton("查看安装日志");
        installLogBtn.setOnClickListener(v -> showLog("install.log"));
        list.addView(installLogBtn, btnLp());

        MaterialButton resetBtn = new MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        resetBtn.setText("重置容器（删除全部数据）");
        resetBtn.setTextColor(colorError);
        resetBtn.setStrokeColor(ColorStateList.valueOf(colorError));
        resetBtn.setRippleColor(ColorStateList.valueOf(
                MaterialColors.layer(colorSurface, colorError, 0.12f)));
        resetBtn.setOnClickListener(v -> new MaterialAlertDialogBuilder(this)
                .setTitle("重置容器")
                .setMessage("将删除 Ubuntu 容器及其中全部数据，下次启动重新安装。确定？")
                .setPositiveButton("重置", (d, w) -> {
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
        if (sd == null) return "未设置（仅使用 /mnt/shared 兜底）";
        return sd + (new File(sd).isDirectory() ? "" : "  （路径不存在！）");
    }

    private void pickSdDir() {
        if (!Environment.isExternalStorageManager()) {
            toast("请先开启「所有文件访问权限」");
            return;
        }
        List<String> options = new ArrayList<>();
        options.add("不映射（仅 /mnt/shared）");
        File[] vols = new File("/storage").listFiles();
        if (vols != null) {
            for (File v : vols) {
                if (v.isDirectory() && !v.getName().equals("emulated") && !v.getName().equals("self")) {
                    options.add(v.getAbsolutePath());
                }
            }
        }
        options.add("手动输入路径…");
        String[] items = options.toArray(new String[0]);
        new MaterialAlertDialogBuilder(this)
                .setTitle("选择外置 SD 目录")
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
                        toast("已映射 " + dir + " → /mnt/sd，重启服务生效");
                        refresh();
                    } else {
                        editText("SD 目录完整路径",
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
        String text = readLogTail(f, 60_000);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(colorOnSurfaceVariant);
        tv.setTextIsSelectable(true);
        int p = Ui.dp(this, 16);
        tv.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new MaterialAlertDialogBuilder(this)
                .setTitle(name)
                .setView(sv)
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 仅 seek 读取日志文件尾部，避免超大日志整文件读入堆内存引发 OOM。 */
    private static String readLogTail(File f, int maxBytes) {
        if (!f.isFile()) return "（暂无日志）";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            if (len == 0) return "（暂无日志）";
            long start = Math.max(0L, len - maxBytes);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            int offset = 0;
            if (start > 0) {
                // 从截断后的首行边界开始解码，避免首字符 UTF-8 半截乱码
                for (int i = 0; i < buf.length; i++) {
                    if (buf[i] == '\n') {
                        offset = i + 1;
                        break;
                    }
                }
            }
            return new String(buf, offset, buf.length - offset, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "读取失败: " + e.getMessage();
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
            toast("端口无效");
        });
    }

    private interface OnPort {
        void accept(int port);
    }

    private void editText(String title, String current, OnText cb) {
        TextInputLayout til = new TextInputLayout(
                this, null, com.google.android.material.R.attr.textInputOutlinedStyle);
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
                this, null, com.google.android.material.R.attr.materialCardViewOutlinedStyle);
        card.setRadius(Ui.dp(this, 16));
        card.setCardElevation(0f);
        card.setStrokeWidth(Ui.dp(this, 1));
        card.setStrokeColor(colorOutlineVariant);
        card.setCardBackgroundColor(colorSurfaceContainerLow);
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

    private void addRow(LinearLayout parent, String title, String subtitle, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge);
        t.setTextColor(colorOnSurface);
        row.addView(t);
        if (subtitle != null) {
            TextView s = new TextView(this);
            s.setText(subtitle);
            s.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
            s.setTextColor(colorOnSurfaceVariant);
            LinearLayout.LayoutParams slp = Ui.matchWrap();
            slp.topMargin = Ui.dp(this, 2);
            row.addView(s, slp);
        }
        if (click != null) {
            row.setClickable(true);
            row.setFocusable(true);
            row.setBackgroundResource(selectableBgResId);
            row.setOnClickListener(click);
        }
        parent.addView(row, Ui.matchWrap());
    }

    private MaterialButton tonalButton(String text) {
        MaterialButton b = new MaterialButton(
                this, null, R.attr.harnessTonalButtonStyle);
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
