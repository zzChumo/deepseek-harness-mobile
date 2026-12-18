package com.dshmobile.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * 宿主 App 侧 Shizuku 封装：负责权限请求、{@link ShizukuShellService} 绑定、
 * 容器进程调度与 {@code /data/local/tmp/dsh-mobile} 文件代理访问。
 *
 * <p>每次通过 Binder 传入管道远端句柄后，均在 {@code finally} 中立即关闭本进程副本，
 * 避免对端退出后读端无法收到 EOF。
 */
public final class ShizukuBridge {

    private static final String SERVICE_TAG = "dsh_shizuku_runtime";
    private static final Object INIT_LOCK = new Object();
    private static final Object BIND_LOCK = new Object();

    private static volatile boolean initialized;
    private static volatile Context appContext;
    private static volatile boolean binderAlive;
    private static volatile CountDownLatch firstBinderLatch = new CountDownLatch(1);
    private static volatile IShizukuShellService service;
    private static volatile CountDownLatch serviceLatch;

    private static final CopyOnWriteArrayList<Runnable> PERMISSION_CALLBACKS =
            new CopyOnWriteArrayList<>();

    private static final Shizuku.OnBinderReceivedListener BINDER_RECEIVED_LISTENER = () -> {
        binderAlive = true;
        firstBinderLatch.countDown();
    };

    private static final Shizuku.OnBinderDeadListener BINDER_DEAD_LISTENER = () -> {
        binderAlive = false;
        synchronized (BIND_LOCK) {
            service = null;
        }
    };

    private static final Shizuku.OnRequestPermissionResultListener PERM_RESULT_LISTENER =
            (requestCode, grantResult) -> {
                for (Runnable cb : PERMISSION_CALLBACKS) {
                    try {
                        cb.run();
                    } catch (Throwable ignored) {
                    }
                }
            };

    private static final ServiceConnection SERVICE_CONN = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            IShizukuShellService stub = IShizukuShellService.Stub.asInterface(binder);
            synchronized (BIND_LOCK) {
                service = stub;
                if (serviceLatch != null) serviceLatch.countDown();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (BIND_LOCK) {
                service = null;
            }
        }
    };

    private ShizukuBridge() {
    }

    public static void init(Context ctx) {
        if (ctx != null) {
            appContext = ctx.getApplicationContext();
        }
        synchronized (INIT_LOCK) {
            if (initialized) return;
            initialized = true;
            try {
                Shizuku.addBinderReceivedListenerSticky(BINDER_RECEIVED_LISTENER);
                Shizuku.addBinderDeadListener(BINDER_DEAD_LISTENER);
                Shizuku.addRequestPermissionResultListener(PERM_RESULT_LISTENER);
                binderAlive = pingQuietly();
                if (binderAlive) firstBinderLatch.countDown();
            } catch (Throwable ignored) {
            }
        }
    }

    public static boolean isBinderAlive() {
        if (binderAlive && pingQuietly()) return true;
        boolean p = pingQuietly();
        binderAlive = p;
        return p;
    }

    private static boolean pingQuietly() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isAuthorized() {
        if (!isBinderAlive()) return false;
        try {
            return !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Shizuku 服务在线但本应用尚未获授运行时权限。 */
    public static boolean needsPermission() {
        if (!isBinderAlive()) return false;
        try {
            return !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void requestPermission(int requestCode) {
        if (!isBinderAlive()) return;
        try {
            if (!Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void addPermissionCallback(Runnable cb) {
        if (cb != null) PERMISSION_CALLBACKS.addIfAbsent(cb);
    }

    public static void removePermissionCallback(Runnable cb) {
        if (cb != null) PERMISSION_CALLBACKS.remove(cb);
    }

    /**
     * 探测 Shizuku 是否已授权且 UserService 可成功连接；可用则返回其 UID（2000 或 0），否则返回 -1。
     */
    public static int probeUid() {
        if (!initialized && appContext != null) init(appContext);
        if (!isBinderAlive()) {
            try {
                firstBinderLatch.await(400L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!isAuthorized()) return -1;
        IShizukuShellService svc = ensureService(5000L);
        if (svc == null) return -1;
        try {
            return svc.getUid();
        } catch (Throwable e) {
            synchronized (BIND_LOCK) {
                service = null;
            }
            return -1;
        }
    }

    public static IShizukuShellService ensureService(long timeoutMs) {
        Context ctx = appContext;
        if (ctx == null || !isAuthorized()) return null;
        IShizukuShellService cur = service;
        if (cur != null && cur.asBinder().pingBinder()) {
            return cur;
        }
        CountDownLatch latch;
        synchronized (BIND_LOCK) {
            cur = service;
            if (cur != null && cur.asBinder().pingBinder()) return cur;
            service = null;
            latch = new CountDownLatch(1);
            serviceLatch = latch;
        }
        try {
            int version = 1;
            try {
                version = (int) ctx.getPackageManager()
                        .getPackageInfo(ctx.getPackageName(), 0).getLongVersionCode();
            } catch (Exception ignored) {
            }
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(ctx.getPackageName(), ShizukuShellService.class.getName()))
                    .daemon(false)
                    .processNameSuffix("shizuku")
                    .tag(SERVICE_TAG)
                    .version(version);
            Shizuku.bindUserService(args, SERVICE_CONN);
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
        return service;
    }

    private static IShizukuShellService requireService() throws IOException {
        IShizukuShellService svc = ensureService(8000L);
        if (svc == null) {
            throw new IOException("Shizuku UserService 未连接或未授权");
        }
        return svc;
    }

    public static boolean isContainerReady() {
        IShizukuShellService svc = ensureService(3000L);
        if (svc == null) return false;
        try {
            int bash = svc.statPath(ShizukuShellService.SHIZUKU_BASE + "/rootfs/bin/bash");
            int proot = svc.statPath(ShizukuShellService.SHIZUKU_BASE + "/proot");
            return (bash & 1) != 0 && (proot & 1) != 0;
        } catch (RemoteException e) {
            return false;
        }
    }

    public static boolean isFile(String path) {
        IShizukuShellService svc = ensureService(3000L);
        if (svc == null) return false;
        try {
            return (svc.statPath(path) & 1) != 0;
        } catch (RemoteException e) {
            return false;
        }
    }

    public static Process startContainerProcess(Context ctx, List<String> inner,
                                                String tag, boolean withStdin) throws IOException {
        IShizukuShellService svc = requireService();
        File base = new File(ShizukuShellService.SHIZUKU_BASE);
        Prefs prefs = Prefs.of(ctx);
        String sd = prefs.getSdPath();
        List<String> argv = ProotRunner.buildProotCommandForDir(base, sd, inner);
        ProcessBuilder dummy = new ProcessBuilder();
        dummy.environment().clear();
        dummy.environment().put("PATH", "/system/bin:/system/xbin");
        dummy.environment().put("ANDROID_ROOT", System.getenv("ANDROID_ROOT") != null ? System.getenv("ANDROID_ROOT") : "/system");
        dummy.environment().put("ANDROID_DATA", System.getenv("ANDROID_DATA") != null ? System.getenv("ANDROID_DATA") : "/data");
        ProotRunner.applyEnvForDir(base, dummy);
        String[] envPairs = toEnvPairs(dummy.environment());

        ParcelFileDescriptor[] outPipe = ParcelFileDescriptor.createPipe();
        ParcelFileDescriptor[] inPipe = withStdin ? ParcelFileDescriptor.createPipe() : null;
        try {
            int procId = svc.startProcess(
                    argv.toArray(new String[0]),
                    envPairs,
                    ShizukuShellService.SHIZUKU_BASE,
                    inPipe != null ? inPipe[0] : null,
                    outPipe[1],
                    tag);
            if (procId <= 0) {
                closeQuietly(outPipe[0]);
                if (inPipe != null) closeQuietly(inPipe[1]);
                throw new IOException("Shizuku 启动容器进程失败");
            }
            return new ShizukuProcess(svc, procId, outPipe[0], inPipe != null ? inPipe[1] : null);
        } catch (RemoteException e) {
            closeQuietly(outPipe[0]);
            if (inPipe != null) closeQuietly(inPipe[1]);
            throw new IOException("Shizuku IPC 失败: " + e.getMessage(), e);
        } finally {
            closeQuietly(outPipe[1]);
            if (inPipe != null) closeQuietly(inPipe[0]);
        }
    }

    public static Process execToLog(Context ctx, List<String> inner,
                                    File logFile, String tag) throws IOException {
        Process p = startContainerProcess(ctx, inner, tag, false);
        if (logFile != null) {
            Thread pump = new Thread(() -> pumpStreamToFile(p.getInputStream(), logFile),
                    "shizuku-log-" + (tag == null ? "proc" : tag));
            pump.setDaemon(true);
            pump.start();
        }
        return p;
    }

    public static void killByTag(String tag) {
        if (tag == null || tag.isEmpty()) return;
        IShizukuShellService svc = ensureService(3000L);
        if (svc == null) return;
        try {
            svc.killByTag(tag);
        } catch (RemoteException ignored) {
        }
    }

    public static void killStale(String filterSubstring) {
        IShizukuShellService svc = ensureService(3000L);
        if (svc == null) return;
        try {
            svc.killStaleProcesses(ShizukuShellService.SHIZUKU_BASE + "/rootfs", filterSubstring);
        } catch (RemoteException ignored) {
        }
    }

    public static String[] listDir(String path) throws IOException {
        try {
            String[] rows = requireService().listDir(path);
            return rows == null ? new String[0] : rows;
        } catch (RemoteException e) {
            throw new IOException("listDir 失败: " + e.getMessage(), e);
        }
    }

    public static int statPath(String path) throws IOException {
        try {
            return requireService().statPath(path);
        } catch (RemoteException e) {
            throw new IOException("statPath 失败: " + e.getMessage(), e);
        }
    }

    public static boolean mkdirs(String path, int mode) throws IOException {
        try {
            return requireService().mkdirs(path, mode);
        } catch (RemoteException e) {
            throw new IOException("mkdirs 失败: " + e.getMessage(), e);
        }
    }

    public static boolean deletePath(String path) {
        IShizukuShellService svc = ensureService(5000L);
        if (svc == null) return false;
        try {
            return svc.deletePath(path);
        } catch (RemoteException e) {
            return false;
        }
    }

    public static byte[] readFileBytes(String path, int maxBytes) throws IOException {
        try {
            return requireService().readFileBytes(path, maxBytes);
        } catch (RemoteException e) {
            throw new IOException("readFileBytes 失败: " + e.getMessage(), e);
        }
    }

    public static boolean writeFileBytes(String path, byte[] data, int mode) throws IOException {
        try {
            return requireService().writeFileBytes(path, data, mode);
        } catch (RemoteException e) {
            throw new IOException("writeFileBytes 失败: " + e.getMessage(), e);
        }
    }

    public static boolean copyFromUri(Context ctx, Uri uri, String destPath, int mode) throws IOException {
        IShizukuShellService svc = requireService();
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        final IOException[] copyErr = {null};
        Thread writer = new Thread(() -> {
            byte[] buf = new byte[32 * 1024];
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                if (in == null) {
                    copyErr[0] = new IOException("无法读取所选文件");
                    return;
                }
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } catch (IOException e) {
                copyErr[0] = e;
            }
        }, "shizuku-import");
        writer.setDaemon(true);
        writer.start();
        try {
            boolean ok = svc.copyFromFd(pipe[0], destPath, mode);
            writer.join(30_000L);
            if (copyErr[0] != null) throw copyErr[0];
            return ok;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("导入被中断", e);
        } catch (RemoteException e) {
            throw new IOException("copyFromFd 失败: " + e.getMessage(), e);
        } finally {
            closeQuietly(pipe[0]);
        }
    }

    public static void copyToFile(String srcPath, File dest) throws IOException {
        IShizukuShellService svc = requireService();
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        final IOException[] ioErr = {null};
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[32 * 1024];
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pipe[0]);
                 OutputStream out = new FileOutputStream(dest)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            } catch (IOException e) {
                ioErr[0] = e;
            }
        }, "shizuku-export");
        reader.setDaemon(true);
        reader.start();
        boolean ok;
        try {
            ok = svc.copyToFd(srcPath, pipe[1]);
        } catch (RemoteException e) {
            throw new IOException("copyToFd 失败: " + e.getMessage(), e);
        } finally {
            closeQuietly(pipe[1]);
        }
        try {
            reader.join(30_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("导出被中断", e);
        }
        if (ioErr[0] != null) throw ioErr[0];
        if (!ok) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            throw new IOException("无法读取容器文件: " + srcPath);
        }
    }

    public static boolean runInstall(Context ctx, BootstrapInstaller.InstallConfig cfg,
                                     BootstrapInstaller.Listener listener) {
        IShizukuShellService svc;
        try {
            svc = requireService();
        } catch (IOException e) {
            listener.onLog("安装失败: " + e.getMessage());
            listener.onDone(false, e.getMessage());
            return false;
        }
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            listener.onDone(false, e.getMessage());
            return false;
        }
        final boolean[] doneSeen = {false};
        final boolean[] doneOk = {false};
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new ParcelFileDescriptor.AutoCloseInputStream(pipe[0]),
                            StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("S\t")) {
                        int tab2 = line.indexOf('\t', 2);
                        int pct = parsePercent(tab2 < 0 ? line.substring(2) : line.substring(2, tab2));
                        String stage = tab2 < 0 ? null : line.substring(tab2 + 1);
                        listener.onStage(stage, pct);
                    } else if (line.startsWith("L\t")) {
                        listener.onLog(line.substring(2));
                    } else if (line.startsWith("D\t")) {
                        doneSeen[0] = true;
                        boolean ok = line.startsWith("D\t1");
                        doneOk[0] = ok;
                        String err = ok ? null : (line.length() > 4 ? line.substring(4) : "安装失败");
                        listener.onDone(ok, err);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "shizuku-install-events");
        reader.setDaemon(true);
        reader.start();

        boolean rpcOk = false;
        String rpcErr = null;
        try {
            rpcOk = svc.runInstall(cfg.rootfsUrl, cfg.nodeMirror, cfg.npmRegistry,
                    cfg.sdPath == null ? "" : cfg.sdPath, pipe[1]);
        } catch (RemoteException e) {
            rpcErr = e.getMessage();
        } finally {
            closeQuietly(pipe[1]);
        }
        try {
            reader.join(5000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!doneSeen[0]) {
            listener.onDone(rpcOk, rpcOk ? null : (rpcErr != null ? rpcErr : "Shizuku 安装通道异常中断"));
            return rpcOk;
        }
        return doneOk[0];
    }

    public static void cancelInstall() {
        IShizukuShellService svc = ensureService(2000L);
        if (svc == null) return;
        try {
            svc.cancelInstall();
        } catch (RemoteException ignored) {
        }
    }

    public static boolean needsNodePtyFix() {
        IShizukuShellService svc = ensureService(3000L);
        if (svc == null) return false;
        try {
            return svc.needsNodePtyFix();
        } catch (RemoteException e) {
            return false;
        }
    }

    public static boolean fixNodePty(Context ctx, File logFile) {
        IShizukuShellService svc = ensureService(5000L);
        if (svc == null) return false;
        Prefs prefs = Prefs.of(ctx);
        return callWithLogPipe(logFile, pipeWrite ->
                svc.fixNodePty(prefs.getNodeMirror(), prefs.getSdPath() == null ? "" : prefs.getSdPath(), pipeWrite));
    }

    public static boolean ensureRuntimeAndOverlay(Context ctx, boolean allowAlign, File logFile) {
        IShizukuShellService svc = ensureService(5000L);
        if (svc == null) return false;
        Prefs prefs = Prefs.of(ctx);
        String sd = prefs.getSdPath() == null ? "" : prefs.getSdPath();
        return callWithLogPipe(logFile, pipeWrite ->
                svc.ensureRuntimeAndOverlay(prefs.getNodeMirror(), prefs.getNpmRegistry(),
                        sd, allowAlign, pipeWrite));
    }

    public static boolean ensureSshServerInstalled(Context ctx, File logFile) {
        IShizukuShellService svc = ensureService(5000L);
        if (svc == null) return false;
        String sd = Prefs.of(ctx).getSdPath();
        return callWithLogPipe(logFile, pipeWrite ->
                svc.ensureSshServerInstalled(sd == null ? "" : sd, pipeWrite));
    }

    private interface PipeRpc {
        boolean invoke(ParcelFileDescriptor writePipe) throws RemoteException;
    }

    private static boolean callWithLogPipe(File logFile, PipeRpc rpc) {
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            return false;
        }
        Thread pump = new Thread(() -> pumpStreamToFile(
                new ParcelFileDescriptor.AutoCloseInputStream(pipe[0]), logFile),
                "shizuku-pipe-log");
        pump.setDaemon(true);
        pump.start();
        try {
            return rpc.invoke(pipe[1]);
        } catch (RemoteException e) {
            return false;
        } finally {
            closeQuietly(pipe[1]);
            try {
                pump.join(5000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void pumpStreamToFile(InputStream in, File logFile) {
        byte[] buf = new byte[4096];
        try (InputStream src = in;
             OutputStream out = logFile != null ? new FileOutputStream(logFile, true) : null) {
            int n;
            while ((n = src.read(buf)) != -1) {
                if (out != null) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static String[] toEnvPairs(Map<String, String> env) {
        String[] pairs = new String[env.size()];
        int i = 0;
        for (Map.Entry<String, String> e : env.entrySet()) {
            pairs[i++] = e.getKey() + "=" + e.getValue();
        }
        return pairs;
    }

    private static int parsePercent(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (IOException ignored) {
            }
        }
    }
}
