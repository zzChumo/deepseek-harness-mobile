package com.dshmobile.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 前台服务：持有 proot 容器进程，保证后台存活。 */
public class HarnessService extends Service {

    public static final String ACTION_START = "com.dshmobile.app.action.START";
    public static final String ACTION_STOP = "com.dshmobile.app.action.STOP";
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

    private static Process process;
    private static Process sshdProcess;
    private static boolean running;
    /** pump 线程本进程内检测到的加载失败插件包名（供退出后隔离）。 */
    private volatile String brokenPlugin;
    /** 已隔离过的插件，避免同一插件反复触发隔离-重启循环。 */
    private final java.util.Set<String> quarantined = new java.util.HashSet<>();

    private ExecutorService executor;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean wantRun;
    /** 本服务进程是否还没尝试过把容器内 dsh 对齐到补丁包目标版本。 */
    private boolean alignAttempted = true;

    public static boolean isRunning() {
        return running && process != null && process.isAlive();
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

    @Override
    public void onCreate() {
        super.onCreate();
        executor = Executors.newSingleThreadExecutor();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            wantRun = false;
            // 停止必须真正杀掉容器与全部服务（通知栏的「停止」= 关机语义）。
            // 绝不能放进 executor：runLoop 永久占着单线程（while 循环阻塞在
            // process.waitFor()），stop 任务会排在它后面永远执行不到——
            // 通知栏停止和设置页停止/重启因此全部失效。独立线程执行停止。
            new Thread(() -> {
                stopContainer();
                stopForeground(true);
                stopSelf();
            }, "dsh-harness-stop").start();
            return START_NOT_STICKY;
        }
        startForegroundCompat(buildNotification("正在启动容器服务…"));
        acquireWakeLock();
        wantRun = true;
        if (!isRunning()) {
            executor.execute(this::runLoop);
        }
        return START_STICKY;
    }

    private void runLoop() {
        Prefs prefs = Prefs.of(this);
        int restarts = 0;
        while (wantRun) {
            File baseDir = ProotRunner.baseDir(this);
            //noinspection ResultOfMethodCallIgnored
            baseDir.mkdirs();
            File log = new File(baseDir, "dsh-web.log");
            RootDetector.RootEnv env = RootDetector.get();
            appendServiceLog(log, "runtime", env.summary());
            if (env.isShizukuProot()) {
                boolean allowAlign = alignAttempted;
                alignAttempted = false;
                updateNotification("正在同步运行时与覆盖层…");
                ShizukuBridge.ensureRuntimeAndOverlay(this, allowAlign, log);
                if (ShizukuBridge.needsNodePtyFix()) {
                    updateNotification("正在重建 node-pty 原生模块…");
                    boolean fixed = ShizukuBridge.fixNodePty(this, log);
                    updateNotification(fixed
                            ? "node-pty 重建完成，正在启动服务…"
                            : "node-pty 重建失败，详见 dsh-web.log");
                }
            } else {
                ProotRunner.ensureChrootWorkspacePerms(this);
                // 从 proot 切入真 chroot 时，一次性将 proot --link2symlink 产生的宿主路径
                // .l2s.* 符号链接实体化，修复历史会话、附件与 pnpm 插件无法读取的问题
                if (ProotRunner.needsChrootLink2SymlinkMigration(this)) {
                    updateNotification("正在迁移 link2symlink 符号链接…");
                    ProotRunner.migrateChrootLink2Symlinks(this, log);
                }
                // 先完成 Node.js 运行时升级、dsh 版本对齐与覆盖层自愈，再检查新安装树的 node-pty。
                ensureHarnessOverlay(log);
                // 启动前自检 node-pty：pty.node 缺失时先就地重建再启动，避免无意义的崩溃-重启循环
                if (NodePtyFixer.needsFix(ProotRunner.rootfsDir(this))) {
                    updateNotification("正在重建 node-pty 原生模块…");
                    boolean fixed = NodePtyFixer.fix(this, log);
                    if (fixed) ProotRunner.fixAppOwnedDirs(this);
                    updateNotification(fixed
                            ? "node-pty 重建完成，正在启动服务…"
                            : "node-pty 重建失败，详见 dsh-web.log");
                }
            }
            final int port = prefs.getPort();
            try {
                updateNotification("运行中（" + env.shortLabel() + " · 127.0.0.1:" + port + "）");
                // 先清理上次强杀 App 后可能残留的 chroot 孤儿进程，避免 EADDRINUSE 反复崩溃重启
                ProotRunner.killStaleChrootProcess(this, "dsh-web");
                // 先起 Web：容器 SSH 要 apt 装 openssh，网络差时可能耗时数十秒甚至
                // 失败重试，绝不能挡在 Web 关键路径前（否则界面迟迟进不去）。
                process = ProotRunner.startWeb(this, port);
                running = true;
                final Process p = process;
                Thread pump = new Thread(() -> pumpWebOutput(p, log), "dsh-web-log");
                pump.setDaemon(true);
                pump.start();
                startSshdAsync(prefs);
                int code = process.waitFor();
                // 等 pump 把退出前的最后几行（含插件加载错误）读完，否则可能
                // waitFor 先返回、brokenPlugin 还没被设置
                try {
                    pump.join(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                running = false;
                if (!wantRun) break;
                // 插件加载失败会拖垮整个 dsh web（plugin tree failed to load）。
                // 先把它从 profile 的 bundles 里摘掉再重启，让 UI 能起来；隔离本身
                // 不计入重启次数，避免和普通崩溃互相挤占配额。
                String broken = brokenPlugin;
                brokenPlugin = null;
                if (broken != null && quarantined.add(broken) && quarantinePlugin(broken)) {
                    updateNotification("已隔离不兼容插件 " + broken + "，正在重启服务");
                    Thread.sleep(1000);
                    continue;
                }
                restarts++;
                if (restarts > MAX_RESTART) {
                    updateNotification("服务连续异常退出，已停止自动重启（详见 dsh-web.log）");
                    break;
                }
                updateNotification("服务异常退出（exit=" + code + "），3s 后重试…");
                Thread.sleep(3000);
            } catch (IOException e) {
                running = false;
                updateNotification("服务启动失败：" + e.getMessage());
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        running = false;
        releaseWakeLock();
        if (!wantRun) {
            stopForeground(true);
            stopSelf();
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
    private void ensureHarnessOverlay(File logFile) {
        try {
            if (!BootstrapInstaller.ensureNode24(this, logFile)) return;
            File overlayDir = HarnessOverlayAssets.extract(this, new File(getCacheDir(), "harness-overlay"));
            File rootfs = ProotRunner.rootfsDir(this);
            String targetVersion = HarnessOverlay.targetVersion(overlayDir);
            if (alignAttempted && targetVersion != null
                    && !targetVersion.equals(HarnessOverlay.installedHarnessVersion(rootfs))) {
                alignAttempted = false;
                updateNotification("正在同步 @deepseek-ai/dsh 至 " + targetVersion + "…");
                BootstrapInstaller.alignHarnessVersion(this, targetVersion, logFile);
            }
            if (!HarnessOverlay.needsApply(rootfs, overlayDir)) return;
            updateNotification("正在同步本地覆盖层（harness-overlay）…");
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
    private void startSshdAsync(Prefs prefs) {
        new Thread(() -> {
            File sshLog = new File(ProotRunner.baseDir(this), "dsh-sshd.log");
            startSshd(prefs, sshLog);
        }, "dsh-sshd-boot").start();
    }

    /** 启动容器内 sshd：老容器没有就先联网补装（失败不影响 Web 服务）。 */
    private void startSshd(Prefs prefs, File log) {
        if (ProotRunner.isShizukuProotMode()) {
            ShizukuBridge.ensureSshServerInstalled(this, log);
            if (!ShizukuBridge.isFile(ShizukuShellService.SHIZUKU_BASE + "/rootfs/usr/sbin/sshd")) {
                return;
            }
        } else {
            BootstrapInstaller.ensureSshServerInstalled(this, log);
            if (!new File(ProotRunner.rootfsDir(this), "usr/sbin/sshd").isFile()) return;
        }
        if (sshdProcess != null && sshdProcess.isAlive()) return;
        ProotRunner.killStaleChrootProcess(this, "dsh-sshd");
        try {
            sshdProcess = ProotRunner.startSshd(this, prefs.getSshPort(), log);
        } catch (IOException e) {
            updateNotification("sshd 启动失败：" + e.getMessage());
        }
    }

    private void stopContainer() {
        // 状态先置 false：设置页/按钮立即反映"已停止"，
        // 不必等强杀兜底（最长 3s）走完
        running = false;
        Process p = process;
        process = null;
        ProotRunner.destroyProcess(this, p, "dsh-web");
        Process s = sshdProcess;
        sshdProcess = null;
        ProotRunner.destroyProcess(this, s, "dsh-sshd");
        running = false;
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
        wantRun = false;
        stopContainer();
        releaseWakeLock();
        if (executor != null) executor.shutdownNow();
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
