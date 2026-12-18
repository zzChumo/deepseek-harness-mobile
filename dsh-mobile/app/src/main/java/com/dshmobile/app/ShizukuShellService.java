package com.dshmobile.app;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 运行于 Shizuku UserService 进程（{@code u:r:shell:s0}，UID 2000 或 UID 0）的服务端实现。
 *
 * <p>在 targetSdk 36 下，{@code untrusted_app} 无法对应用私有目录执行 {@code execve} / {@code PROT_EXEC}；
 * 本服务依托 Shizuku 将容器与 proot 运行时托管至 {@value #SHIZUKU_ROOT}（{@code shell} 域可执行），
 * 并严格将文件操作限制在 {@value #SHIZUKU_ROOT} 沙箱路径内。
 *
 * <p>注意：{@link #appContext} 仅来自 {@code createPackageContextAsUser}，只能用于读取 APK 内的
 * {@code AssetManager}（覆盖层资产），严禁访问 {@code getFilesDir()}、{@code getCacheDir()} 或 {@link Prefs}。
 */
public class ShizukuShellService extends IShizukuShellService.Stub {

    public static final String SHIZUKU_ROOT = "/data/local/tmp/dsh-mobile";
    public static final String SHIZUKU_BASE = SHIZUKU_ROOT + "/bootstrap";
    private static final int MAX_READ_BYTES = 512 * 1024;
    private static final int IO_BUF = 32 * 1024;

    private static final class ManagedProc {
        final int id;
        final String tag;
        final Process process;
        final Thread stdoutPump;
        final Thread stdinPump;

        ManagedProc(int id, String tag, Process process, Thread stdoutPump, Thread stdinPump) {
            this.id = id;
            this.tag = tag;
            this.process = process;
            this.stdoutPump = stdoutPump;
            this.stdinPump = stdinPump;
        }
    }

    private final Context appContext;
    private final AtomicInteger nextProcId = new AtomicInteger(1);
    private final ConcurrentHashMap<Integer, ManagedProc> procs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> tagToId = new ConcurrentHashMap<>();
    private final Object installLock = new Object();
    private volatile BootstrapInstaller activeInstaller;

    public ShizukuShellService(Context context) {
        this.appContext = context;
    }

    public ShizukuShellService() {
        this.appContext = null;
    }

    private File baseDir() {
        ensureRootLayout();
        return new File(SHIZUKU_BASE);
    }

    private synchronized void ensureRootLayout() {
        File root = new File(SHIZUKU_ROOT);
        if (!root.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            root.mkdirs();
        }
        BootstrapInstaller.chmodPath(root, 0700);
        File base = new File(SHIZUKU_BASE);
        if (!base.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            base.mkdirs();
        }
        BootstrapInstaller.chmodPath(base, 0755);
    }

    /** 将请求路径限制在 {@value #SHIZUKU_ROOT} 沙箱目录树内，防止目录穿越与符号链接逃逸。 */
    private File resolveJailed(String rawPath, boolean followLeaf) {
        if (rawPath == null || rawPath.isEmpty() || rawPath.indexOf('\0') >= 0) return null;
        ensureRootLayout();
        String jailPrefix = SHIZUKU_ROOT;
        String canonicalJail;
        try {
            canonicalJail = new File(jailPrefix).getCanonicalPath();
        } catch (IOException e) {
            return null;
        }
        Path normalized = Paths.get(rawPath).normalize();
        String normStr = normalized.toString();
        if (!normStr.equals(jailPrefix) && !normStr.startsWith(jailPrefix + "/")) {
            return null;
        }
        File target = normalized.toFile();
        try {
            if (followLeaf) {
                String c = target.getCanonicalPath();
                if (!c.equals(canonicalJail) && !c.startsWith(canonicalJail + "/")) return null;
                return target;
            }
            if (normStr.equals(jailPrefix)) return target;
            File cur = target.getParentFile();
            while (cur != null) {
                String curStr = cur.getAbsolutePath();
                if (curStr.equals(jailPrefix) || curStr.equals(canonicalJail)) break;
                if (cur.exists() || Files.isSymbolicLink(cur.toPath())) {
                    String cp = cur.getCanonicalPath();
                    if (!cp.equals(canonicalJail) && !cp.startsWith(canonicalJail + "/")) return null;
                    break;
                }
                cur = cur.getParentFile();
            }
            return target;
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public int getUid() {
        return android.os.Process.myUid();
    }

    @Override
    public void destroy() {
        for (Integer id : new ArrayList<>(procs.keySet())) {
            destroyProcess(id, true);
        }
        killStaleProcesses(SHIZUKU_BASE + "/rootfs", null);
        System.exit(0);
    }

    @Override
    public int startProcess(String[] argv, String[] envPairs, String cwd,
                            ParcelFileDescriptor stdinRead, ParcelFileDescriptor stdoutWrite,
                            String tag) throws RemoteException {
        if (argv == null || argv.length == 0 || stdoutWrite == null) {
            closeQuietly(stdinRead);
            closeQuietly(stdoutWrite);
            return -1;
        }
        ensureRootLayout();
        ProcessBuilder pb = new ProcessBuilder(Arrays.asList(argv));
        if (cwd != null && !cwd.isEmpty()) {
            File wd = resolveJailed(cwd, true);
            if (wd != null && wd.isDirectory()) pb.directory(wd);
        }
        if (envPairs != null) {
            Map<String, String> env = pb.environment();
            for (String pair : envPairs) {
                if (pair == null) continue;
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    env.put(pair.substring(0, eq), pair.substring(eq + 1));
                }
            }
        }
        pb.redirectErrorStream(true);
        try {
            Process p = pb.start();
            int id = nextProcId.getAndIncrement();
            Thread outThread = new Thread(() -> pumpOutput(p, stdoutWrite, id),
                    "shizuku-out-" + id);
            outThread.setDaemon(true);
            outThread.start();

            Thread inThread = null;
            if (stdinRead != null) {
                inThread = new Thread(() -> pumpInput(stdinRead, p), "shizuku-in-" + id);
                inThread.setDaemon(true);
                inThread.start();
            } else {
                try {
                    p.getOutputStream().close();
                } catch (IOException ignored) {
                }
            }
            ManagedProc mp = new ManagedProc(id, tag, p, outThread, inThread);
            procs.put(id, mp);
            if (tag != null && !tag.isEmpty()) {
                Integer oldId = tagToId.put(tag, id);
                if (oldId != null && !oldId.equals(id)) {
                    destroyProcess(oldId, false);
                }
            }
            return id;
        } catch (IOException e) {
            closeQuietly(stdinRead);
            closeQuietly(stdoutWrite);
            throw new RemoteException("startProcess failed: " + e.getMessage());
        }
    }

    private void pumpOutput(Process p, ParcelFileDescriptor stdoutWrite, int procId) {
        byte[] buf = new byte[8192];
        try (InputStream in = p.getInputStream();
             OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(stdoutWrite)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            closeQuietly(stdoutWrite);
            try {
                p.waitFor(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!p.isAlive()) {
                ManagedProc mp = procs.get(procId);
                if (mp != null && mp.tag != null) {
                    tagToId.remove(mp.tag, procId);
                }
            }
        }
    }

    private static void pumpInput(ParcelFileDescriptor stdinRead, Process p) {
        byte[] buf = new byte[4096];
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(stdinRead);
             OutputStream out = p.getOutputStream()) {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            closeQuietly(stdinRead);
        }
    }

    @Override
    public int waitForProcess(int procId, long timeoutMs) {
        ManagedProc mp = procs.get(procId);
        if (mp == null) return -1;
        Process p = mp.process;
        try {
            if (timeoutMs <= 0) {
                if (p.isAlive()) return Integer.MIN_VALUE;
                int code = p.exitValue();
                cleanupExited(procId, mp);
                return code;
            }
            boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) return Integer.MIN_VALUE;
            int code = p.exitValue();
            cleanupExited(procId, mp);
            return code;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Integer.MIN_VALUE;
        }
    }

    private void cleanupExited(int procId, ManagedProc mp) {
        try {
            mp.stdoutPump.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        procs.remove(procId, mp);
        if (mp.tag != null) tagToId.remove(mp.tag, procId);
    }

    @Override
    public boolean isProcessAlive(int procId) {
        ManagedProc mp = procs.get(procId);
        return mp != null && mp.process.isAlive();
    }

    @Override
    public void destroyProcess(int procId, boolean force) {
        ManagedProc mp = procs.remove(procId);
        if (mp == null) return;
        if (mp.tag != null) tagToId.remove(mp.tag, procId);
        Process p = mp.process;
        int pid = readNativePid(p);
        if (pid > 0 && !force) {
            // Termux proot 忽略 SIGTERM，但收到 SIGQUIT 时会清理全部 tracee 后退出
            try {
                Os.kill(pid, OsConstants.SIGQUIT);
            } catch (Exception ignored) {
            }
            try {
                if (p.waitFor(2500L, TimeUnit.MILLISECONDS)) return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (pid > 0) {
            try {
                Os.kill(pid, OsConstants.SIGKILL);
            } catch (Exception ignored) {
            }
        }
        p.destroyForcibly();
    }

    @Override
    public void killByTag(String tag) {
        if (tag == null || tag.isEmpty()) return;
        Integer id = tagToId.remove(tag);
        if (id != null) {
            destroyProcess(id, false);
        }
        String filter = null;
        if ("dsh-web".equals(tag)) filter = "dsh";
        else if ("dsh-sshd".equals(tag)) filter = "sshd";
        else if ("dsh-term".equals(tag)) filter = "/bin/bash";
        if (filter != null) {
            killStaleProcesses(SHIZUKU_BASE + "/rootfs", filter);
        }
    }

    @Override
    public void killStaleProcesses(String rootfsPath, String filterSubstring) {
        if (rootfsPath == null || rootfsPath.isEmpty()) return;
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int myUid = android.os.Process.myUid();
        int myPid = android.os.Process.myPid();
        byte[] buf = new byte[4096];
        List<Integer> matched = new ArrayList<>();
        for (File entry : entries) {
            int pid;
            try {
                pid = Integer.parseInt(entry.getName());
            } catch (NumberFormatException e) {
                continue;
            }
            if (pid == myPid) continue;
            try {
                if (Os.stat(entry.getAbsolutePath()).st_uid != myUid) continue;
                String cmd = readProcCmdline(new File(entry, "cmdline"), buf);
                if (cmd == null || !cmd.contains(rootfsPath)) continue;
                if (filterSubstring != null && !filterSubstring.isEmpty() && !cmd.contains(filterSubstring)) {
                    continue;
                }
                matched.add(pid);
            } catch (Exception ignored) {
            }
        }
        if (matched.isEmpty()) return;
        for (int pid : matched) {
            try {
                Os.kill(pid, OsConstants.SIGQUIT);
            } catch (Exception ignored) {
            }
        }
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (int pid : matched) {
            try {
                Os.kill(pid, OsConstants.SIGKILL);
            } catch (Exception ignored) {
            }
        }
    }

    private static String readProcCmdline(File f, byte[] buf) {
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream(256)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() >= 16_384) break;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8).replace('\0', ' ');
        } catch (IOException e) {
            return null;
        }
    }

    private static int readNativePid(Process p) {
        Class<?> cls = p.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField("pid");
                f.setAccessible(true);
                return f.getInt(p);
            } catch (NoSuchFieldException e) {
                cls = cls.getSuperclass();
            } catch (Exception e) {
                return -1;
            }
        }
        return -1;
    }

    @Override
    public int statPath(String path) {
        File f = resolveJailed(path, false);
        if (f == null) return 0;
        Path p = f.toPath();
        if (Files.isSymbolicLink(p)) {
            int mask = 4;
            if (f.isDirectory()) mask |= 2;
            else if (f.isFile()) mask |= 1;
            return mask;
        }
        if (f.isDirectory()) return 2;
        if (f.isFile()) return 1;
        return 0;
    }

    @Override
    public String[] listDir(String path) {
        File dir = resolveJailed(path, true);
        if (dir == null || !dir.isDirectory()) return new String[0];
        File[] kids = dir.listFiles();
        if (kids == null || kids.length == 0) return new String[0];
        List<String> rows = new ArrayList<>(kids.length);
        for (File k : kids) {
            if (k.isDirectory()) {
                rows.add("D\t" + k.getName());
            } else {
                rows.add("F\t" + k.length() + "\t" + k.getName());
            }
        }
        return rows.toArray(new String[0]);
    }

    @Override
    public boolean mkdirs(String path, int mode) {
        File dir = resolveJailed(path, false);
        if (dir == null) return false;
        BootstrapInstaller.mkdirsWithMode(dir, new File(SHIZUKU_ROOT), mode > 0 ? mode : 0755);
        return dir.isDirectory();
    }

    @Override
    public boolean deletePath(String path) {
        File target = resolveJailed(path, false);
        if (target == null) return false;
        if (target.getAbsolutePath().equals(SHIZUKU_ROOT)) return false;
        BootstrapInstaller.deleteRecursively(target);
        return !target.exists() && !Files.isSymbolicLink(target.toPath());
    }

    @Override
    public byte[] readFileBytes(String path, int maxBytes) {
        File f = resolveJailed(path, true);
        if (f == null || !f.isFile()) return null;
        int limit = Math.min(Math.max(1, maxBytes), MAX_READ_BYTES);
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while (total < limit && (n = in.read(buf, 0, Math.min(buf.length, limit - total))) != -1) {
                out.write(buf, 0, n);
                total += n;
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public boolean writeFileBytes(String path, byte[] data, int mode) {
        if (data == null) return false;
        File f = resolveJailed(path, false);
        if (f == null) return false;
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            BootstrapInstaller.mkdirsWithMode(parent, new File(SHIZUKU_ROOT), 0755);
        }
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(data);
        } catch (IOException e) {
            return false;
        }
        BootstrapInstaller.chmodPath(f, mode > 0 ? mode : 0644);
        return true;
    }

    @Override
    public boolean copyFromFd(ParcelFileDescriptor srcFd, String destPath, int mode) {
        if (srcFd == null) return false;
        File dest = resolveJailed(destPath, false);
        if (dest == null) {
            closeQuietly(srcFd);
            return false;
        }
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            BootstrapInstaller.mkdirsWithMode(parent, new File(SHIZUKU_ROOT), 0755);
        }
        byte[] buf = new byte[IO_BUF];
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(srcFd);
             OutputStream out = new FileOutputStream(dest)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            return false;
        }
        BootstrapInstaller.chmodPath(dest, mode > 0 ? mode : 0644);
        return true;
    }

    @Override
    public boolean copyToFd(String srcPath, ParcelFileDescriptor dstFd) {
        if (dstFd == null) return false;
        File src = resolveJailed(srcPath, true);
        if (src == null || !src.isFile()) {
            closeQuietly(dstFd);
            return false;
        }
        byte[] buf = new byte[IO_BUF];
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(dstFd)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public boolean runInstall(String rootfsUrl, String nodeMirror, String npmRegistry,
                              String sdPath, ParcelFileDescriptor eventPipe) {
        if (appContext == null || eventPipe == null) {
            closeQuietly(eventPipe);
            return false;
        }
        synchronized (installLock) {
            File base = baseDir();
            BootstrapInstaller.InstallConfig cfg =
                    new BootstrapInstaller.InstallConfig(rootfsUrl, nodeMirror, npmRegistry, sdPath);
            final boolean[] ok = {false};
            try (PrintWriter pw = new PrintWriter(
                    new BufferedOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(eventPipe)),
                    false, StandardCharsets.UTF_8)) {
                BootstrapInstaller.Listener listener = new BootstrapInstaller.Listener() {
                    @Override
                    public synchronized void onStage(String stage, int percent) {
                        if (stage == null) {
                            pw.println("S\t" + percent);
                        } else {
                            pw.println("S\t" + percent + "\t" + sanitizeLine(stage));
                        }
                        pw.flush();
                    }

                    @Override
                    public synchronized void onLog(String line) {
                        pw.println("L\t" + sanitizeLine(line));
                        pw.flush();
                    }

                    @Override
                    public synchronized void onDone(boolean success, String error) {
                        ok[0] = success;
                        if (success) {
                            pw.println("D\t1");
                        } else {
                            pw.println("D\t0\t" + sanitizeLine(error));
                        }
                        pw.flush();
                    }
                };
                BootstrapInstaller installer =
                        new BootstrapInstaller(appContext, base, cfg, true, listener);
                activeInstaller = installer;
                installer.run();
                return ok[0];
            } catch (Exception e) {
                return false;
            } finally {
                activeInstaller = null;
                closeQuietly(eventPipe);
            }
        }
    }

    @Override
    public void cancelInstall() {
        BootstrapInstaller cur = activeInstaller;
        if (cur != null) cur.cancel();
    }

    @Override
    public boolean needsNodePtyFix() {
        return NodePtyFixer.needsFix(new File(baseDir(), "rootfs"));
    }

    @Override
    public boolean fixNodePty(String nodeMirror, String sdPath, ParcelFileDescriptor logPipe) {
        File base = baseDir();
        return runWithTailedLog(base, logPipe, tmpLog -> NodePtyFixer.fixForDir(base, nodeMirror, sdPath, tmpLog));
    }

    @Override
    public boolean ensureRuntimeAndOverlay(String nodeMirror, String npmRegistry, String sdPath,
                                           boolean allowAlign, ParcelFileDescriptor logPipe) {
        if (appContext == null) {
            closeQuietly(logPipe);
            return false;
        }
        File base = baseDir();
        return runWithTailedLog(base, logPipe, tmpLog -> {
            try {
                BootstrapInstaller.InstallConfig cfg = new BootstrapInstaller.InstallConfig(
                        Prefs.DEFAULT_ROOTFS_URL, nodeMirror, npmRegistry, sdPath);
                if (!BootstrapInstaller.ensureNode24ForDir(appContext, base, cfg, tmpLog)) {
                    return false;
                }
                File cacheDir = new File(base, "cache/harness-overlay");
                File overlayDir = HarnessOverlayAssets.extract(appContext, cacheDir);
                File rootfs = new File(base, "rootfs");
                String targetVersion = HarnessOverlay.targetVersion(overlayDir);
                if (allowAlign && targetVersion != null
                        && !targetVersion.equals(HarnessOverlay.installedHarnessVersion(rootfs))) {
                    BootstrapInstaller.alignHarnessVersionForDir(
                            appContext, base, cfg, targetVersion, tmpLog);
                }
                if (HarnessOverlay.needsApply(rootfs, overlayDir)) {
                    String summary = HarnessOverlay.apply(rootfs, overlayDir);
                    BootstrapInstaller.appendLogLine(tmpLog, "[harness-overlay] " + summary);
                }
                return true;
            } catch (Exception e) {
                BootstrapInstaller.appendLogLine(tmpLog,
                        "[harness-overlay] 覆盖层同步失败，保留上游包：" + e);
                return false;
            }
        });
    }

    @Override
    public boolean ensureSshServerInstalled(String sdPath, ParcelFileDescriptor logPipe) {
        if (appContext == null) {
            closeQuietly(logPipe);
            return false;
        }
        File base = baseDir();
        BootstrapInstaller.InstallConfig cfg = new BootstrapInstaller.InstallConfig(
                Prefs.DEFAULT_ROOTFS_URL, Prefs.DEFAULT_NODE_MIRROR, Prefs.DEFAULT_NPM_REGISTRY, sdPath);
        return runWithTailedLog(base, logPipe, tmpLog -> {
            BootstrapInstaller.ensureSshServerInstalledForDir(appContext, base, cfg, tmpLog);
            return new File(base, "rootfs/usr/sbin/sshd").isFile();
        });
    }

    private interface TempLogTask {
        boolean run(File tempLogFile);
    }

    /** 将 {@code tempLogFile} 的增量写入实时转发至 {@code logPipe}，结束后清理临时文件并关闭管道。 */
    private boolean runWithTailedLog(File base, ParcelFileDescriptor logPipe, TempLogTask task) {
        File tmpDir = new File(base, "tmp");
        BootstrapInstaller.mkdirsWithMode(tmpDir, new File(SHIZUKU_ROOT), 01777);
        File tempLog;
        try {
            tempLog = File.createTempFile("shizuku-task-", ".log", tmpDir);
        } catch (IOException e) {
            closeQuietly(logPipe);
            return false;
        }
        AtomicBoolean finished = new AtomicBoolean(false);
        Thread tailer = null;
        if (logPipe != null) {
            tailer = new Thread(() -> tailFileToPipe(tempLog, logPipe, finished), "shizuku-log-tail");
            tailer.setDaemon(true);
            tailer.start();
        }
        try {
            return task.run(tempLog);
        } finally {
            finished.set(true);
            if (tailer != null) {
                try {
                    tailer.join(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            closeQuietly(logPipe);
            //noinspection ResultOfMethodCallIgnored
            tempLog.delete();
        }
    }

    private static void tailFileToPipe(File src, ParcelFileDescriptor pipe, AtomicBoolean finished) {
        long offset = 0;
        byte[] buf = new byte[8192];
        try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe)) {
            while (true) {
                boolean done = finished.get();
                long len = src.length();
                if (len > offset) {
                    try (FileInputStream in = new FileInputStream(src)) {
                        long skipped = 0;
                        while (skipped < offset) {
                            long s = in.skip(offset - skipped);
                            if (s <= 0) break;
                            skipped += s;
                        }
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                            offset += n;
                        }
                        out.flush();
                    }
                }
                if (done && src.length() <= offset) break;
                try {
                    Thread.sleep(80);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static String sanitizeLine(String s) {
        if (s == null) return "";
        return s.replace('\r', ' ').replace('\n', ' ');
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
