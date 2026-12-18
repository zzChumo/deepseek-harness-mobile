package com.dshmobile.app;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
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
 */
public class TerminalActivity extends Activity {

    private static final int BG = Color.parseColor("#0D1117");
    private static final int PANEL = Color.parseColor("#161B22");
    private static final int FG = Color.parseColor("#E6EDF3");
    private static final int FG_DIM = Color.parseColor("#8B949E");
    private static final int ACCENT = Color.parseColor("#58A6FF");
    private static final int DIVIDER = Color.parseColor("#30363D");
    /** 输出缓冲上限：超出后丢弃早期内容，防长任务刷屏撑爆内存。 */
    private static final int MAX_BUFFER = 80_000;
    private static final int KEEP_BUFFER = 60_000;

    private final StringBuilder buffer = new StringBuilder();
    private final Object lock = new Object();
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private Handler handler;
    private ScrollView scroll;
    private TextView output;
    private EditText input;
    private Process shell;
    private OutputStream stdin;
    private boolean flushPending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handler = new Handler(Looper.getMainLooper());
        buildUi();
        startShell();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        Ui.applySystemBarInsets(root);

        // 顶栏：标题 + 清屏/重启
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int bp = Ui.dp(this, 8);
        bar.setPadding(bp, bp, bp, bp);
        TextView title = new TextView(this);
        title.setText("容器终端");
        title.setTextColor(FG);
        title.setTextSize(16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(action("清屏", v -> {
            synchronized (lock) {
                buffer.setLength(0);
            }
            output.setText("");
        }));
        bar.addView(action("重启", v -> startShell()));
        root.addView(bar);
        View div = new View(this);
        div.setBackgroundColor(DIVIDER);
        root.addView(div, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 0.5f)));

        // 输出区
        output = new TextView(this);
        output.setTextColor(FG);
        output.setTextSize(12);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        int op = Ui.dp(this, 10);
        output.setPadding(op, op, op, op);
        scroll = new ScrollView(this);
        scroll.addView(output);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        // 输入行
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(PANEL);
        int rp = Ui.dp(this, 8);
        row.setPadding(rp, rp, rp, rp);
        input = new EditText(this);
        input.setTextColor(FG);
        input.setHintTextColor(FG_DIM);
        input.setHint("输入 Shell 命令");
        input.setTextSize(13);
        input.setTypeface(Typeface.MONOSPACE);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setBackground(null);
        input.setOnEditorActionListener((v, actionId, ev) -> {
            send();
            return true;
        });
        row.addView(input, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(action("执行", v -> send()));
        root.addView(row);

        setContentView(root);
    }

    private TextView action(String text, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(ACCENT);
        tv.setTextSize(14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        int h = Ui.dp(this, 12);
        int v = Ui.dp(this, 6);
        tv.setPadding(h, v, h, v);
        tv.setOnClickListener(click);
        return tv;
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
        String cmd = input.getText().toString();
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
