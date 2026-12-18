package com.dshmobile.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 启动期 root 与 chroot 能力探测（优先适配 KernelSU）。
 *
 * <p>检测顺序：
 * <ol>
 *   <li>{@code su -M -c}（KernelSU / APatch / Magisk 全局 mount namespace）</li>
 *   <li>{@code su -c}（通用 su）</li>
 *   <li>{@code sudo -n sh -c}（无密码非交互 sudo）</li>
 * </ol>
 *
 * <p>KernelSU 通过内核 hook 拦截 {@code su}，未授权或挂载隐藏时 {@code File.exists()}
 * 不可靠，因此直接以有界超时执行探测脚本验证 {@code id -u == 0} 与 {@code chroot}
 * 可用性；若无可用 root 或不支持 chroot，自动回退到 proot。
 */
public final class RootDetector {

    public enum Backend {
        CHROOT,
        SHIZUKU_PROOT,
        PROOT
    }

    public enum Provider {
        NONE,
        KERNELSU,
        SU,
        SUDO,
        SHIZUKU
    }

    public static final class RootEnv {
        public final Backend backend;
        public final Provider provider;
        /** 可执行的提权命令名或路径（如 su / /system/bin/su / sudo）；proot 时为 null。 */
        public final String rootBin;
        /** 是否支持 su -M（mount-master，KernelSU / Magisk / APatch 推荐）。 */
        public final boolean mountMaster;
        /** 优先选中的 busybox 路径（KernelSU 默认 /data/adb/ksu/bin/busybox）；无则为 null。 */
        public final String busyboxPath;
        /** 是否支持 unshare -m 创建进程私有 mount namespace。 */
        public final boolean hasUnshare;
        /**
         * 隔离挂载传播参数（如 {@code "bb:--make-rslave"} / {@code "sys:-o_rslave"}），
         * 确保容器内 bind mount 绝不泄漏回宿主命名空间。
         */
        public final String rslaveSpec;
        /** 检测到的 su 版本信息（如 KernelSU 版本串），可能为空。 */
        public final String versionInfo;
        /** Shizuku 服务端 UID（2000 shell 或 0 root）；非 Shizuku 模式为 -1。 */
        public final int shizukuUid;

        RootEnv(Backend backend, Provider provider, String rootBin, boolean mountMaster,
                String busyboxPath, boolean hasUnshare, String rslaveSpec, String versionInfo,
                int shizukuUid) {
            this.backend = backend;
            this.provider = provider;
            this.rootBin = rootBin;
            this.mountMaster = mountMaster;
            this.busyboxPath = busyboxPath;
            this.hasUnshare = hasUnshare;
            this.rslaveSpec = rslaveSpec;
            this.versionInfo = versionInfo == null ? "" : versionInfo;
            this.shizukuUid = shizukuUid;
        }

        public boolean isChroot() {
            return backend == Backend.CHROOT;
        }

        public boolean isShizukuProot() {
            return backend == Backend.SHIZUKU_PROOT;
        }

        public String summary() {
            if (isShizukuProot()) {
                return "proot（Shizuku · " + (shizukuUid == 0 ? "root" : "shell") + "）";
            }
            if (!isChroot()) {
                return ShizukuBridge.needsPermission()
                        ? "proot（Shizuku 未授权，点击请求授权）"
                        : "proot（未检测到可用 root / Shizuku，回退模式）";
            }
            String p;
            switch (provider) {
                case KERNELSU:
                    p = versionInfo.isEmpty() ? "KernelSU" : "KernelSU · " + versionInfo;
                    break;
                case SUDO:
                    p = "sudo";
                    break;
                default:
                    p = versionInfo.isEmpty() ? "su" : "su · " + versionInfo;
                    break;
            }
            String ns = hasUnshare ? "独立 mount ns" : "共享 mount ns";
            return "chroot（" + p + "，" + ns + "）";
        }

        public String shortLabel() {
            if (isChroot()) {
                return provider == Provider.KERNELSU ? "chroot · KernelSU" : "chroot";
            }
            if (isShizukuProot()) return "proot · Shizuku";
            return "proot";
        }
    }

    private static final long PROBE_TIMEOUT_MS = 5000L;

    private static final String[] SU_CANDIDATES = {
            "su",
            "/system/bin/su",
            "/data/adb/ksu/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/data/adb/ap/bin/su"
    };

    private static final String[] SUDO_CANDIDATES = {
            "sudo",
            "/system/bin/sudo",
            "/usr/bin/sudo",
            "/usr/local/bin/sudo"
    };

    /**
     * 单次 root 往返内完成 uid、KernelSU 特征、busybox、chroot 与 unshare 能力探测，
     * 避免连续多次调 su 触发多余授权日志或耗时。
     */
    static final String PROBE_SCRIPT =
            "export PATH=/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:/sbin:/system/bin:/system/xbin:/vendor/bin:$PATH\n"
                    + "[ \"$(id -u 2>/dev/null)\" = \"0\" ] || exit 1\n"
                    + "echo UID=0\n"
                    + "KSU=0\n"
                    + "if [ -d /data/adb/ksu ] || [ -x /data/adb/ksud ] || [ -x /data/adb/ksu/bin/busybox ]; then KSU=1; fi\n"
                    + "echo KSU=$KSU\n"
                    + "BB=\n"
                    + "for b in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do\n"
                    + "  if [ -x \"$b\" ]; then BB=\"$b\"; break; fi\n"
                    + "done\n"
                    + "echo BB=$BB\n"
                    + "CHROOT_OK=0\n"
                    + "if [ -n \"$BB\" ] && \"$BB\" --list 2>/dev/null | grep -qx chroot; then\n"
                    + "  CHROOT_OK=1\n"
                    + "elif command -v chroot >/dev/null 2>&1; then\n"
                    + "  CHROOT_OK=1\n"
                    + "fi\n"
                    + "echo CHROOT=$CHROOT_OK\n"
                    + "UNSHARE_OK=0\n"
                    + "RSLAVE=\n"
                    + "if [ -n \"$BB\" ] && \"$BB\" unshare -m sh -c '\"$1\" mount --make-rslave /' _ \"$BB\" 2>/dev/null; then\n"
                    + "  UNSHARE_OK=1; RSLAVE=bb:--make-rslave\n"
                    + "elif [ -n \"$BB\" ] && \"$BB\" unshare -m sh -c '\"$1\" mount --make-rprivate /' _ \"$BB\" 2>/dev/null; then\n"
                    + "  UNSHARE_OK=1; RSLAVE=bb:--make-rprivate\n"
                    + "elif command -v unshare >/dev/null 2>&1 && unshare -m sh -c 'mount --make-rslave /' 2>/dev/null; then\n"
                    + "  UNSHARE_OK=1; RSLAVE=sys:--make-rslave\n"
                    + "elif command -v unshare >/dev/null 2>&1 && unshare -m sh -c 'mount -o rslave /' 2>/dev/null; then\n"
                    + "  UNSHARE_OK=1; RSLAVE=sys:-o_rslave\n"
                    + "elif command -v unshare >/dev/null 2>&1 && unshare -m sh -c 'mount --make-rprivate /' 2>/dev/null; then\n"
                    + "  UNSHARE_OK=1; RSLAVE=sys:--make-rprivate\n"
                    + "fi\n"
                    + "echo UNSHARE=$UNSHARE_OK\n"
                    + "echo RSLAVE=$RSLAVE\n";

    private static volatile RootEnv cached;
    private static final Object LOCK = new Object();

    private RootDetector() {
    }

    /** 返回已缓存的探测结果；尚未探测时同步执行一次探测。 */
    public static RootEnv get() {
        RootEnv env = cached;
        if (env != null) return env;
        return detectFresh();
    }

    /** 非阻塞读取当前缓存（可能为 null）。 */
    public static RootEnv getCached() {
        return cached;
    }

    /** 重新探测当前环境并更新缓存（用于启动自检或授权变化后刷新）。 */
    public static RootEnv detectFresh() {
        synchronized (LOCK) {
            RootEnv env = probe();
            cached = env;
            return env;
        }
    }

    private static RootEnv probe() {
        // 1. 优先尝试 su（先试 -M 适配 KernelSU/Magisk/APatch mount-master，再试普通 su -c）
        for (String bin : SU_CANDIDATES) {
            RootEnv env = probeSu(bin, true);
            if (env != null) return env;
            env = probeSu(bin, false);
            if (env != null) return env;
        }
        // 2. 无可用 su 时尝试非交互 sudo
        for (String bin : SUDO_CANDIDATES) {
            RootEnv env = probeSudo(bin);
            if (env != null) return env;
        }
        // 3. 尝试 Shizuku UserService（u:r:shell:s0，绕开 targetSdk >= 29 untrusted_app exec 限制）
        int shizukuUid = ShizukuBridge.probeUid();
        if (shizukuUid >= 0) {
            return new RootEnv(Backend.SHIZUKU_PROOT, Provider.SHIZUKU,
                    null, false, null, false, null, "", shizukuUid);
        }
        return new RootEnv(Backend.PROOT, Provider.NONE, null, false, null, false, null, "", -1);
    }

    private static RootEnv probeSu(String bin, boolean mountMaster) {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin);
        if (mountMaster) cmd.add("-M");
        cmd.add("-c");
        cmd.add(PROBE_SCRIPT);
        String out = runBounded(cmd);
        if (out == null) return null;
        return parseProbeOutput(out, bin, mountMaster, false);
    }

    private static RootEnv probeSudo(String bin) {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin);
        cmd.add("-n");
        cmd.add("sh");
        cmd.add("-c");
        cmd.add(PROBE_SCRIPT);
        String out = runBounded(cmd);
        if (out == null) return null;
        return parseProbeOutput(out, bin, false, true);
    }

    private static RootEnv parseProbeOutput(String out, String bin, boolean mountMaster, boolean isSudo) {
        boolean uid0 = false;
        boolean ksu = false;
        boolean chrootOk = false;
        boolean unshareOk = false;
        String bb = null;
        String rslave = null;

        for (String raw : out.split("\n")) {
            String line = raw.trim();
            if ("UID=0".equals(line)) {
                uid0 = true;
            } else if ("KSU=1".equals(line)) {
                ksu = true;
            } else if ("CHROOT=1".equals(line)) {
                chrootOk = true;
            } else if ("UNSHARE=1".equals(line)) {
                unshareOk = true;
            } else if (line.startsWith("BB=")) {
                String v = line.substring(3).trim();
                if (!v.isEmpty()) bb = v;
            } else if (line.startsWith("RSLAVE=")) {
                String v = line.substring(7).trim();
                if (!v.isEmpty()) rslave = v;
            }
        }
        if (!uid0 || !chrootOk) return null;

        String version = "";
        if (!isSudo) {
            version = readSuVersion(bin);
            String lower = version.toLowerCase(Locale.ROOT);
            if (lower.contains("kernelsu") || lower.contains("ksu")) {
                ksu = true;
            }
        }

        Provider provider = isSudo ? Provider.SUDO : (ksu ? Provider.KERNELSU : Provider.SU);
        return new RootEnv(Backend.CHROOT, provider, bin, mountMaster, bb, unshareOk, rslave, version, -1);
    }

    private static String readSuVersion(String bin) {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin);
        cmd.add("-v");
        String out = runBounded(cmd);
        if (out == null) return "";
        String trimmed = out.trim();
        int nl = trimmed.indexOf('\n');
        return nl >= 0 ? trimmed.substring(0, nl).trim() : trimmed;
    }

    private static String runBounded(List<String> cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            final InputStream in = p.getInputStream();
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try {
                    byte[] chunk = new byte[1024];
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        if (buf.size() < 8192) buf.write(chunk, 0, n);
                    }
                } catch (Exception ignored) {
                }
            }, "dsh-root-probe");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                return null;
            }
            reader.join(500);
            if (p.exitValue() != 0) return null;
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
    }
}
