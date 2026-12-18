package com.dshmobile.app;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import android.content.ClipData;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.InsetDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 容器文件管理器：rootfs 位于应用私有目录或 Shizuku 沙箱目录。
 * 路径以容器内视角显示（/ = rootfs 根）；默认从 /home/dsh（dsh 工作目录）开始。
 * 导入走 SAF（免权限），导出复制到 /sdcard/dsh-shared（即容器 /mnt/shared）。
 * 界面为标准 Material 3 Filled 样式（与 SettingsActivity 一致，Material You 动态取色）。
 */
public class FileManagerActivity extends AppCompatActivity {

    private static final int REQ_IMPORT = 41;

    private static final class Entry {
        final String name;
        final String path;
        final boolean isDir;
        final long size;

        Entry(String name, String path, boolean isDir, long size) {
            this.name = name;
            this.path = path;
            this.isDir = isDir;
            this.size = size;
        }
    }

    private boolean shizukuMode;
    private String rootfsPath;
    private String currentPath;
    private TextView pathView;
    private EntryAdapter adapter;
    /** 与列表行一一对应；row 0 可能是「..」返回行（对应 null）。 */
    private final List<Entry> rows = new ArrayList<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private int colorPrimary;
    private int colorSurface;
    private int colorSurfaceContainerHighest;
    private int colorOnSurface;
    private int colorOnSurfaceVariant;
    private int colorOutlineVariant;
    private int selectableBgResId;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        shizukuMode = ProotRunner.isShizukuProotMode();
        if (shizukuMode) {
            rootfsPath = ShizukuShellService.SHIZUKU_BASE + "/rootfs";
            currentPath = rootfsPath;
            resolveColors();
            buildUi();
            ioExecutor.execute(() -> {
                boolean ready;
                String initial = rootfsPath;
                try {
                    ready = (ShizukuBridge.statPath(rootfsPath) & 2) != 0;
                    if (ready && (ShizukuBridge.statPath(rootfsPath + "/home/dsh") & 2) != 0) {
                        initial = rootfsPath + "/home/dsh";
                    }
                } catch (IOException e) {
                    ready = false;
                }
                final boolean ok = ready;
                final String startPath = initial;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!ok) {
                        Toast.makeText(this, "容器未初始化，请先完成环境部署", Toast.LENGTH_LONG).show();
                        finish();
                        return;
                    }
                    currentPath = startPath;
                    refresh();
                });
            });
            return;
        }
        File rootfs = ProotRunner.rootfsDir(this);
        if (!rootfs.isDirectory()) {
            Toast.makeText(this, "容器未初始化，请先完成环境部署", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        rootfsPath = rootfs.getAbsolutePath();
        File home = ProotRunner.homeDir(this);
        currentPath = (home.isDirectory() ? home : rootfs).getAbsolutePath();
        resolveColors();
        buildUi();
        refresh();
    }

    @Override
    protected void onDestroy() {
        ioExecutor.shutdownNow();
        super.onDestroy();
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
        TypedValue out = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, out, true);
        selectableBgResId = out.resourceId;
    }

    private void buildUi() {
        final int dp16 = Ui.dp(this, 16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colorSurface);
        Ui.applySystemBarInsets(root);

        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle("容器文件管理");
        toolbar.setTitleTextColor(colorOnSurface);
        toolbar.setBackgroundColor(colorSurface);
        root.addView(toolbar, Ui.matchWrap());

        pathView = new TextView(this);
        pathView.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        pathView.setTextColor(colorOnSurfaceVariant);
        pathView.setSingleLine(true);
        pathView.setEllipsize(TextUtils.TruncateAt.START);
        pathView.setPadding(dp16, 0, dp16, Ui.dp(this, 8));
        root.addView(pathView, Ui.matchWrap());

        // 文件列表：Filled Card 容器，与设置页卡片一致
        MaterialCardView card = new MaterialCardView(
                this, null, com.google.android.material.R.attr.materialCardViewFilledStyle);
        card.setRadius(dp16);
        card.setCardElevation(0f);
        card.setStrokeWidth(0);
        card.setCardBackgroundColor(colorSurfaceContainerHighest);

        adapter = new EntryAdapter();
        ListView listView = new ListView(this);
        listView.setBackgroundColor(colorSurfaceContainerHighest);
        // 分隔线从图标右侧开始（16 + 24 + 16dp），右侧保留 16dp
        listView.setDivider(new InsetDrawable(
                new ColorDrawable(colorOutlineVariant), Ui.dp(this, 56), 0, dp16, 0));
        listView.setDividerHeight(Math.max(1, Ui.dp(this, 0.5f)));
        listView.setSelector(selectableBgResId);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((p, v, pos, id) -> onTap(pos));
        listView.setOnItemLongClickListener((p, v, pos, id) -> onLongTap(pos));
        card.addView(listView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        clp.leftMargin = dp16;
        clp.rightMargin = dp16;
        root.addView(card, clp);

        // 底栏：Filled Button
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp16, Ui.dp(this, 12), dp16, Ui.dp(this, 12));
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton importBtn = new MaterialButton(this);
        importBtn.setText("导入文件");
        importBtn.setOnClickListener(v -> pickImport());
        btnRow.addView(importBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton mkdirBtn = new MaterialButton(this);
        mkdirBtn.setText("新建目录");
        mkdirBtn.setOnClickListener(v -> mkdirDialog());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        mlp.leftMargin = Ui.dp(this, 12);
        btnRow.addView(mkdirBtn, mlp);
        bottom.addView(btnRow, Ui.matchWrap());
        TextView hint = new TextView(this);
        hint.setText("点击文件可导出至 /mnt/shared，长按条目可执行删除");
        hint.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        hint.setTextColor(colorOnSurfaceVariant);
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = Ui.matchWrap();
        hlp.topMargin = Ui.dp(this, 4);
        bottom.addView(hint, hlp);
        root.addView(bottom, Ui.matchWrap());

        setContentView(root);
    }

    /** 列表适配器：左侧 Material Icons 图标 + 主/副两行文本（ViewHolder 复用）。 */
    private final class EntryAdapter extends BaseAdapter {
        private final class Holder {
            ImageView icon;
            TextView name;
            TextView meta;
        }

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                int dp16 = Ui.dp(FileManagerActivity.this, 16);
                LinearLayout row = new LinearLayout(FileManagerActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(Ui.dp(FileManagerActivity.this, 56));
                row.setPadding(dp16, Ui.dp(FileManagerActivity.this, 8), dp16,
                        Ui.dp(FileManagerActivity.this, 8));

                h = new Holder();
                h.icon = new ImageView(FileManagerActivity.this);
                int iconSize = Ui.dp(FileManagerActivity.this, 24);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(iconSize, iconSize);
                ilp.rightMargin = dp16;
                row.addView(h.icon, ilp);

                LinearLayout texts = new LinearLayout(FileManagerActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                h.name = new TextView(FileManagerActivity.this);
                h.name.setTextAppearance(
                        com.google.android.material.R.style.TextAppearance_Material3_BodyLarge);
                h.name.setTextColor(colorOnSurface);
                h.name.setSingleLine(true);
                h.name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                texts.addView(h.name, Ui.matchWrap());
                h.meta = new TextView(FileManagerActivity.this);
                h.meta.setTextAppearance(
                        com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
                h.meta.setTextColor(colorOnSurfaceVariant);
                h.meta.setSingleLine(true);
                texts.addView(h.meta, Ui.matchWrap());
                row.addView(texts, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

                row.setTag(h);
                convertView = row;
            } else {
                h = (Holder) convertView.getTag();
            }

            Entry entry = rows.get(position);
            boolean isDir = entry == null || entry.isDir;
            h.icon.setImageResource(isDir ? R.drawable.ic_folder : R.drawable.ic_file);
            h.icon.setImageTintList(ColorStateList.valueOf(
                    isDir ? colorPrimary : colorOnSurfaceVariant));
            if (entry == null) {
                h.name.setText("..");
                h.meta.setText("上级目录");
                h.meta.setVisibility(View.VISIBLE);
            } else if (isDir) {
                h.name.setText(entry.name);
                h.meta.setVisibility(View.GONE);
            } else {
                h.name.setText(entry.name);
                h.meta.setText(sizeText(entry.size));
                h.meta.setVisibility(View.VISIBLE);
            }
            return convertView;
        }
    }

    /** 容器视角路径（/ = rootfs）。 */
    private String containerPath(String absPath) {
        if (absPath.equals(rootfsPath)) return "/";
        return absPath.startsWith(rootfsPath + "/") ? absPath.substring(rootfsPath.length()) : absPath;
    }

    private void refresh() {
        final String targetDir = currentPath;
        pathView.setText(containerPath(targetDir));
        if (!shizukuMode) {
            List<Entry> next = new ArrayList<>();
            if (!targetDir.equals(rootfsPath)) {
                next.add(null);
            }
            File[] kids = new File(targetDir).listFiles();
            if (kids != null) {
                Arrays.sort(kids, Comparator
                        .comparing(File::isFile) // 目录在前
                        .thenComparing(f -> f.getName().toLowerCase()));
                for (File f : kids) {
                    next.add(new Entry(f.getName(), f.getAbsolutePath(), f.isDirectory(), f.length()));
                }
            }
            rows.clear();
            rows.addAll(next);
            adapter.notifyDataSetChanged();
            return;
        }
        ioExecutor.execute(() -> {
            List<Entry> next = new ArrayList<>();
            if (!targetDir.equals(rootfsPath)) {
                next.add(null);
            }
            try {
                String[] rawRows = ShizukuBridge.listDir(targetDir);
                List<Entry> parsed = new ArrayList<>(rawRows.length);
                for (String raw : rawRows) {
                    if (raw.startsWith("D\t")) {
                        String name = raw.substring(2);
                        parsed.add(new Entry(name, targetDir + "/" + name, true, 0L));
                    } else if (raw.startsWith("F\t")) {
                        int tab2 = raw.indexOf('\t', 2);
                        if (tab2 > 2) {
                            long sz = 0L;
                            try {
                                sz = Long.parseLong(raw.substring(2, tab2));
                            } catch (NumberFormatException ignored) {
                            }
                            String name = raw.substring(tab2 + 1);
                            parsed.add(new Entry(name, targetDir + "/" + name, false, sz));
                        }
                    }
                }
                parsed.sort(Comparator
                        .comparing((Entry e) -> !e.isDir)
                        .thenComparing(e -> e.name.toLowerCase()));
                next.addAll(parsed);
            } catch (IOException ignored) {
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !targetDir.equals(currentPath)) return;
                rows.clear();
                rows.addAll(next);
                adapter.notifyDataSetChanged();
            });
        });
    }

    private static String sizeText(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return (n / 1024) + " KB";
        if (n < 1024L * 1024 * 1024) return String.format("%.1f MB", n / 1048576.0);
        return String.format("%.2f GB", n / 1073741824.0);
    }

    private void onTap(int pos) {
        Entry entry = rows.get(pos);
        if (entry == null) { // ".."
            int slash = currentPath.lastIndexOf('/');
            if (slash > 0 && currentPath.length() > rootfsPath.length()) {
                currentPath = currentPath.substring(0, slash);
            }
            refresh();
            return;
        }
        if (entry.isDir) {
            currentPath = entry.path;
            refresh();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(entry.name)
                .setItems(new String[]{"导出至 /mnt/shared", "删除"}, (d, which) -> {
                    if (which == 0) exportFile(entry);
                    else confirmDelete(entry);
                })
                .show();
    }

    private boolean onLongTap(int pos) {
        Entry entry = rows.get(pos);
        if (entry != null) confirmDelete(entry);
        return true;
    }

    private void confirmDelete(Entry entry) {
        new MaterialAlertDialogBuilder(this)
                .setTitle("确认删除")
                .setMessage("确认删除 " + containerPath(entry.path)
                        + (entry.isDir ? " 及其全部子项" : "") + "？")
                .setPositiveButton("删除", (d, w) -> ioExecutor.execute(() -> {
                    ProotRunner.deletePath(this, new File(entry.path));
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) refresh();
                    });
                }))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 导出：复制到 /sdcard/dsh-shared（容器内即 /mnt/shared）。 */
    private void exportFile(Entry entry) {
        File destDir = ProotRunner.sharedDir();
        File dest = uniqueName(destDir, entry.name);
        if (!shizukuMode) {
            try {
                copyFile(new File(entry.path), dest);
                Toast.makeText(this, "已导出至 " + dest.getAbsolutePath(), Toast.LENGTH_LONG).show();
            } catch (IOException e) {
                Toast.makeText(this, "导出失败：" + e.getMessage()
                        + "\n请在设置中授予「所有文件访问权限」后重试", Toast.LENGTH_LONG).show();
            }
            return;
        }
        ioExecutor.execute(() -> {
            try {
                ShizukuBridge.copyToFile(entry.path, dest);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, "已导出至 " + dest.getAbsolutePath(), Toast.LENGTH_LONG).show();
                    }
                });
            } catch (IOException e) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, "导出失败：" + e.getMessage()
                                + "\n请在设置中授予「所有文件访问权限」后重试", Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private static File uniqueName(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            f = new File(dir, base + "(" + i + ")" + ext);
            if (!f.exists()) return f;
        }
    }

    private static void copyFile(File src, File dest) throws IOException {
        try (InputStream in = Files.newInputStream(src.toPath());
             OutputStream out = new FileOutputStream(dest)) {
            copyStream(in, out);
        }
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[32 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
    }

    /** 导入：SAF 选文件（免存储权限），复制进当前目录。 */
    private void pickImport() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_IMPORT);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                uris.add(clip.getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        final String targetDir = currentPath;
        if (!shizukuMode) {
            int ok = 0;
            int fail = 0;
            for (Uri u : uris) {
                try {
                    importUri(u, targetDir);
                    ok++;
                } catch (IOException e) {
                    fail++;
                }
            }
            refresh();
            Toast.makeText(this, "导入完成：成功 " + ok + " 项" + (fail > 0 ? "，失败 " + fail + " 项" : ""),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        ioExecutor.execute(() -> {
            int ok = 0;
            int fail = 0;
            for (Uri u : uris) {
                try {
                    String name = uniqueRemoteName(targetDir, displayName(u));
                    if (ShizukuBridge.copyFromUri(this, u, targetDir + "/" + name, 0644)) ok++;
                    else fail++;
                } catch (IOException e) {
                    fail++;
                }
            }
            final int fOk = ok;
            final int fFail = fail;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                refresh();
                Toast.makeText(this, "导入完成：成功 " + fOk + " 项" + (fFail > 0 ? "，失败 " + fFail + " 项" : ""),
                        Toast.LENGTH_SHORT).show();
            });
        });
    }

    private String uniqueRemoteName(String dirPath, String name) throws IOException {
        if (ShizukuBridge.statPath(dirPath + "/" + name) == 0) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            String candidate = base + "(" + i + ")" + ext;
            if (ShizukuBridge.statPath(dirPath + "/" + candidate) == 0) return candidate;
        }
    }

    private void importUri(Uri uri, String dirPath) throws IOException {
        String name = displayName(uri);
        File dest = uniqueName(new File(dirPath), name);
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(dest)) {
            if (in == null) throw new IOException("无法读取所选文件");
            copyStream(in, out);
        }
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.isEmpty()) name = "import-" + System.currentTimeMillis();
        return name.replace('/', '_');
    }

    private void mkdirDialog() {
        TextInputLayout til = new TextInputLayout(
                this, null, com.google.android.material.R.attr.textInputFilledStyle);
        til.setHint("目录名称");
        TextInputEditText et = new TextInputEditText(til.getContext());
        et.setSingleLine(true);
        til.addView(et, Ui.matchWrap());
        FrameLayout box = new FrameLayout(this);
        int h = Ui.dp(this, 24);
        box.setPadding(h, Ui.dp(this, 8), h, 0);
        box.addView(til, Ui.matchWrap());
        new MaterialAlertDialogBuilder(this)
                .setTitle("新建目录")
                .setView(box)
                .setPositiveButton("创建", (d, w) -> {
                    CharSequence text = et.getText();
                    String name = (text == null ? "" : text.toString()).trim().replace("/", "");
                    if (name.isEmpty()) return;
                    if (!shizukuMode) {
                        File f = new File(currentPath, name);
                        if (f.exists() || !f.mkdirs()) {
                            Toast.makeText(this, "目录创建失败（目标已存在或权限不足）", Toast.LENGTH_SHORT).show();
                        }
                        refresh();
                        return;
                    }
                    final String dirTarget = currentPath + "/" + name;
                    ioExecutor.execute(() -> {
                        boolean created;
                        try {
                            created = ShizukuBridge.statPath(dirTarget) == 0
                                    && ShizukuBridge.mkdirs(dirTarget, 0755);
                        } catch (IOException e) {
                            created = false;
                        }
                        final boolean ok = created;
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (!ok) {
                                Toast.makeText(this, "目录创建失败（目标已存在或权限不足）", Toast.LENGTH_SHORT).show();
                            }
                            refresh();
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
