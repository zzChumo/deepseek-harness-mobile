package com.dshmobile.app;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.divider.MaterialDivider;
import com.google.android.material.textfield.TextInputEditText;

import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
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
        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle("容器终端");
        toolbar.setTitleTextColor(colorOnSurface);
        toolbar.setBackgroundColor(colorSurface);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.addView(tonalAction("清屏", v -> {
            synchronized (lock) {
                buffer.setLength(0);
            }
            output.setText("");
        }));
        MaterialButton restartBtn = tonalAction("重启", v -> startShell());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = Ui.dp(this, 8);
        actions.addView(restartBtn, rlp);

        Toolbar.LayoutParams alp = new Toolbar.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        alp.rightMargin = Ui.dp(this, 12);
        toolbar.addView(actions, alp);
        root.addView(toolbar, Ui.matchWrap());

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
        inputBar.setBackgroundColor(colorSurfaceContainer);
        final int barPadH = Ui.dp(this, 12);
        final int barPadV = Ui.dp(this, 8);
        inputBar.setPadding(barPadH, barPadV, barPadH, barPadV);

        MaterialCardView inputBox = new MaterialCardView(
                this, null, com.google.android.material.R.attr.materialCardViewFilledStyle);
        inputBox.setRadius(Ui.dp(this, 20));
        inputBox.setCardElevation(0f);
        inputBox.setStrokeWidth(0);
        inputBox.setCardBackgroundColor(colorSurfaceContainerHigh);

        LinearLayout inputInner = new LinearLayout(this);
        inputInner.setOrientation(LinearLayout.HORIZONTAL);
        inputInner.setGravity(Gravity.CENTER_VERTICAL);
        inputInner.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 4));

        TextView prompt = new TextView(this);
        prompt.setText("$");
        prompt.setTextColor(colorPrimary);
        prompt.setTextSize(13);
        prompt.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        prompt.setPadding(0, 0, Ui.dp(this, 6), 0);
        inputInner.addView(prompt);

        input = new TextInputEditText(this);
        input.setTextColor(colorOnSurface);
        input.setHintTextColor(colorOnSurfaceVariant);
        input.setHint("输入 Shell 命令");
        input.setTextSize(13);
        input.setTypeface(Typeface.MONOSPACE);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setBackground(null);
        input.setMinimumHeight(Ui.dp(this, 36));
        input.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        input.setOnEditorActionListener((v, actionId, ev) -> {
            send();
            return true;
        });
        inputInner.addView(input, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        inputBox.addView(inputInner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        inputBar.addView(inputBox, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        MaterialButton sendBtn = new MaterialButton(this);
        sendBtn.setText("执行");
        sendBtn.setInsetTop(0);
        sendBtn.setInsetBottom(0);
        sendBtn.setMinimumHeight(Ui.dp(this, 40));
        sendBtn.setMinHeight(Ui.dp(this, 40));
        sendBtn.setMinWidth(0);
        sendBtn.setMinimumWidth(0);
        sendBtn.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
        sendBtn.setOnClickListener(v -> send());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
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

    private MaterialButton tonalAction(String text, View.OnClickListener click) {
        MaterialButton btn = new MaterialButton(this, null, R.attr.harnessTonalButtonStyle);
        btn.setText(text);
        btn.setTextSize(13);
        btn.setInsetTop(0);
        btn.setInsetBottom(0);
        btn.setMinimumHeight(Ui.dp(this, 34));
        btn.setMinHeight(Ui.dp(this, 34));
        btn.setMinimumWidth(0);
        btn.setMinWidth(0);
        btn.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), 0);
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
        input.setText("");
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
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            }, 60);
        }
    }

    @Override
    protected void onDestroy() {
        stopShell();
        writer.shutdownNow();
        if (handler != null) handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
