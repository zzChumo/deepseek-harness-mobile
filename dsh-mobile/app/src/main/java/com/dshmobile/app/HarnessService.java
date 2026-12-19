package com.dshmobile.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 前台服务：持有 proot 容器进程，保证后台存活。 */
public class HarnessService extends Service {

    public static final String ACTION_START = "com.dshmobile.app.action.START";
    public static final String ACTION_STOP = "com.dshmobile.app.action.STOP";
    public static final String ACTION_RESTART = "com.dshmobile.app.action.RESTART";
    private static final String CHANNEL_ID = "harness";
    private static final int NOTIF_ID = 1001;
    private static final int MAX_RESTART = 5;
    /** dsh 插件加载失败行：兼容 0.1.x/0.2.x loader 行与 0.3.x startupDiagnostic 格式。 */
    private static final java.util.regex.Pattern BROKEN_PLUGIN =
            java.util.regex.Pattern.compile(
                    "(?:failed to import loader entry \\S+ \\(([^)]+)\\)|\\(([^)]+)\\):\\s*failed to import)");
    private static final java.util.regex.Pattern FAILED_PLUGIN_PACKAGE =
            java.util.regex.Pattern.compile("^\\s+Package:\\s+(\\S+)\\s*$");
    private static final java.util.regex.Pattern FAILED_PLUGIN_IMPORT =
            java.util.regex.Pattern.compile("^\\s+failed to import\\b");

    public enum State {
        STOPPED,
        STARTING,
        RUNNING,
        STOPPING,
        FAILED
    }

    /** 服务运行状态快照（不可变，可供 UI 线程无锁读取）。 */
    public static final class Status {
        public final State state;
        public final String detail;
        /** true 表示由本服务托管的进程处于活跃状态；false 且 RUNNING 表示检测到端口已有独立运行实例。 */
        public final boolean managed;
        public final int port;
        public final long generation;

        Status(State state, String detail, boolean managed, int port, long generation) {
            this.state = state;
            this.detail = detail == null ? "" : detail;
            this.managed = managed;
            this.port = port;
            this.generation = generation;
        }
    }

    private static final Object STATE_LOCK = new Object();
    private static final AtomicLong GENERATION = new AtomicLong(0);
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final ExecutorService PROBE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dsh-status-probe");
        t.setDaemon(true);
        return t;
    });

    private static volatile HarnessService activeService;
    private static volatile Process process;
    private static volatile Process sshdProcess;
    private static volatile int activePort;
    private static volatile boolean startPending;
    private static volatile boolean loopRunning;
    private static volatile Status currentStatus = new Status(State.STOPPED, "已停止", false, 0, 0L);

    /** pump 线程本进程内检测到的加载失败插件包名（供退出后隔离）。 */
    private volatile String brokenPlugin;
    /** 已隔离过的插件，避免同一插件反复触发隔离-重启循环。 */
    private final java.util.Set<String> quarantined = new java.util.HashSet<>();

    private ExecutorService executor;
    private ExecutorService stopExecutor;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean wantRun;
    /** 本服务进程是否还没尝试过把容器内 dsh 对齐到补丁包目标版本。 */
    private boolean alignAttempted = true;

    public static boolean isRunning() {
        return currentStatus.state == State.RUNNING;
    }

    public static Status getStatus() {
        return currentStatus;
    }

    public static long currentGeneration() {
        return GENERATION.get();
    }

    public static void addStateListener(Runnable listener) {
        if (listener != null) STATE_LISTENERS.addIfAbsent(listener);
    }

    public static void removeStateListener(Runnable listener) {
        if (listener != null) STATE_LISTENERS.remove(listener);
    }

    /**
     * 真实 HTTP 就绪探测（TCP 建连不代表服务已完成启动；任意 HTTP 响应码均视为已就绪）。
     * 严禁在主线程调用。
     */
    public static boolean isHttpReady(int port) {
        if (port <= 0 || port >= 65536) return false;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/").openConnection();
            conn.setConnectTimeout(800);
            conn.setReadTimeout(1500);
            conn.setInstanceFollowRedirects(false);
            conn.getResponseCode();
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 在后台线程对受管进程存活状态与 127.0.0.1:&lt;port&gt; HTTP 可达性做联合核验，
     * 修正因 App 重建、包装进程提前退出或端口独立实例导致的状态漂移。
     */
    public static void refreshStatusAsync(Context ctx) {
        refreshStatusAsync(ctx, null);
    }

    /**
     * 在后台线程对受管进程存活状态与 127.0.0.1:&lt;port&gt; HTTP 可达性做联合核验，
     * 修正因 App 重建、包装进程提前退出或端口独立实例导致的状态漂移。
     *
     * @param onDone 可选回调（在主线程执行），用于手动点击刷新时给出结果反馈
     */
    public static void refreshStatusAsync(Context ctx, Runnable onDone) {
        final Context appCtx = ctx.getApplicationContext();
        PROBE_EXECUTOR.execute(() -> {
            try {
                Status snap = currentStatus;
                if (snap.state == State.STOPPING) return;
                int configuredPort = Prefs.of(appCtx).getPort();
                Process p;
                int managedPort;
                synchronized (STATE_LOCK) {
                    snap = currentStatus;
                    if (snap.state == State.STOPPING) return;
                    p = process;
                    managedPort = activePort > 0 ? activePort : configuredPort;
                    // 处于启动前置阶段（尚未拉起 Web 进程）时不打断步骤提示
                    if (snap.state == State.STARTING && p == null) return;
                }
                boolean procAlive = false;
                if (p != null) {
                    try {
                        procAlive = p.isAlive();
                    } catch (Exception ignored) {
                        procAlive = false;
                    }
                }
                int probePort = procAlive ? managedPort : configuredPort;
                boolean httpUp = isHttpReady(probePort);
                if (procAlive && !httpUp) {
                    // 进程存活但单次探测超时：短暂间隔后复查一次，避免瞬时高负载误报
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    httpUp = isHttpReady(probePort);
                }
                synchronized (STATE_LOCK) {
                    if (currentStatus.generation != snap.generation) return;
                    if (currentStatus.state == State.STOPPING) return;
                    if (procAlive && httpUp) {
                        RootDetector.RootEnv env = RootDetector.getCached();
                        String label = env != null ? env.shortLabel() + " · " : "";
                        publishStateLocked(State.RUNNING,
                                "运行中（" + label + "127.0.0.1:" + managedPort + "）",
                                true, managedPort, currentStatus.generation);
                    } else if (procAlive) {
                        if (currentStatus.state != State.STARTING) {
                            publishStateLocked(State.STARTING,
                                    "进程已启动，端口未响应（127.0.0.1:" + managedPort + "）",
                                    true, managedPort, currentStatus.generation);
                        }
                    } else if (currentStatus.state == State.STARTING) {
                        // 受管进程刚退出，交由 runLoop 处理重试或失败态
                        return;
                    } else if (httpUp) {
                        publishStateLocked(State.RUNNING,
                                "运行中（独立进程 · 127.0.0.1:" + configuredPort + "）",
                                false, configuredPort, currentStatus.generation);
                    } else if (currentStatus.state != State.FAILED) {
                        publishStateLocked(State.STOPPED, "已停止",
                                false, configuredPort, currentStatus.generation);
                    }
                }
            } finally {
                if (onDone != null) MAIN_HANDLER.post(onDone);
            }
        });
    }

    public static void startService(Context ctx) {
        Intent i = new Intent(ctx, HarnessService.class);
        i.setAction(ACTION_START);
        ctx.startForegroundService(i);
    }

    public static void stopService(Context ctx) {
        Intent i = new Intent(ctx, HarnessService.class);
        i.setAction(ACTION_STOP);
        ctx.startService(i);
    }

    public static void restartService(Context ctx) {
        Intent i = new Intent(ctx, HarnessService.class);
        i.setAction(ACTION_RESTART);
        ctx.startForegroundService(i);
    }

    private static void publishStateLocked(State state, String detail, boolean managed,
                                           int port, long generation) {
        Status prev = currentStatus;
        if (prev.state == state
                && prev.managed == managed
                && prev.port == port
                && prev.generation == generation
                && prev.detail.equals(detail == null ? "" : detail)) {
            return;
        }
        currentStatus = new Status(state, detail, managed, port, generation);
        MAIN_HANDLER.post(() -> {
            for (Runnable r : STATE_LISTENERS) {
                try {
                    r.run();
                } catch (Exception ignored) {
                }
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        synchronized (STATE_LOCK) {
            activeService = this;
        }
        executor = Executors.newSingleThreadExecutor();
        stopExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "dsh-harness-stop");
            t.setDaemon(true);
            return t;
        });
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            handleStopCommand();
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            handleRestartCommand();
            return START_STICKY;
        }
        handleStartCommand();
        return START_STICKY;
    }

    private void handleStartCommand() {
        final int port = Prefs.of(this).getPort();
        final long gen;
        final boolean shouldStart;
        final String notifText;
        synchronized (STATE_LOCK) {
            if (wantRun && (startPending || loopRunning)) {
                shouldStart = false;
                gen = GENERATION.get();
                notifText = currentStatus.detail.isEmpty() ? "正在启动容器服务…" : currentStatus.detail;
            } else {
                shouldStart = true;
                gen = GENERATION.incrementAndGet();
                wantRun = true;
                startPending = true;
                notifText = "正在启动容器服务…";
                publishStateLocked(State.STARTING, notifText, true, port, gen);
                STATE_LOCK.notifyAll();
            }
        }
        startForegroundCompat(buildNotification(notifText));
        acquireWakeLock();
        if (shouldStart) {
            enqueueLoopAfterStop(gen);
        }
    }

    private void handleStopCommand() {
        final int port = Prefs.of(this).getPort();
        final long stopGen;
        final Process oldWeb;
        final Process oldSshd;
        synchronized (STATE_LOCK) {
            stopGen = GENERATION.incrementAndGet();
            wantRun = false;
            startPending = false;
            oldWeb = process;
            process = null;
            oldSshd = sshdProcess;
            sshdProcess = null;
            activePort = 0;
            publishStateLocked(State.STOPPING, "正在停止服务…", false, port, stopGen);
            STATE_LOCK.notifyAll();
        }
        // 在独立串行队列 stopExecutor 上杀掉容器进程（绝不阻塞在 runLoop 的 waitFor 后面），
        // 随后在 executor 排入收尾任务，保证旧 runLoop 完整退出后再切 STOPPED 与 stopSelf。
        try {
            stopExecutor.execute(() -> {
                destroyContainerProcesses(oldWeb, oldSshd);
                try {
                    executor.execute(() -> {
                        if (GENERATION.get() != stopGen) return;
                        int curPort = Prefs.of(this).getPort();
                        boolean stillUp = isHttpReady(curPort);
                        synchronized (STATE_LOCK) {
                            if (GENERATION.get() != stopGen) return;
                            if (stillUp) {
                                publishStateLocked(State.RUNNING,
                                        "运行中（外部进程占用 · 127.0.0.1:" + curPort + "）",
                                        false, curPort, stopGen);
                            } else {
                                publishStateLocked(State.STOPPED, "已停止",
                                        false, curPort, stopGen);
                            }
                        }
                        MAIN_HANDLER.post(() -> {
                            if (GENERATION.get() != stopGen) return;
                            releaseWakeLock();
                            stopForeground(true);
                            stopSelf();
                        });
                    });
                } catch (RejectedExecutionException ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void handleRestartCommand() {
        final int port = Prefs.of(this).getPort();
        final long gen;
        final Process oldWeb;
        final Process oldSshd;
        synchronized (STATE_LOCK) {
            gen = GENERATION.incrementAndGet();
            wantRun = true;
            startPending = true;
            oldWeb = process;
            process = null;
            oldSshd = sshdProcess;
            sshdProcess = null;
            activePort = 0;
            publishStateLocked(State.STOPPING, "正在重启服务…", true, port, gen);
            STATE_LOCK.notifyAll();
        }
        startForegroundCompat(buildNotification("正在重启容器服务…"));
        acquireWakeLock();
        try {
            stopExecutor.execute(() -> {
                destroyContainerProcesses(oldWeb, oldSshd);
                if (!isGenActive(gen)) return;
                updateStep(gen, State.STARTING, "正在启动容器服务…", true, Prefs.of(this).getPort());
                try {
                    executor.execute(() -> runLoop(gen));
                } catch (RejectedExecutionException ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void enqueueLoopAfterStop(long gen) {
        try {
            stopExecutor.execute(() -> {
                if (!isGenActive(gen)) return;
                try {
                    executor.execute(() -> runLoop(gen));
                } catch (RejectedExecutionException ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private boolean isGenActive(long myGen) {
        return wantRun && GENERATION.get() == myGen;
    }

    private void updateStep(long myGen, State state, String text, boolean managed, int port) {
        boolean updated;
        synchronized (STATE_LOCK) {
            if (GENERATION.get() != myGen) return;
            publishStateLocked(state, text, managed, port, myGen);
            updated = true;
        }
        if (updated && state != State.STOPPED) {
            updateNotification(text);
        }
    }

    private boolean sleepInterruptibly(long myGen, long delayMs) {
        long deadline = System.currentTimeMillis() + delayMs;
        synchronized (STATE_LOCK) {
            while (isGenActive(myGen)) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) return true;
                try {
                    STATE_LOCK.wait(rem);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }
    }

    private void runLoop(final long myGen) {
        synchronized (STATE_LOCK) {
            if (!isGenActive(myGen)) {
                if (GENERATION.get() == myGen) startPending = false;
                return;
            }
            loopRunning = true;
            startPending = false;
        }
        Prefs prefs = Prefs.of(this);
        int restarts = 0;
        try {
            while (isGenActive(myGen)) {
                final int port = prefs.getPort();
                File baseDir = ProotRunner.baseDir(this);
                //noinspection ResultOfMethodCallIgnored
                baseDir.mkdirs();
                File log = new File(baseDir, "dsh-web.log");
                RootDetector.RootEnv env = RootDetector.get();
                appendServiceLog(log, "runtime", env.summary());
                if (!isGenActive(myGen)) break;
                if (env.isShizukuProot()) {
                    boolean allowAlign = alignAttempted;
                    alignAttempted = false;
                    updateStep(myGen, State.STARTING, "正在同步运行时与覆盖层…", true, port);
                    ShizukuBridge.ensureRuntimeAndOverlay(this, allowAlign, log);
                    if (!isGenActive(myGen)) break;
                    if (ShizukuBridge.needsNodePtyFix()) {
                        updateStep(myGen, State.STARTING, "正在重建 node-pty 原生模块…", true, port);
                        boolean fixed = ShizukuBridge.fixNodePty(this, log);
                        if (!isGenActive(myGen)) break;
                        updateStep(myGen, State.STARTING, fixed
                                ? "node-pty 重建完成，正在启动服务…"
                                : "node-pty 重建失败，详见 dsh-web.log", true, port);
                    }
                } else {
                    ProotRunner.ensureChrootWorkspacePerms(this);
                    if (!isGenActive(myGen)) break;
                    // 从 proot 切入真 chroot 时，一次性将 proot --link2symlink 产生的宿主路径
                    // .l2s.* 符号链接实体化，修复历史会话、附件与 pnpm 插件无法读取的问题
                    if (ProotRunner.needsChrootLink2SymlinkMigration(this)) {
                        updateStep(myGen, State.STARTING, "正在迁移 link2symlink 符号链接…", true, port);
                        ProotRunner.migrateChrootLink2Symlinks(this, log);
                        if (!isGenActive(myGen)) break;
                    }
                    // 先完成 Node.js 运行时升级、dsh 版本对齐与覆盖层自愈，再检查新安装树的 node-pty。
                    ensureHarnessOverlay(myGen, port, log);
                    if (!isGenActive(myGen)) break;
                    // 启动前自检 node-pty：pty.node 缺失时先就地重建再启动，避免无意义的崩溃-重启循环
                    if (NodePtyFixer.needsFix(ProotRunner.rootfsDir(this))) {
                        updateStep(myGen, State.STARTING, "正在重建 node-pty 原生模块…", true, port);
                        boolean fixed = NodePtyFixer.fix(this, log);
                        if (fixed) ProotRunner.fixAppOwnedDirs(this);
                        if (!isGenActive(myGen)) break;
                        updateStep(myGen, State.STARTING, fixed
                                ? "node-pty 重建完成，正在启动服务…"
                                : "node-pty 重建失败，详见 dsh-web.log", true, port);
                    }
                }
                if (!isGenActive(myGen)) break;
                try {
                    updateStep(myGen, State.STARTING,
                            "正在启动 Web 服务（" + env.shortLabel() + "）…", true, port);
                    // 先清理上次强杀 App 后可能残留的 chroot / Shizuku 孤儿进程，避免 EADDRINUSE 反复崩溃重启
                    ProotRunner.killStaleChrootProcess(this, "dsh-web");
                    if (!isGenActive(myGen)) break;
                    // 先起 Web：容器 SSH 要 apt 装 openssh，网络差时可能耗时数十秒甚至
                    // 失败重试，绝不能挡在 Web 关键路径前（否则界面迟迟进不去）。
                    final Process p = ProotRunner.startWeb(this, port);
                    boolean keepWeb;
                    synchronized (STATE_LOCK) {
                        keepWeb = isGenActive(myGen);
                        if (keepWeb) {
                            process = p;
                            activePort = port;
                        }
                    }
                    if (!keepWeb) {
                        ProotRunner.destroyProcess(this, p, "dsh-web");
                        break;
                    }
                    Thread pump = new Thread(() -> pumpWebOutput(p, log), "dsh-web-log");
                    pump.setDaemon(true);
                    pump.start();
                    startSshdAsync(prefs, myGen);
                    updateStep(myGen, State.STARTING,
                            "等待 HTTP 服务就绪（" + env.shortLabel() + " · 127.0.0.1:" + port + "）…",
                            true, port);
                    final AtomicBoolean becameReady = new AtomicBoolean(false);
                    final String modeLabel = env.shortLabel();
                    Thread readyThread = new Thread(() -> {
                        long startedAt = System.currentTimeMillis();
                        boolean warnedSlow = false;
                        while (isGenActive(myGen) && p.isAlive()) {
                            if (isHttpReady(port)) {
                                if (isGenActive(myGen) && p.isAlive()) {
                                    becameReady.set(true);
                                    updateStep(myGen, State.RUNNING,
                                            "运行中（" + modeLabel + " · 127.0.0.1:" + port + "）",
                                            true, port);
                                }
                                return;
                            }
                            long elapsed = System.currentTimeMillis() - startedAt;
                            long sleepMs = elapsed < 90_000L ? 500L : 3000L;
                            if (!warnedSlow && elapsed >= 90_000L && isGenActive(myGen) && p.isAlive()) {
                                warnedSlow = true;
                                updateStep(myGen, State.STARTING,
                                        "进程已启动，端口尚未响应（127.0.0.1:" + port + "）…",
                                        true, port);
                            }
                            try {
                                Thread.sleep(sleepMs);
                            } catch (InterruptedException e) {
                                return;
                            }
                        }
                    }, "dsh-web-ready");
                    readyThread.setDaemon(true);
                    readyThread.start();

                    int code = p.waitFor();
                    readyThread.interrupt();
                    try {
                        readyThread.join(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    // 等 pump 把退出前的最后几行（含插件加载错误）读完，否则可能
                    // waitFor 先返回、brokenPlugin 还没被设置
                    try {
                        pump.join(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    synchronized (STATE_LOCK) {
                        if (process == p) {
                            process = null;
                            activePort = 0;
                        }
                    }
                    if (!isGenActive(myGen)) break;
                    if (becameReady.get()) {
                        restarts = 0;
                    }
                    // 插件加载失败会拖垮整个 dsh web（plugin tree failed to load）。
                    // 先把它从 profile 的 bundles 里摘掉再重启，让 UI 能起来；隔离本身
                    // 不计入重启次数，避免和普通崩溃互相挤占配额。
                    String broken = brokenPlugin;
                    brokenPlugin = null;
                    if (broken != null && quarantined.add(broken) && quarantinePlugin(broken)) {
                        updateStep(myGen, State.STARTING,
                                "已隔离不兼容插件 " + broken + "，正在重启服务…", true, port);
                        if (!sleepInterruptibly(myGen, 1000L)) break;
                        continue;
                    }
                    restarts++;
                    if (restarts > MAX_RESTART) {
                        updateStep(myGen, State.FAILED,
                                "服务连续异常退出，已停止自动重启（详见 dsh-web.log）", false, port);
                        releaseWakeLock();
                        break;
                    }
                    updateStep(myGen, State.STARTING,
                            "服务异常退出（exit=" + code + "），3s 后重试（" + restarts + "/" + MAX_RESTART + "）…",
                            true, port);
                    if (!sleepInterruptibly(myGen, 3000L)) break;
                } catch (IOException e) {
                    updateStep(myGen, State.FAILED, "服务启动失败：" + e.getMessage(), false, port);
                    releaseWakeLock();
                    break;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            synchronized (STATE_LOCK) {
                if (GENERATION.get() == myGen) {
                    loopRunning = false;
                    startPending = false;
                    activePort = 0;
                    if (wantRun && (currentStatus.state == State.STARTING || currentStatus.state == State.RUNNING)) {
                        publishStateLocked(State.FAILED, "服务已退出（详见 dsh-web.log）",
                                false, prefs.getPort(), myGen);
                    }
                    if (currentStatus.state == State.FAILED) {
                        wantRun = false;
                    }
                }
            }
        }
    }

    /**
     * 实时吞掉 dsh web 的 stdout：逐行写入日志，并检查插件加载失败。
     * 用管道而非文件重定向，避免子进程 stdout 阻塞。
     */
    private void pumpWebOutput(Process p, File log) {
        java.io.FileWriter w = null;
        try {
            w = new java.io.FileWriter(log, true);
        } catch (Exception ignored) {
            // 日志不可写也不能停读管道：否则子进程 stdout 塞满会卡死
        }
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(p.getInputStream(), "UTF-8"))) {
            String line;
            String pendingFailedPkg = null;
            while ((line = r.readLine()) != null) {
                if (w != null) {
                    try {
                        w.write(line);
                        w.write('\n');
                        w.flush();
                    } catch (Exception ignored) {
                        // 单行写失败忽略，继续读
                    }
                }
                // 单行导入失败：0.1.x/0.2.x 或 0.3.x inactiveDiagnostic
                java.util.regex.Matcher m = BROKEN_PLUGIN.matcher(line);
                if (m.find()) {
                    String pkg = m.group(1) != null ? m.group(1) : m.group(2);
                    if (pkg != null) brokenPlugin = pkg;
                    pendingFailedPkg = null;
                    continue;
                }
                // 0.3.x startupDiagnostic 多行格式：Package: <pkg> 后紧跟 failed to import
                java.util.regex.Matcher pm = FAILED_PLUGIN_PACKAGE.matcher(line);
                if (pm.matches()) {
                    pendingFailedPkg = pm.group(1);
                } else if (pendingFailedPkg != null) {
                    if (FAILED_PLUGIN_IMPORT.matcher(line).find()) {
                        brokenPlugin = pendingFailedPkg;
                    }
                    pendingFailedPkg = null;
                }
            }
        } catch (Exception ignored) {
            // 进程结束/管道关闭：正常退出路径
        } finally {
            if (w != null) {
                try {
                    w.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 把加载失败的插件从 profile 的 `dsh.profile.bundles` 里摘掉（只动用户依赖，
     * 绝不碰模板 bundle），这样 `dsh web` 能跳过它正常启动。插件文件仍保留在
     * node_modules；用户之后用 `dsh plugin --profile web add <spec>` 重装兼容版本时，
     * reconcile 会把它重新加回 bundles。
     *
     * @param pkg 失败插件包名（来自启动日志）
     * @return 确实修改了 profile 清单才返回 true
     */
    private boolean quarantinePlugin(String pkg) {
        try {
            if (ProotRunner.isShizukuProotMode()) {
                String remotePath = ShizukuShellService.SHIZUKU_BASE
                        + "/rootfs/home/dsh/.dsh/profiles/web/package.json";
                byte[] raw = ShizukuBridge.readFileBytes(remotePath, 512 * 1024);
                if (raw == null || raw.length == 0) return false;
                String updated = removePluginFromManifest(
                        new String(raw, java.nio.charset.StandardCharsets.UTF_8), pkg);
                return updated != null && ShizukuBridge.writeFileBytes(
                        remotePath, updated.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0644);
            }
            File manifest = new File(ProotRunner.homeDir(this), ".dsh/profiles/web/package.json");
            if (!manifest.isFile()) return false;
            String text = new String(java.nio.file.Files.readAllBytes(manifest.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            String updated = removePluginFromManifest(text, pkg);
            if (updated == null) return false;
            java.nio.file.Files.write(manifest.toPath(),
                    updated.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String removePluginFromManifest(String text, String pkg) throws Exception {
        org.json.JSONObject root = new org.json.JSONObject(text);
        org.json.JSONObject deps = root.optJSONObject("dependencies");
        if (deps == null || !deps.has(pkg)) return null;
        org.json.JSONObject dsh = root.optJSONObject("dsh");
        org.json.JSONObject profile = dsh == null ? null : dsh.optJSONObject("profile");
        org.json.JSONArray bundles = profile == null ? null : profile.optJSONArray("bundles");
        if (bundles == null) return null;
        boolean removed = false;
        for (int i = bundles.length() - 1; i >= 0; i--) {
            if (pkg.equals(bundles.optString(i))) {
                bundles.remove(i);
                removed = true;
            }
        }
        return removed ? root.toString(2) : null;
    }

    /**
     * 启动前自愈本仓库的 harness 覆盖层。
     *
     * <p>容器内的 {@code @deepseek-ai/dsh} 来自 npm，用户重装或升级它之后覆盖就失效
     * 了；这里在每次启动前检查内容哈希，不一致才重新覆盖（一致时零写入）。
     *
     * <p>dsh 0.3.0-rc.2 要求 Node ^24.22.3 || >=26.13.1，已有容器先升级 Node，再对齐 dsh（联网 npm
     * 装包，只在本服务进程里尝试一次），最后走哈希覆盖。
     *
     * @param logFile 追加写覆盖摘要的服务日志
     */
    private void ensureHarnessOverlay(long myGen, int port, File logFile) {
        try {
            if (!BootstrapInstaller.ensureNode24(this, logFile)) return;
            if (!isGenActive(myGen)) return;
            File overlayDir = HarnessOverlayAssets.extract(this, new File(getCacheDir(), "harness-overlay"));
            File rootfs = ProotRunner.rootfsDir(this);
            String targetVersion = HarnessOverlay.targetVersion(overlayDir);
            if (alignAttempted && targetVersion != null
                    && !targetVersion.equals(HarnessOverlay.installedHarnessVersion(rootfs))) {
                alignAttempted = false;
                updateStep(myGen, State.STARTING,
                        "正在同步 @deepseek-ai/dsh 至 " + targetVersion + "…", true, port);
                BootstrapInstaller.alignHarnessVersion(this, targetVersion, logFile);
            }
            if (!isGenActive(myGen)) return;
            if (!HarnessOverlay.needsApply(rootfs, overlayDir)) return;
            updateStep(myGen, State.STARTING, "正在同步本地覆盖层（harness-overlay）…", true, port);
            ProotRunner.fixAppOwnedDirs(this);
            appendServiceLog(logFile, "harness-overlay", HarnessOverlay.apply(rootfs, overlayDir));
        } catch (Exception e) {
            appendServiceLog(logFile, "harness-overlay", "覆盖层同步失败，保留上游包：" + e);
        }
    }

    /** 追加一段摘要到服务日志文件；写日志失败不影响服务启动。 */
    private static void appendServiceLog(File logFile, String tag, String text) {
        try {
            java.nio.file.Files.write(logFile.toPath(),
                    ("\n[" + tag + "] " + text + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 日志不可写（磁盘满/权限）不该阻断服务启动；覆盖结果本身已经写在
            // 通知与下一次 needsApply 的一致性检查里。
        }
    }

    /**
     * 后台启动 SSH：apt 装 openssh 可能很慢甚至失败，单独跑在别的线程并写自己的
     * 日志（dsh-sshd.log），既不拖住 Web，也不把 dsh-web.log 刷满 apt 噪音。
     */
    private void startSshdAsync(Prefs prefs, long myGen) {
        new Thread(() -> {
            if (!isGenActive(myGen)) return;
            File sshLog = new File(ProotRunner.baseDir(this), "dsh-sshd.log");
            startSshd(prefs, myGen, sshLog);
        }, "dsh-sshd-boot").start();
    }

    /** 启动容器内 sshd：老容器没有就先联网补装（失败不影响 Web 服务）。 */
    private void startSshd(Prefs prefs, long myGen, File log) {
        if (ProotRunner.isShizukuProotMode()) {
            ShizukuBridge.ensureSshServerInstalled(this, log);
            if (!ShizukuBridge.isFile(ShizukuShellService.SHIZUKU_BASE + "/rootfs/usr/sbin/sshd")) {
                return;
            }
        } else {
            BootstrapInstaller.ensureSshServerInstalled(this, log);
            if (!new File(ProotRunner.rootfsDir(this), "usr/sbin/sshd").isFile()) return;
        }
        if (!isGenActive(myGen)) return;
        Process existing = sshdProcess;
        if (existing != null && existing.isAlive()) return;
        ProotRunner.killStaleChrootProcess(this, "dsh-sshd");
        if (!isGenActive(myGen)) return;
        try {
            Process s = ProotRunner.startSshd(this, prefs.getSshPort(), log);
            boolean keepSshd;
            synchronized (STATE_LOCK) {
                keepSshd = isGenActive(myGen);
                if (keepSshd) {
                    sshdProcess = s;
                }
            }
            if (!keepSshd) {
                ProotRunner.destroyProcess(this, s, "dsh-sshd");
            }
        } catch (IOException e) {
            appendServiceLog(log, "sshd", "启动失败：" + e.getMessage());
        }
    }

    private void destroyContainerProcesses(Process p, Process s) {
        ProotRunner.destroyProcess(this, p, "dsh-web");
        ProotRunner.destroyProcess(this, s, "dsh-sshd");
    }

    private void acquireWakeLock() {
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dshmobile:harness");
            wakeLock.setReferenceCounted(false);
        }
        if (!wakeLock.isHeld()) {
            wakeLock.acquire(24 * 60 * 60 * 1000L);
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    private void createChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "容器守护服务",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("DeepSeek Harness 容器运行时状态通知");
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, HarnessService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 31
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this, CHANNEL_ID);
        return b.setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(null, "停止", stopPi).build())
                .setOngoing(true)
                .build();
    }

    private void startForegroundCompat(Notification notif) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTIF_ID, buildNotification(text));
    }

    @Override
    public void onDestroy() {
        Process p = null;
        Process s = null;
        boolean wasActive;
        synchronized (STATE_LOCK) {
            wasActive = (activeService == this);
            if (wasActive) {
                activeService = null;
                wantRun = false;
                startPending = false;
                loopRunning = false;
                activePort = 0;
                long gen = GENERATION.incrementAndGet();
                STATE_LOCK.notifyAll();
                p = process;
                process = null;
                s = sshdProcess;
                sshdProcess = null;
                if (currentStatus.managed
                        || currentStatus.state == State.STARTING
                        || currentStatus.state == State.STOPPING) {
                    publishStateLocked(State.STOPPED, "已停止", false,
                            Prefs.of(this).getPort(), gen);
                }
            }
        }
        if (p != null || s != null) {
            final Process fp = p;
            final Process fs = s;
            final Context appCtx = getApplicationContext();
            new Thread(() -> {
                if (fp != null) ProotRunner.destroyProcess(appCtx, fp, "dsh-web");
                if (fs != null) ProotRunner.destroyProcess(appCtx, fs, "dsh-sshd");
            }, "dsh-harness-destroy").start();
        }
        releaseWakeLock();
        if (executor != null) executor.shutdownNow();
        if (stopExecutor != null) stopExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 划卡清任务时最后一搏：趁进程还没被杀，尝试把服务重新拉起来。
        // Android 12+ 后台起前台服务可能抛异常（ForegroundServiceStartNotAllowed
        // 等），拦住即可；荣耀/MagicOS 这类划卡杀整进程的 ROM，最终要靠用户在
        // 系统设置里给本应用开「自启动/允许后台活动」（设置页有入口）。
        if (wantRun) {
            try {
                Intent restart = new Intent(this, HarnessService.class);
                restart.setAction(ACTION_START);
                startForegroundService(restart);
            } catch (Exception e) {
                // 后台启动限制：无系统侧授权时无法绕过，交给 START_STICKY 与用户授权兜底
            }
        }
        super.onTaskRemoved(rootIntent);
    }
}
