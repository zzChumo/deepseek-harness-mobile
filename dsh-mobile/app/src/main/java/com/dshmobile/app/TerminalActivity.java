package com.dshmobile.app;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.divider.MaterialDivider;
import com.google.android.material.textfield.TextInputEditText;

import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 容器终端：在容器 Ubuntu 里跑一个持久 bash（管道收发，非 PTY）。
 * cd / 环境变量等状态在会话内保持；命令卡死时点「重启」杀掉整个 shell 重来。
 * 采用深色调 Material 3 主题与 Material You 动态调色盘取色。
 */
public class TerminalActivity extends AppCompatActivity {

    /** 输出缓冲上限：超出后丢弃早期内容，防长任务刷屏撑爆内存。 */
    private static final int MAX_BUFFER = 80_000;
    private static final int KEEP_BUFFER = 60_000;

    private final StringBuilder buffer = new StringBuilder();
    private final Object lock = new Object();
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private Handler handler;
    private ScrollView scroll;
    private TextView output;
    private TextInputEditText input;
    private Process shell;
    private OutputStream stdin;
    private boolean flushPending;

    private int colorSurface;
    private int colorSurfaceContainer;
    private int colorSurfaceContainerHigh;
    private int colorOnSurface;
    private int colorOnSurfaceVariant;
    private int colorOutlineVariant;
    private int colorPrimary;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        Ui.applyTaskDescription(this);
        WindowInsetsControllerCompat wic =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        wic.setAppearanceLightStatusBars(false);
        wic.setAppearanceLightNavigationBars(false);
        handler = new Handler(Looper.getMainLooper());
        resolveColors();
        buildUi();
        startShell();
    }

    private void resolveColors() {
        colorSurface = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorSurface, Color.parseColor("#111318"));
        colorSurfaceContainer = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorSurfaceContainer, Color.parseColor("#1D2026"));
        colorSurfaceContainerHigh = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.parseColor("#282A2F"));
        colorOnSurface = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurface, Color.parseColor("#E2E2E9"));
        colorOnSurfaceVariant = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.parseColor("#C4C6D0"));
        colorOutlineVariant = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOutlineVariant, Color.parseColor("#44474F"));
        colorPrimary = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorPrimary, Color.parseColor("#AFC6FF"));
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colorSurface);

        // 顶栏：标题 + 清屏/重启
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBaselineAligned(false);
        topBar.setBackgroundColor(colorSurface);
        topBar.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);

        TextView title = new TextView(this);
        title.setText("容器终端");
        title.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
        title.setTextColor(colorOnSurface);
        title.setIncludeFontPadding(false);
        if (Build.VERSION.SDK_INT >= 28) {
            title.setFallbackLineSpacing(false);
        }
        title.setSingleLine(true);
        title.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        tlp.gravity = Gravity.CENTER_VERTICAL;
        topBar.addView(title, tlp);

        final int topBtnHeight = Ui.dp(this, 36);
        MaterialButton clearBtn = tonalAction("清屏", topBtnHeight, v -> {
            synchronized (lock) {
                buffer.setLength(0);
            }
            output.setText("");
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, topBtnHeight);
        clp.gravity = Gravity.CENTER_VERTICAL;
        topBar.addView(clearBtn, clp);

        MaterialButton restartBtn = tonalAction("重启", topBtnHeight, v -> startShell());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, topBtnHeight);
        rlp.gravity = Gravity.CENTER_VERTICAL;
        rlp.leftMargin = Ui.dp(this, 8);
        topBar.addView(restartBtn, rlp);
        root.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 56)));

        MaterialDivider topDiv = new MaterialDivider(this);
        topDiv.setDividerColor(colorOutlineVariant);
        root.addView(topDiv, Ui.matchWrap());

        // 输出区
        output = new TextView(this);
        output.setTextColor(colorOnSurface);
        output.setTextSize(12);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        int op = Ui.dp(this, 12);
        output.setPadding(op, op, op, op);
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(colorSurface);
        scroll.addView(output);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        MaterialDivider bottomDiv = new MaterialDivider(this);
        bottomDiv.setDividerColor(colorOutlineVariant);
        root.addView(bottomDiv, Ui.matchWrap());

        // 输入行
        final LinearLayout inputBar = new LinearLayout(this);
        inputBar.setOrientation(LinearLayout.HORIZONTAL);
        inputBar.setGravity(Gravity.CENTER_VERTICAL);
        inputBar.setBaselineAligned(false);
        inputBar.setBackgroundColor(colorSurfaceContainer);
        final int barPadH = Ui.dp(this, 12);
        final int barPadV = Ui.dp(this, 8);
        final int barItemHeight = Ui.dp(this, 44);
        final int barPillRadius = Ui.dp(this, 22);
        inputBar.setPadding(barPadH, barPadV, barPadH, barPadV);

        MaterialCardView inputBox = new MaterialCardView(
                this, null, com.google.android.material.R.attr.materialCardViewFilledStyle);
        inputBox.setRadius(barPillRadius);
        inputBox.setCardElevation(0f);
        inputBox.setStrokeWidth(0);
        inputBox.setCardBackgroundColor(colorSurfaceContainerHigh);

        LinearLayout inputInner = new LinearLayout(this);
        inputInner.setOrientation(LinearLayout.HORIZONTAL);
        inputInner.setGravity(Gravity.CENTER_VERTICAL);
        inputInner.setBaselineAligned(true);
        inputInner.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0);

        TextView prompt = new TextView(this);
        prompt.setText("$");
        prompt.setTextColor(colorPrimary);
        prompt.setTextSize(13);
        prompt.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        prompt.setIncludeFontPadding(false);
        if (Build.VERSION.SDK_INT >= 28) {
            prompt.setFallbackLineSpacing(false);
        }
        prompt.setGravity(Gravity.CENTER_VERTICAL);
        prompt.setPadding(0, 0, Ui.dp(this, 6), 0);
        inputInner.addView(prompt, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        input = new TextInputEditText(this);
        input.setTextColor(colorOnSurface);
        input.setHintTextColor(colorOnSurfaceVariant);
        input.setHint("输入 Shell 命令");
        input.setTextSize(13);
        input.setTypeface(Typeface.MONOSPACE);
        input.setIncludeFontPadding(false);
        if (Build.VERSION.SDK_INT >= 28) {
            input.setFallbackLineSpacing(false);
        }
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setBackground(null);
        input.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        input.setMinimumHeight(0);
        input.setMinHeight(0);
        input.setPadding(0, 0, 0, 0);
        input.setOnKeyListener((v, keyCode, ev) -> {
            if (ev == null || (keyCode != KeyEvent.KEYCODE_ENTER
                    && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                return false;
            }
            if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
                send();
            }
            return true;
        });
        input.setOnEditorActionListener((v, actionId, ev) -> {
            if (ev != null) {
                int code = ev.getKeyCode();
                if (code != KeyEvent.KEYCODE_ENTER && code != KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    return false;
                }
                if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
                    send();
                }
                return true;
            }
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_UNSPECIFIED) {
                send();
                return true;
            }
            return false;
        });
        inputInner.addView(input, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        inputBox.addView(inputInner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        inputBox.setOnClickListener(v -> {
            input.requestFocus();
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) {
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            }
        });
        LinearLayout.LayoutParams iblp = new LinearLayout.LayoutParams(0, barItemHeight, 1);
        iblp.gravity = Gravity.CENTER_VERTICAL;
        inputBar.addView(inputBox, iblp);

        MaterialButton sendBtn = new MaterialButton(this);
        sendBtn.setText("执行");
        sendBtn.setTextSize(14);
        sendBtn.setIncludeFontPadding(false);
        if (Build.VERSION.SDK_INT >= 28) {
            sendBtn.setFallbackLineSpacing(false);
        }
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setInsetTop(0);
        sendBtn.setInsetBottom(0);
        sendBtn.setMinimumHeight(0);
        sendBtn.setMinHeight(0);
        sendBtn.setMinWidth(0);
        sendBtn.setMinimumWidth(0);
        sendBtn.setPadding(Ui.dp(this, 18), 0, Ui.dp(this, 18), 0);
        sendBtn.setCornerRadius(barPillRadius);
        sendBtn.setOnClickListener(v -> send());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, barItemHeight);
        slp.gravity = Gravity.CENTER_VERTICAL;
        slp.leftMargin = Ui.dp(this, 8);
        inputBar.addView(sendBtn, slp);
        root.addView(inputBar, Ui.matchWrap());

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets sys = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(sys.left, sys.top, sys.right, Math.max(0, ime.bottom - sys.bottom));
            inputBar.setPadding(barPadH, barPadV, barPadH, barPadV + sys.bottom);
            return insets;
        });

        setContentView(root);
        ViewCompat.requestApplyInsets(root);
    }

    private MaterialButton tonalAction(String text, int heightPx, View.OnClickListener click) {
        MaterialButton btn = new MaterialButton(this, null, R.attr.harnessTonalButtonStyle);
        btn.setText(text);
        btn.setTextSize(13);
        btn.setIncludeFontPadding(false);
        if (Build.VERSION.SDK_INT >= 28) {
            btn.setFallbackLineSpacing(false);
        }
        btn.setGravity(Gravity.CENTER);
        btn.setInsetTop(0);
        btn.setInsetBottom(0);
        btn.setMinimumHeight(0);
        btn.setMinHeight(0);
        btn.setMinimumWidth(0);
        btn.setMinWidth(0);
        btn.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0);
        btn.setCornerRadius(heightPx / 2);
        btn.setOnClickListener(click);
        return btn;
    }

    private void startShell() {
        stopShell();
        if (!ProotRunner.isContainerReady(this)) {
            append("[shell] 容器未初始化，请先完成环境部署。\n");
            return;
        }
        try {
            String launch = ProotRunner.buildLoadProfileEnvScript(ProotRunner.isChrootMode())
                    + "exec /bin/bash --noprofile --norc";
            shell = ProotRunner.execPiped(this, Arrays.asList("/bin/bash", "-c", launch), "dsh-term");
            stdin = shell.getOutputStream();
            Process p = shell;
            new Thread(() -> readLoop(p), "dsh-term-read").start();
            append("[shell] 会话已建立（" + RootDetector.get().shortLabel()
                    + "，cwd=/home/dsh）\n");
        } catch (IOException e) {
            append("[shell] 进程启动失败：" + e.getMessage() + "\n");
        }
    }

    private void stopShell() {
        final Process p = shell;
        shell = null;
        stdin = null;
        if (p != null) {
            Thread stopper = new Thread(
                    () -> ProotRunner.destroyProcess(this, p, "dsh-term"),
                    "dsh-term-stop");
            stopper.setDaemon(true);
            stopper.start();
        }
    }

    private void readLoop(Process p) {
        try (InputStreamReader r =
                     new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)) {
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) != -1) {
                append(new String(buf, 0, n));
            }
        } catch (IOException ignored) {
        }
        // 只有当前会话自然退出才提示（被「重启」替换掉的旧会话不刷提示）
        if (p == shell) {
            append("\n[shell] 进程已退出，点击「重启」重建会话\n");
        }
    }

    private void send() {
        Editable text = input.getText();
        String cmd = text == null ? "" : text.toString();
        if (text != null) {
            text.clear();
        } else {
            input.setText("");
        }
        retainInputFocus();
        OutputStream out = stdin;
        if (shell == null || out == null || !shell.isAlive()) {
            append("[shell] 会话未就绪，请点击「重启」\n");
            return;
        }
        if (!cmd.isEmpty()) {
            append("$ " + cmd + "\n");
        }
        writer.execute(() -> {
            try {
                out.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                handler.post(() -> append("[写入失败: " + e.getMessage() + "]\n"));
            }
        });
    }

    private void append(String s) {
        boolean shouldSchedule;
        synchronized (lock) {
            buffer.append(s);
            if (buffer.length() > MAX_BUFFER) {
                buffer.delete(0, buffer.length() - KEEP_BUFFER);
                buffer.insert(0, "[output truncated]\n");
            }
            shouldSchedule = !flushPending;
            flushPending = true;
        }
        if (shouldSchedule) {
            handler.postDelayed(() -> {
                if (isFinishing() || isDestroyed()) return;
                String text;
                synchronized (lock) {
                    flushPending = false;
                    text = buffer.toString();
                }
                output.setText(text);
                scroll.post(this::scrollOutputToBottom);
            }, 60);
        }
    }

    /** 直接按坐标滚至输出底部，避免 ScrollView.fullScroll 触发焦点搜索把光标从输入框抢到可选中的 output。 */
    private void scrollOutputToBottom() {
        if (scroll == null || output == null) return;
        int scrollY = Math.max(0,
                output.getBottom() - scroll.getHeight() + scroll.getPaddingBottom());
        scroll.scrollTo(0, scrollY);
    }

    /** 命令发送后将焦点与光标保留在输入框内，保障连续 Shell 输入体验。 */
    private void retainInputFocus() {
        if (input == null || isFinishing() || isDestroyed()) return;
        if (!input.hasFocus()) {
            input.requestFocus();
        }
        Editable cur = input.getText();
        input.setSelection(cur == null ? 0 : cur.length());
        input.post(() -> {
            if (isFinishing() || isDestroyed() || input == null) return;
            if (!input.hasFocus()) {
                input.requestFocus();
            }
            Editable after = input.getText();
            input.setSelection(after == null ? 0 : after.length());
        });
    }

    @Override
    protected void onDestroy() {
        stopShell();
        writer.shutdownNow();
        if (handler != null) handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
