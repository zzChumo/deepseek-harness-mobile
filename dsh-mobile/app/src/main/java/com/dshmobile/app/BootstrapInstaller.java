package com.dshmobile.app;

import android.content.Context;

import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 首启引导安装：下载 Ubuntu rootfs、proot、Node.js，并在容器内安装 dsh。
 * 所有方法都在调用线程执行，由调用方放到后台线程。
 */
public final class BootstrapInstaller {

    public interface Listener {
        void onStage(String stage, int percent);

        void onLog(String line);

        void onDone(boolean success, String error);
    }

    private static final String TERMUX_POOL =
            "https://mirrors.ustc.edu.cn/termux/apt/termux-main/pool/main/";
    private static final String PROOT_POOL = TERMUX_POOL + "p/proot/";
    private static final String LIBTALLOC_POOL = TERMUX_POOL + "libt/libtalloc/";
    private static final String LIBANDROID_SHMEM_POOL = TERMUX_POOL + "liba/libandroid-shmem/";
    private static final String NODE_SERIES = "latest-v24.x";
    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 60000;
    private static final int IO_BUFFER_SIZE = 32 * 1024;

    static final class InstallConfig {
        final String rootfsUrl;
        final String nodeMirror;
        final String npmRegistry;
        final String sdPath;

        InstallConfig(String rootfsUrl, String nodeMirror, String npmRegistry, String sdPath) {
            this.rootfsUrl = (rootfsUrl == null || rootfsUrl.isEmpty())
                    ? Prefs.DEFAULT_ROOTFS_URL : rootfsUrl;
            this.nodeMirror = (nodeMirror == null || nodeMirror.isEmpty())
                    ? Prefs.DEFAULT_NODE_MIRROR : nodeMirror;
            this.npmRegistry = (npmRegistry == null || npmRegistry.isEmpty())
                    ? Prefs.DEFAULT_NPM_REGISTRY : npmRegistry;
            this.sdPath = (sdPath == null || sdPath.isEmpty()) ? null : sdPath;
        }

        static InstallConfig fromPrefs(Context ctx) {
            Prefs p = Prefs.of(ctx);
            return new InstallConfig(p.getRootfsUrl(), p.getNodeMirror(), p.getNpmRegistry(), p.getSdPath());
        }
    }

    private final Context ctx;
    private final File baseDir;
    private final InstallConfig config;
    private final boolean inShizukuService;
    private final Listener listener;
    private volatile boolean cancelled;
    private volatile boolean delegatedToShizuku;

    public BootstrapInstaller(Context ctx, Listener listener) {
        Context app = ctx.getApplicationContext();
        Context safeCtx = app != null ? app : ctx;
        this.ctx = safeCtx;
        this.baseDir = ProotRunner.baseDir(safeCtx);
        this.config = InstallConfig.fromPrefs(safeCtx);
        this.inShizukuService = false;
        this.listener = listener;
    }

    BootstrapInstaller(Context ctx, File baseDir, InstallConfig config,
                       boolean inShizukuService, Listener listener) {
        this.ctx = ctx;
        this.baseDir = baseDir;
        this.config = config;
        this.inShizukuService = inShizukuService;
        this.listener = listener;
    }

    public void cancel() {
        cancelled = true;
        if (delegatedToShizuku) {
            ShizukuBridge.cancelInstall();
        }
    }

    private void stage(String s, int p) {
        listener.onStage(s, p);
    }

    private void log(String s) {
        listener.onLog(s);
    }

    private void checkCancelled() throws IOException {
        if (cancelled) throw new IOException("已取消");
    }

    /**
     * 展开 assets 里随 APK 携带的 harness 覆盖层，返回展开目录。
     *
     * <p>展开失败时返回一个空目录：覆盖逻辑读到空清单会整体跳过，安装流程继续。
     *
     * @return 展开后的覆盖层目录
     */
    private File extractHarnessOverlay() {
        File destination = inShizukuService
                ? new File(baseDir, "cache/harness-overlay")
                : new File(ctx.getCacheDir(), "harness-overlay");
        try {
            return HarnessOverlayAssets.extract(ctx, destination);
        } catch (Exception e) {
            log("[WARN] 覆盖层展开失败，已跳过：" + e);
            return destination;
        }
    }

    /**
     * 用覆盖层覆盖容器内 npm 装好的同名包。
     *
     * <p>只打日志不抛异常：覆盖失败时容器继续用上游包（行为与不装补丁一致），
     * 不能让一个可选步骤失败掉整个安装。版本不匹配的包会被 HarnessOverlay 跳过。
     *
     * @param rootfs    容器 rootfs 根目录
     * @param overlayDir 已展开的覆盖层目录
     */
    private void applyHarnessOverlay(File rootfs, File overlayDir) {
        try {
            log(HarnessOverlay.apply(rootfs, overlayDir));
        } catch (Exception e) {
            log("[WARN] 覆盖层同步失败，保留上游包：" + e);
        }
    }

    /**
     * 把容器内的 dsh 对齐到指定版本，版本一致时什么都不做。
     *
     * <p>供服务启动时的自愈使用：用户升级 APK 后，已有容器里装的仍是旧版 dsh，
     * 而补丁包只对目标版本做过校验——这里就地把它装成目标版本，随后覆盖逻辑即可
     * 正常生效，无需重装整个容器。需要联网（npm 装包），失败只写日志。
     *
     * @param ctx           上下文
     * @param targetVersion 目标 dsh 版本；为 null 时直接返回 false
     * @param logFile       追加写日志的文件
     * @return 对齐后容器内版本与目标一致时为 true
     */
    public static boolean alignHarnessVersion(Context ctx, String targetVersion, File logFile) {
        return alignHarnessVersionForDir(ctx, ProotRunner.baseDir(ctx),
                InstallConfig.fromPrefs(ctx), targetVersion, false, logFile);
    }

    static boolean alignHarnessVersionForDir(Context ctx, File baseDir, InstallConfig cfg,
                                             String targetVersion, File logFile) {
        return alignHarnessVersionForDir(ctx, baseDir, cfg, targetVersion, true, logFile);
    }

    private static boolean alignHarnessVersionForDir(Context ctx, File baseDir, InstallConfig cfg,
                                                     String targetVersion, boolean inShizukuService,
                                                     File logFile) {
        if (targetVersion == null) return false;
        File rootfs = new File(baseDir, "rootfs");
        if (targetVersion.equals(HarnessOverlay.installedHarnessVersion(rootfs))) return true;
        appendLog(logFile, "[harness] 同步 @deepseek-ai/dsh -> " + targetVersion);
        BootstrapInstaller installer = new BootstrapInstaller(ctx, baseDir, cfg, inShizukuService, new Listener() {
            @Override
            public void onStage(String stage, int percent) {
                appendLog(logFile, "[harness] " + stage);
            }

            @Override
            public void onLog(String line) {
                appendLog(logFile, "[harness] " + line);
            }

            @Override
            public void onDone(boolean success, String error) {
                appendLog(logFile, success ? "[harness] 版本同步完成" : "[harness] 版本同步失败：" + error);
            }
        });
        try {
            // 清理上次中断 npm 安装遗留的临时目录（保留现有 dsh 目录，离线失败时不受影响）
            File scopeDir = new File(rootfs, "opt/node/lib/node_modules/@deepseek-ai");
            File[] stale = scopeDir.listFiles();
            if (stale != null) {
                for (File f : stale) {
                    if (f.getName().startsWith(".dsh-")) {
                        if (inShizukuService) deleteRecursively(f);
                        else ProotRunner.deletePath(ctx, f);
                    }
                }
            }
            installer.runInContainer(Arrays.asList("/opt/node/bin/npm", "config", "set", "registry",
                    cfg.npmRegistry), 0, 0);
            installer.runInContainer(Arrays.asList("/opt/node/bin/npm", "install", "-g",
                    "@deepseek-ai/dsh@" + targetVersion), 0, 0);
            if (!inShizukuService) ProotRunner.fixAppOwnedDirs(ctx);
        } catch (Exception e) {
            appendLog(logFile, "[harness] 版本同步失败，保留现有版本：" + e);
            return false;
        }
        String aligned = HarnessOverlay.installedHarnessVersion(rootfs);
        appendLog(logFile, "[harness] 当前已安装版本：" + aligned);
        return targetVersion.equals(aligned);
    }

    /**
     * 已有容器升级 Node 24；升级会替换 /opt/node，随后由 harness 对齐流程重装 dsh。
     *
     * @return Node 24.22.3+（或 >= 26.13.1）已就绪时为 true；下载或解压失败时返回 false
     */
    public static boolean ensureNode24(Context context, File logFile) {
        return ensureNode24ForDir(context, ProotRunner.baseDir(context),
                InstallConfig.fromPrefs(context), false, logFile);
    }

    static boolean ensureNode24ForDir(Context context, File baseDir, InstallConfig cfg, File logFile) {
        return ensureNode24ForDir(context, baseDir, cfg, true, logFile);
    }

    private static boolean ensureNode24ForDir(Context context, File baseDir, InstallConfig cfg,
                                              boolean inShizukuService, File logFile) {
        File rootfs = new File(baseDir, "rootfs");
        if (NodeRuntime.isSupported(rootfs)) return true;
        appendLog(logFile, "[node] 升级运行时至 Node.js 24.x（要求 >= 24.22.3）");
        BootstrapInstaller installer = new BootstrapInstaller(
                context, baseDir, cfg, inShizukuService, new Listener() {
            @Override
            public void onStage(String stage, int percent) {
                appendLog(logFile, "[node] " + stage);
            }

            @Override
            public void onLog(String line) {
                appendLog(logFile, "[node] " + line);
            }

            @Override
            public void onDone(boolean success, String error) {
            }
        });
        try {
            File downloads = new File(baseDir, "dl");
            if (!downloads.isDirectory() && !downloads.mkdirs()) {
                throw new IOException("无法创建下载目录: " + downloads);
            }
            installer.installNode(rootfs, downloads);
            return NodeRuntime.isSupported(rootfs);
        } catch (Exception e) {
            appendLog(logFile, "[node] Node.js 24 升级失败: " + e);
            return false;
        }
    }

    private void installNode(File rootfs, File downloads) throws IOException, InterruptedException {
        stage("下载 Node.js 24", 45);
        String nodeUrl = resolveNodeUrl();
        log("Node 包: " + nodeUrl);
        File nodeTar = new File(downloads, "node.tar.xz");
        download(nodeUrl, nodeTar, 45, 65);
        checkCancelled();
        stage("解压 Node.js 24", 66);
        File optDir = new File(rootfs, "opt");
        mkdirsWithMode(optDir, rootfs, 0755);
        File nodeDir = new File(optDir, "node");
        File stagingDir = new File(optDir, ".node-new");
        deleteNodePath(stagingDir);
        mkdirsWithMode(stagingDir, rootfs, 0755);
        try {
            extractTar(nodeTar, stagingDir, false, 1);
            if (nodeDir.isDirectory()) {
                if (!inShizukuService) {
                    // chroot 下若曾由 root 全局装包，先将 /opt/node 属主对齐回 App UID，确保可迁移
                    ProotRunner.fixAppOwnedDirs(ctx);
                }
                int preserved = migrateUserNodeGlobals(nodeDir, stagingDir);
                if (preserved > 0) {
                    log("已保留用户全局 npm 包/命令条目：" + preserved + " 项");
                }
                deleteNodePath(nodeDir);
            }
            if (!stagingDir.renameTo(nodeDir)) {
                Files.move(stagingDir.toPath(), nodeDir.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            deleteNodePath(stagingDir);
            throw e;
        }
        log("Node.js 24 就绪");
    }

    private void deleteNodePath(File target) {
        if (!target.exists() && !Files.isSymbolicLink(target.toPath())) return;
        if (inShizukuService) {
            deleteRecursively(target);
        } else {
            ProotRunner.deletePath(ctx, target);
        }
    }

    /**
     * 升级 /opt/node 时将原有用户全局 npm 包与 bin 入口迁移到新解压目录，
     * 避免删除 /opt/node 导致用户通过 `npm install -g` 安装的 CLI 命令丢失。
     * 跳过 Node 自带的核心包（npm / corepack）与核心可执行文件（node / npm / npx / corepack）。
     */
    private static int migrateUserNodeGlobals(File oldNodeDir, File newNodeDir) {
        int moved = 0;
        File oldMods = new File(oldNodeDir, "lib/node_modules");
        File newMods = new File(newNodeDir, "lib/node_modules");
        if (oldMods.isDirectory() && newMods.isDirectory()) {
            File[] entries = oldMods.listFiles();
            if (entries != null) {
                for (File entry : entries) {
                    String name = entry.getName();
                    if ("npm".equals(name) || "corepack".equals(name)) continue;
                    File dest = new File(newMods, name);
                    if (dest.exists() || Files.isSymbolicLink(dest.toPath())) continue;
                    try {
                        Files.move(entry.toPath(), dest.toPath());
                        moved++;
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        File oldBin = new File(oldNodeDir, "bin");
        File newBin = new File(newNodeDir, "bin");
        if (oldBin.isDirectory() && newBin.isDirectory()) {
            File[] bins = oldBin.listFiles();
            if (bins != null) {
                for (File entry : bins) {
                    String name = entry.getName();
                    if ("node".equals(name) || "npm".equals(name)
                            || "npx".equals(name) || "corepack".equals(name)) {
                        continue;
                    }
                    File dest = new File(newBin, name);
                    if (dest.exists() || Files.isSymbolicLink(dest.toPath())) continue;
                    try {
                        Files.move(entry.toPath(), dest.toPath());
                        moved++;
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        return moved;
    }

    /** 执行完整安装流程。 */
    public void run() {
        try {
            RootDetector.RootEnv rootEnv = inShizukuService ? null : RootDetector.detectFresh();
            if (!inShizukuService && rootEnv.isShizukuProot()) {
                log("容器运行模式: " + rootEnv.summary());
                delegatedToShizuku = true;
                Listener forwarding = new Listener() {
                    @Override
                    public void onStage(String stage, int percent) {
                        listener.onStage(stage, percent);
                    }

                    @Override
                    public void onLog(String line) {
                        listener.onLog(line);
                    }

                    @Override
                    public void onDone(boolean success, String error) {
                        if (success) Prefs.of(ctx).setSetupDone(true);
                        listener.onDone(success, error);
                    }
                };
                ShizukuBridge.runInstall(ctx, config, forwarding);
                return;
            }
            if (inShizukuService) {
                log("容器运行模式: proot（Shizuku · uid=" + android.os.Process.myUid() + "）");
            } else {
                log("容器运行模式: " + rootEnv.summary());
            }

            File base = baseDir;
            File dl = new File(base, "dl");
            //noinspection ResultOfMethodCallIgnored
            dl.mkdirs();
            File rootfs = new File(base, "rootfs");

            // 0. 宿主环境检查：部分 Android 15/16 设备是 16KB 页内核，
            //    4KB 对齐的 ELF（Ubuntu/Node 官方包）在上面 exec 直接 ENOEXEC
            long pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE);
            log("宿主内核页大小：" + pageSize + " B");
            if (pageSize == 16384) {
                log("[WARN] 检测到 16KB 页内核：4KB 对齐的 Ubuntu/Node ELF 可能无法执行（ENOEXEC）。");
            }

            // 1. rootfs
            File rootfsTar = new File(dl, "ubuntu-base.tar.gz");
            if (!new File(rootfs, "bin/bash").isFile()) {
                stage("下载 Ubuntu rootfs", 2);
                download(config.rootfsUrl, rootfsTar, 2, 25);
                checkCancelled();
                stage("解压 rootfs", 26);
                deleteRecursively(rootfs);
                mkdirsWithMode(rootfs, rootfs, 0755);
                extractTar(rootfsTar, rootfs, true, 0);
                log("rootfs 解压完成");
            } else {
                log("rootfs 已存在，跳过");
            }

            // 2. proot（无 root 时的兜底后端；chroot 模式下同样尝试预装以便丢失 root 后无缝回退，
            //    但如果 Termux 源异常且当前处于 chroot 模式，不阻断安装流程）
            File proot = new File(base, "proot");
            File loader = new File(base, "loader");
            try {
                if (!proot.isFile() || !loader.isFile()) {
                    stage("下载 proot", 32);
                    String debUrl = resolveTermuxDeb(PROOT_POOL, "proot_");
                    log("proot 包: " + debUrl);
                    File deb = new File(dl, "proot.deb");
                    download(debUrl, deb, 32, 40);
                    checkCancelled();
                    stage("提取 proot", 41);
                    extractProotFromDeb(deb, base);
                    //noinspection ResultOfMethodCallIgnored
                    proot.setExecutable(true, true);
                    //noinspection ResultOfMethodCallIgnored
                    loader.setExecutable(true, true);
                    //noinspection ResultOfMethodCallIgnored
                    new File(base, "loader32").setExecutable(true, true);
                    log("proot 与 loader 就绪");
                } else {
                    log("proot 已存在，跳过");
                }
                // 16KB 页设备上核对 proot/loader 的 ELF 对齐是否达标（Termux 新构建应为 16384）
                if (pageSize == 16384 && proot.isFile()) {
                    long align = elfMaxAlign(proot);
                    log("proot ELF 对齐: " + align);
                    if (align >= 0 && align < 16384) {
                        log("[WARN] proot ELF p_align=" + align + " < 16384，可能无法在 16KB 页内核运行。");
                    }
                }

                // 2b. proot 依赖库（Termux proot 动态链接 libtalloc.so.2 / libandroid-shmem.so）
                File libDir = new File(base, "lib");
                File tallocSo = new File(libDir, "libtalloc.so.2");
                if (!tallocSo.isFile()) {
                    stage("下载 proot 依赖库", 42);
                    //noinspection ResultOfMethodCallIgnored
                    libDir.mkdirs();
                    String tallocUrl = resolveTermuxDeb(LIBTALLOC_POOL, "libtalloc_");
                    log("libtalloc 包: " + tallocUrl);
                    File tallocDeb = new File(dl, "libtalloc.deb");
                    download(tallocUrl, tallocDeb, 42, 43);
                    extractLibsFromDeb(tallocDeb, libDir);
                    checkCancelled();
                    String shmemUrl = resolveTermuxDeb(LIBANDROID_SHMEM_POOL, "libandroid-shmem_");
                    log("libandroid-shmem 包: " + shmemUrl);
                    File shmemDeb = new File(dl, "libandroid-shmem.deb");
                    download(shmemUrl, shmemDeb, 43, 44);
                    extractLibsFromDeb(shmemDeb, libDir);
                    log("proot 依赖库就绪");
                } else {
                    log("proot 依赖库已存在，跳过");
                }
            } catch (Exception e) {
                if (cancelled || inShizukuService || !rootEnv.isChroot()) throw e;
                log("[WARN] proot 回退组件安装失败（当前为 chroot 模式，已跳过）：" + e.getMessage());
            }

            // 3. Node.js -> rootfs/opt/node；dsh 0.3.0-rc.2 要求 Node ^24.22.3 || >=26.13.1。
            if (!NodeRuntime.isSupported(rootfs)) {
                installNode(rootfs, dl);
            } else {
                log("Node.js 24 已存在，跳过");
            }

            // 4. 容器内基础配置
            stage("配置容器", 72);
            writeContainerConfig(rootfs);

            // 4b. 编译工具链（dsh 依赖的 node-pty 需要 python3/make/g++ 现场编译）
            File gxx = new File(rootfs, "usr/bin/g++");
            if (!gxx.isFile()) {
                stage("安装编译工具链", 74);
                // 保底重试：网络/源抖动导致失败时清理重试一次，仍失败则跳过——
                // 不中断整个安装（node-pty 在服务启动前还有 HarnessService 的兜底重编）。
                boolean toolchainOk = false;
                for (int attempt = 1; attempt <= 2 && !toolchainOk && !cancelled; attempt++) {
                    try {
                        // 上次安装尝试若被系统杀掉（切后台/清理任务），容器里的 apt-get
                        // 会变孤儿继续持有 dpkg 锁，重试永远 "Could not get lock"——先清理
                        killStaleAptProcesses();
                        runInContainer(Arrays.asList("/usr/bin/apt-get",
                                "-o", "DPkg::Lock::Timeout=180", "update"), 74, 78);
                        checkCancelled();
                        // 上次若在 dpkg 配置阶段被中断，直接 install 会报
                        // "dpkg was interrupted"——先修复半配置状态（无可修复时返回 0）
                        runInContainer(Arrays.asList("/usr/bin/dpkg", "--configure", "-a"), 78, 78);
                        runInContainer(Arrays.asList("/usr/bin/apt-get",
                                "-o", "DPkg::Lock::Timeout=180",
                                "install", "-y", "--no-install-recommends", "python3", "make", "g++",
                                "ca-certificates", "git"), 78, 82);
                        toolchainOk = gxx.isFile();
                    } catch (Exception e) {
                        if (cancelled) throw e;
                        log("编译工具链安装失败（第 " + attempt + " 次）: " + e.getMessage());
                    }
                }
                if (!toolchainOk) {
                    log("[WARN] 编译工具链安装失败，已跳过；服务启动前将尝试重建 node-pty。");
                }
            } else {
                log("编译工具链已存在，跳过");
            }

            // 5. 容器内安装 dsh，并把版本对齐到补丁包声明的 harness 版本。
            // 容器里跑的是 npm 上的上游发行版，补丁包（assets/harness-overlay）只对
            // 同一版本的包做过校验，所以这里宁可显式装成那个版本，也不跟着 npm
            // 的 latest 漂——版本不一致时覆盖会被整包跳过。
            File overlayDir = extractHarnessOverlay();
            String targetVersion = HarnessOverlay.targetVersion(overlayDir);
            String spec = targetVersion == null ? "@deepseek-ai/dsh" : "@deepseek-ai/dsh@" + targetVersion;
            File dshBin = new File(rootfs, "opt/node/bin/dsh");
            String installedVersion = HarnessOverlay.installedHarnessVersion(rootfs);
            if (!dshBin.isFile() || (targetVersion != null && !targetVersion.equals(installedVersion))) {
                if (dshBin.isFile()) {
                    stage("同步 DeepSeek Harness 版本", 83);
                    log("已安装 @deepseek-ai/dsh=" + installedVersion + "，目标版本=" + targetVersion + "，执行重装");
                } else {
                    stage("安装 DeepSeek Harness", 83);
                }
                // 上次安装若被中断（杀进程/磁盘满），会留下半成品目录，
                // npm 重命名时报 ENOTEMPTY 永远装不上——先清掉再装
                File scopeDir = new File(rootfs, "opt/node/lib/node_modules/@deepseek-ai");
                File[] stale = scopeDir.listFiles();
                if (stale != null) {
                    for (File f : stale) {
                        if (f.getName().equals("dsh") || f.getName().startsWith(".dsh-")) {
                            if (inShizukuService) deleteRecursively(f);
                            else ProotRunner.deletePath(ctx, f);
                        }
                    }
                }
                runInContainer(Arrays.asList("/opt/node/bin/npm", "config", "set", "registry",
                        config.npmRegistry), 83, 85);
                checkCancelled();
                runInContainer(Arrays.asList("/opt/node/bin/npm", "install", "-g", spec), 85, 96);
                if (!inShizukuService) ProotRunner.fixAppOwnedDirs(ctx);
            } else {
                log("dsh 已安装且版本一致（" + installedVersion + "），跳过");
            }

            // 5a. 用本仓库构建的补丁包覆盖 npm 装好的同名包：容器里的 dsh 来自
            // npm 上游发行版，本仓库对 harness 的修复（如 dsh-fs-local 的
            // createIfAbsent 无硬链接降级）只能靠覆盖带进容器。失败不阻断安装：
            // 宁可继续用上游包，也不能让整个安装流程失败。
            applyHarnessOverlay(rootfs, overlayDir);

            // 5b. 校验 node-pty 原生模块。npm 装 dsh 时 node-pty 要 node-gyp 现场编译，
            // 编译失败（常见原因：nodejs.org 头文件下载被墙）会被当 optional 依赖
            // 静默跳过、安装"成功"，但 dsh web 启动即崩（subprocess 插件加载
            // pty.node 失败）。此步独立于上面的 install：已装坏的环境重跑安装时
            // 也能修复；服务启动前 HarnessService 也会做同样的自检兜底。
            if (NodePtyFixer.needsFix(rootfs)) {
                if (!new File(rootfs, "usr/bin/g++").isFile()) {
                    // 工具链步骤已被跳过/失败：这里必然编译不过，不硬失败——
                    // 服务启动前 HarnessService 会带工具链重试（网络恢复后自愈）
                    log("[WARN] 缺少编译工具链，跳过 node-pty 构建（将在服务启动阶段重试）");
                } else {
                    stage("编译 node-pty 原生模块", 97);
                    log("缺少 pty.node，正在执行 node-gyp rebuild…");
                    File installLog = new File(base, "install.log");
                    boolean fixed = inShizukuService
                            ? NodePtyFixer.fixForDir(base, config.nodeMirror, config.sdPath, installLog)
                            : NodePtyFixer.fix(ctx, installLog);
                    if (!fixed) {
                        throw new IOException("node-pty 原生模块重建失败，详见 install.log");
                    }
                    if (!inShizukuService) ProotRunner.fixAppOwnedDirs(ctx);
                    log("node-pty 原生模块构建完成");
                }
            }

            checkCancelled();
            // 6. SSH 服务：本地终端（Termux / adb forward）连容器用
            ensureSshServer(rootfs);
            checkCancelled();
            stage("完成", 100);
            if (!inShizukuService) Prefs.of(ctx).setSetupDone(true);
            listener.onDone(true, null);
        } catch (Exception e) {
            log("安装失败: " + e.getMessage());
            listener.onDone(false, e.getMessage());
        }
    }

    /**
     * 安装容器内 SSH 服务（幂等）：openssh-server。
     * host keys、/run/sshd、root 密码在每次启动 sshd 时确保（ProotRunner.startSshd）。
     */
    private void ensureSshServer(File rootfs) throws IOException, InterruptedException {
        if (new File(rootfs, "usr/sbin/sshd").isFile()) {
            log("SSH 服务已安装，跳过");
            return;
        }
        stage("安装 SSH 服务", 97);
        // 保底重试：失败重试一次，再失败则跳过（服务启动前还有
        // ensureSshServerInstalled 兜底补装，不至于整个安装被拖死）
        for (int attempt = 1; attempt <= 2 && !cancelled; attempt++) {
            try {
                // 与工具链安装同理：先清残留 apt 进程与 dpkg 半配置状态
                killStaleAptProcesses();
                runInContainer(Arrays.asList("/usr/bin/apt-get",
                        "-o", "DPkg::Lock::Timeout=180", "update"), 97, 97);
                runInContainer(Arrays.asList("/usr/bin/dpkg", "--configure", "-a"), 97, 97);
                runInContainer(Arrays.asList("/usr/bin/apt-get",
                        "-o", "DPkg::Lock::Timeout=180",
                        "install", "-y", "--no-install-recommends", "openssh-server"), 97, 99);
                return;
            } catch (Exception e) {
                if (cancelled) throw e;
                log("SSH 服务安装失败（第 " + attempt + " 次）: " + e.getMessage());
            }
        }
        log("[WARN] openssh-server 安装失败，已跳过（将在服务启动阶段重试）");
    }

    /**
     * 服务启动前兜底（HarnessService 调用）：老容器没有 sshd 时联网补装，
     * 失败只影响 SSH，不影响 Web 服务。日志追加到 logFile。
     */
    public static void ensureSshServerInstalled(Context ctx, File logFile) {
        ensureSshServerInstalledForDir(ctx, ProotRunner.baseDir(ctx),
                InstallConfig.fromPrefs(ctx), false, logFile);
    }

    static void ensureSshServerInstalledForDir(Context ctx, File baseDir, InstallConfig cfg, File logFile) {
        ensureSshServerInstalledForDir(ctx, baseDir, cfg, true, logFile);
    }

    private static void ensureSshServerInstalledForDir(Context ctx, File baseDir, InstallConfig cfg,
                                                       boolean inShizukuService, File logFile) {
        File rootfs = new File(baseDir, "rootfs");
        if (new File(rootfs, "usr/sbin/sshd").isFile()) return;
        BootstrapInstaller installer = new BootstrapInstaller(
                ctx, baseDir, cfg, inShizukuService, new Listener() {
            @Override
            public void onStage(String stage, int percent) {
                appendLog(logFile, "[ssh] " + stage);
            }

            @Override
            public void onLog(String line) {
                appendLog(logFile, "[ssh] " + line);
            }

            @Override
            public void onDone(boolean success, String error) {
            }
        });
        try {
            installer.ensureSshServer(rootfs);
            appendLog(logFile, "[ssh] openssh-server 安装完成");
        } catch (Exception e) {
            appendLog(logFile, "[ssh] openssh-server 安装失败（不影响 Web 服务）：" + e.getMessage());
        }
    }

    static void appendLogLine(File f, String line) {
        appendLog(f, line);
    }

    private static void appendLog(File f, String line) {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
            out.write((line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {
            // 日志写不进就算了，不影响主流程
        }
    }

    private void writeContainerConfig(File rootfs) throws IOException {
        File etc = new File(rootfs, "etc");
        mkdirsWithMode(etc, rootfs, 0755);
        File resolv = new File(etc, "resolv.conf");
        if (Files.isSymbolicLink(resolv.toPath())) {
            // 断开 ubuntu-base 默认指向 ../run/systemd/resolve/stub-resolv.conf 的符号链接，
            // 避免目标缺失或 0600 权限导致非 root 用户 DNS 失败
            //noinspection ResultOfMethodCallIgnored
            resolv.delete();
        }
        String dns = "nameserver 223.5.5.5\nnameserver 8.8.8.8\n";
        Files.write(resolv.toPath(), dns.getBytes(StandardCharsets.UTF_8));
        chmodPath(resolv, 0644);
        ensureIpv4FirstGaiConf(etc);
        // apt 源（arm64 ports，中科大镜像），供安装 node-pty 编译工具链。
        // 必须用 http 而非 https：全新 ubuntu-base rootfs 里还没有 CA 证书，
        // https 握手直接失败（certificate is NOT trusted）→ 索引拉不到 →
        // 连 ca-certificates 自己都装不上（鸡生蛋）。apt 完整性靠 InRelease
        // 签名校验，http 是 Ubuntu 镜像的标准用法。
        File sources = new File(etc, "apt");
        mkdirsWithMode(sources, rootfs, 0755);
        String list = "deb http://mirrors.ustc.edu.cn/ubuntu-ports jammy main restricted universe multiverse\n"
                + "deb http://mirrors.ustc.edu.cn/ubuntu-ports jammy-updates main restricted universe multiverse\n"
                + "deb http://mirrors.ustc.edu.cn/ubuntu-ports jammy-security main restricted universe multiverse\n";
        File sourcesList = new File(sources, "sources.list");
        Files.write(sourcesList.toPath(), list.getBytes(StandardCharsets.UTF_8));
        chmodPath(sourcesList, 0644);
        // chroot 模式下 apt 默认降权到 _apt 用户，Android 内核 CONFIG_ANDROID_PARANOID_NETWORK
        // 会拒绝非 root / 非 aid_inet 用户的 socket/DNS，导致 apt update 报 Temporary failure resolving
        File aptConfD = new File(sources, "apt.conf.d");
        mkdirsWithMode(aptConfD, rootfs, 0755);
        File noSandbox = new File(aptConfD, "99dsh-no-sandbox");
        Files.write(noSandbox.toPath(),
                "APT::Sandbox::User \"root\";\n".getBytes(StandardCharsets.UTF_8));
        chmodPath(noSandbox, 0644);
        File hosts = new File(etc, "hosts");
        if (!hosts.isFile()) {
            Files.write(hosts.toPath(),
                    "127.0.0.1 localhost\n::1 localhost\n".getBytes(StandardCharsets.UTF_8));
        }
        chmodPath(hosts, 0644);
        mkdirsWithMode(new File(rootfs, "mnt/sd"), rootfs, 0755);
        mkdirsWithMode(new File(rootfs, "mnt/shared"), rootfs, 0755);
        mkdirsWithMode(new File(rootfs, "root"), rootfs, 0700);
        log("已写入 resolv.conf、gai.conf、apt 源与挂载点");
    }

    /** 检查 /etc/gai.conf 是否已启用 IPv4 优先规则（规避 Android tun0 Fake-IPv6 fc00::/7 路由穿透）。 */
    static boolean hasIpv4FirstGaiConf(File gaiFile) {
        if (gaiFile == null || !gaiFile.isFile()) return false;
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(gaiFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.startsWith("precedence") && trimmed.contains("::ffff:0:0/96")) {
                    return true;
                }
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    private static void ensureIpv4FirstGaiConf(File etcDir) throws IOException {
        File gai = new File(etcDir, "gai.conf");
        if (!hasIpv4FirstGaiConf(gai)) {
            String rule = "\n# Prefer IPv4 over IPv6 (avoids Android tun0 Fake-IPv6 fc00::/7 route leaks)\n"
                    + "precedence ::ffff:0:0/96  100\n";
            try (OutputStream out = new FileOutputStream(gai, true)) {
                out.write(rule.getBytes(StandardCharsets.UTF_8));
            }
        }
        chmodPath(gai, 0644);
    }

    /** 在容器里执行命令，日志实时回调，并解析 npm 进度粗略推进百分比。 */
    private void runInContainer(List<String> inner, int pStart, int pEnd) throws IOException, InterruptedException {
        File logFile = new File(baseDir, "install.log");
        ProcessBuilder pb;
        if (inShizukuService) {
            pb = new ProcessBuilder(ProotRunner.buildProotCommandForDir(baseDir, config.sdPath, inner));
            ProotRunner.applyEnvForDir(baseDir, pb);
        } else {
            pb = new ProcessBuilder(ProotRunner.buildCommand(ctx, inner));
            ProotRunner.applyEnv(ctx, pb);
        }
        pb.redirectErrorStream(true);
        Process p = pb.start();
        long lastDot = 0;
        int shown = pStart;
        try (InputStream in = p.getInputStream();
             OutputStream lf = new FileOutputStream(logFile, true)) {
            byte[] buf = new byte[4096];
            StringBuilder line = new StringBuilder();
            int n;
            while ((n = in.read(buf)) != -1) {
                lf.write(buf, 0, n);
                lf.flush();
                for (int i = 0; i < n; i++) {
                    char c = (char) buf[i];
                    if (c == '\n' || c == '\r') {
                        if (line.length() > 0) {
                            log(line.toString());
                            line.setLength(0);
                        }
                    } else if (line.length() < 300) {
                        line.append(c);
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastDot > 2000 && shown < pEnd) {
                    shown++;
                    lastDot = now;
                    stage(null, shown);
                }
            }
        }
        int code = p.waitFor();
        if (code != 0) {
            throw new IOException("容器命令失败(" + code + "): " + inner);
        }
    }

    /**
     * 清理上次安装尝试残留的 apt-get/dpkg 进程。
     * App 被杀时容器里的 apt-get/dpkg 会变孤儿继续运行（含其 proot 宿主进程，
     * cmdline 里带 /usr/bin/apt-get 参数），长期持有 dpkg 锁。它们与 App 同 uid，
     * 可通过 /proc 找到并直接 kill。仅在 apt 步骤开始前调用——此时本次运行
     * 尚未启动任何 apt 进程，匹配到的必然是残留。
     */
    private void killStaleAptProcesses() {
        if (!inShizukuService && ProotRunner.isChrootMode()) {
            ChrootRunner.killStaleApt(ctx, RootDetector.get());
        }
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int myUid = android.os.Process.myUid();
        int myPid = android.os.Process.myPid();
        boolean killed = false;
        // 复用小缓冲读取 /proc 条目，避免为每个 PID 分配 64KB 堆内存
        byte[] procBuf = new byte[4096];
        for (File entry : entries) {
            int pid;
            try {
                pid = Integer.parseInt(entry.getName());
            } catch (NumberFormatException e) {
                continue; // 非 PID 目录
            }
            if (pid == myPid) continue;
            try {
                String status = readProcFile(new File(entry, "status"), procBuf);
                if (status == null || parseUid(status) != myUid) continue;
                String cmdline = readProcFile(new File(entry, "cmdline"), procBuf);
                if (cmdline == null) continue;
                if (cmdline.contains("apt-get") || cmdline.contains("/dpkg")
                        || cmdline.contains("unattended-upgrade")) {
                    log("清理残留的包管理进程 (pid " + pid + ")");
                    android.os.Process.killProcess(pid);
                    killed = true;
                }
            } catch (Exception ignored) {
                // 进程刚好退出等情况，忽略
            }
        }
        if (killed) {
            // 等进程退出、锁文件释放
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 读 /proc 文本文件；cmdline 的 NUL 分隔符替换为空格。失败返回 null。 */
    private static String readProcFile(File f, byte[] buf) {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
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

    /** 从 /proc/PID/status 解析真实 uid（"Uid:\t10081\t..."），失败返回 -1。 */
    private static int parseUid(String status) {
        for (String line : status.split("\n")) {
            if (line.startsWith("Uid:")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) {
                    try {
                        return Integer.parseInt(parts[1]);
                    } catch (NumberFormatException e) {
                        return -1;
                    }
                }
            }
        }
        return -1;
    }

    // ---------- 下载 ----------

    private void download(String url, File dest, int pStart, int pEnd) throws IOException {
        checkCancelled();
        File tmp = new File(dest.getParentFile(), dest.getName() + ".part");
        HttpURLConnection conn = open(url);
        long total = conn.getContentLengthLong();
        try (InputStream in = new BufferedInputStream(conn.getInputStream());
             OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[IO_BUFFER_SIZE];
            long done = 0;
            int n;
            long lastReport = 0;
            while ((n = in.read(buf)) != -1) {
                checkCancelled();
                out.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (now - lastReport > 500) {
                    lastReport = now;
                    int p = total > 0
                            ? pStart + (int) ((pEnd - pStart) * done / total)
                            : pStart;
                    stage(null, Math.min(p, pEnd));
                    log(String.format("已下载 %.1f MB", done / 1048576.0));
                }
            }
        } finally {
            conn.disconnect();
        }
        if (!tmp.renameTo(dest)) {
            throw new IOException("无法写入 " + dest);
        }
    }

    private HttpURLConnection open(String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT);
        conn.setReadTimeout(READ_TIMEOUT);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "dsh-mobile/1.0");
        int code = conn.getResponseCode();
        if (code >= 400) {
            throw new IOException("HTTP " + code + ": " + url);
        }
        return conn;
    }

    private String fetchText(String url) throws IOException {
        HttpURLConnection conn = open(url);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        } finally {
            conn.disconnect();
        }
        return sb.toString();
    }

    /** 从 Termux 仓库列表解析最新的指定包 aarch64 deb。 */
    private String resolveTermuxDeb(String pool, String prefix) throws IOException {
        String html = fetchText(pool);
        // href 可能是相对文件名（packages.termux.dev）也可能是绝对路径
        // （mirrors.ustc.edu.cn 的 fancyindex），统一取最后的文件名部分
        Matcher m = Pattern.compile("href=\"(?:[^\"]*/)?(" + Pattern.quote(prefix) + "[^\"]+_aarch64\\.deb)\"")
                .matcher(html);
        String latest = null;
        while (m.find()) {
            latest = m.group(1);
        }
        if (latest == null) {
            throw new IOException("未找到 " + prefix + " aarch64 包");
        }
        return pool + latest;
    }

    /** 解析 Node v24 最新 linux-arm64 包地址，并校验版本满足 dsh 0.3.0-rc.2 引擎要求。 */
    private String resolveNodeUrl() throws IOException {
        String base = config.nodeMirror;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String html = fetchText(base + "/" + NODE_SERIES + "/");
        Matcher m = Pattern.compile("(node-v24\\.(\\d+)\\.(\\d+))-linux-arm64\\.tar\\.xz").matcher(html);
        String latest = null;
        int bestMinor = -1;
        int bestPatch = -1;
        while (m.find()) {
            int minor = Integer.parseInt(m.group(2));
            int patch = Integer.parseInt(m.group(3));
            if (minor > bestMinor || (minor == bestMinor && patch > bestPatch)) {
                bestMinor = minor;
                bestPatch = patch;
                latest = m.group(1);
            }
        }
        if (latest == null) {
            throw new IOException("未找到 Node linux-arm64 包");
        }
        if (!NodeRuntime.isSupportedVersion(NodeRuntime.REQUIRED_MAJOR, bestMinor, bestPatch)) {
            throw new IOException("镜像源 Node.js 版本过低（" + latest
                    + "，要求 >= 24." + NodeRuntime.REQUIRED_MINOR + "." + NodeRuntime.REQUIRED_PATCH
                    + "），请更换 Node 镜像源（默认 USTC）");
        }
        return base + "/" + NODE_SERIES + "/" + latest + "-linux-arm64.tar.xz";
    }

    // ---------- 解包 ----------

    /**
     * 解压 tar(.gz/.xz)。
     *
     * @param gz         true 表示 gzip，false 表示 xz
     * @param stripComps 剥掉的顶层目录层数
     */
    private void extractTar(File archive, File dest, boolean gz, int stripComps) throws IOException {
        mkdirsWithMode(dest, dest, 0755);
        chmodPath(dest, 0755);
        byte[] buf = new byte[IO_BUFFER_SIZE];
        try (InputStream fis = new BufferedInputStream(new FileInputStream(archive));
             InputStream cis = gz ? new GzipCompressorInputStream(fis) : new XZCompressorInputStream(fis);
             TarArchiveInputStream tar = new TarArchiveInputStream(cis)) {
            TarArchiveEntry e;
            while ((e = tar.getNextEntry()) != null) {
                checkCancelled();
                String rel = stripPathComponents(e.getName(), stripComps);
                if (rel == null || rel.contains("..")) continue;
                File out = new File(dest, rel);
                if (e.isDirectory()) {
                    mkdirsWithMode(out, dest, 0755);
                    chmodPath(out, resolveTarMode(e.getMode(), true));
                } else if (e.isSymbolicLink()) {
                    String target = e.getLinkName();
                    File parent = out.getParentFile();
                    mkdirsWithMode(parent, dest, 0755);
                    // 用相对路径文本文件无法保留符号链接语义，直接创建符号链接
                    //noinspection ResultOfMethodCallIgnored
                    out.delete();
                    try {
                        Files.createSymbolicLink(out.toPath(), new File(target).toPath());
                    } catch (Exception ex) {
                        // 某些文件系统不支持符号链接时跳过（proot --link2symlink 兜底）
                        log("跳过符号链接: " + rel);
                    }
                } else if (e.isLink()) {
                    File parent = out.getParentFile();
                    mkdirsWithMode(parent, dest, 0755);
                    File src = new File(dest, e.getLinkName());
                    //noinspection ResultOfMethodCallIgnored
                    out.delete();
                    try {
                        Files.createLink(out.toPath(), src.toPath());
                    } catch (Exception ex) {
                        log("跳过硬链接: " + rel);
                    }
                } else {
                    File parent = out.getParentFile();
                    mkdirsWithMode(parent, dest, 0755);
                    copyStream(tar, out, buf);
                    chmodPath(out, resolveTarMode(e.getMode(), false));
                }
            }
        }
    }

    /**
     * 从 tar 条目计算实际落盘权限，彻底摆脱 App 默认 umask 0077：
     * 目录默认 0755 并保留 sticky（如 /tmp 1777）与私密目录（如 /root 0700），
     * 同时保证属主 rwx 避免解压期只读目录阻塞子条目；
     * 普通文件保留 tar 模式（可执行 0755、普通 0644、/etc/shadow 等敏感文件 0640/0600）。
     */
    static int resolveTarMode(int tarMode, boolean isDir) {
        if (isDir) {
            int mode = tarMode & 01777;
            if (mode == 0) mode = 0755;
            return mode | 0700;
        }
        int mode = tarMode & 0777;
        return mode == 0 ? 0644 : mode;
    }

    /** 逐级创建缺失目录并显式 chmod，避免 App umask 0077 产生 0700 中间目录。 */
    static void mkdirsWithMode(File dir, File stopAt, int mode) {
        if (dir == null || dir.isDirectory()) return;
        if (stopAt != null && dir.equals(stopAt)) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            chmodPath(dir, mode);
            return;
        }
        File parent = dir.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            mkdirsWithMode(parent, stopAt, mode);
        }
        //noinspection ResultOfMethodCallIgnored
        if (dir.mkdir() || dir.isDirectory()) {
            chmodPath(dir, mode);
        }
    }

    /** 直接调用 POSIX chmod 绕过进程 umask；仅在不可用时退回 File 权限 API。 */
    static void chmodPath(File f, int mode) {
        if (f == null || !f.exists()) return;
        try {
            android.system.Os.chmod(f.getAbsolutePath(), mode);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            f.setReadable((mode & 0444) != 0, (mode & 0044) == 0);
            //noinspection ResultOfMethodCallIgnored
            f.setWritable((mode & 0222) != 0, (mode & 0022) == 0);
            if ((mode & 0111) != 0) {
                //noinspection ResultOfMethodCallIgnored
                f.setExecutable(true, (mode & 0011) == 0);
            }
        }
    }

    /** 剥除路径前 stripComps 层目录并忽略 "." 与空段，避免 split/ArrayList 分配。 */
    private static String stripPathComponents(String name, int stripComps) {
        int len = name.length();
        int i = 0;
        int comp = 0;
        StringBuilder sb = null;
        while (i < len) {
            while (i < len && name.charAt(i) == '/') i++;
            if (i >= len) break;
            int end = i;
            while (end < len && name.charAt(end) != '/') end++;
            int segLen = end - i;
            if (!(segLen == 1 && name.charAt(i) == '.')) {
                if (comp >= stripComps) {
                    if (sb == null) {
                        sb = new StringBuilder(len - i);
                    } else {
                        sb.append('/');
                    }
                    sb.append(name, i, end);
                }
                comp++;
            }
            i = end + 1;
        }
        return sb == null ? null : sb.toString();
    }

    /** deb = ar 包，流式定位并打开 data.tar.*，避免将整个 data.tar 读入堆内存。 */
    private static TarArchiveInputStream openDebDataTar(ArArchiveInputStream ar) throws IOException {
        ArArchiveEntry e;
        while ((e = ar.getNextEntry()) != null) {
            String name = e.getName();
            if (name.startsWith("data.tar")) {
                InputStream cis = name.endsWith(".xz")
                        ? new XZCompressorInputStream(ar)
                        : new GzipCompressorInputStream(ar);
                return new TarArchiveInputStream(cis);
            }
        }
        throw new IOException("deb 中未找到 data.tar");
    }

    /** 取 data.tar.* 里的 bin/proot 与 libexec/proot/loader(32)。 */
    private void extractProotFromDeb(File deb, File destDir) throws IOException {
        byte[] buf = new byte[IO_BUFFER_SIZE];
        int found = 0;
        try (ArArchiveInputStream ar = new ArArchiveInputStream(
                new BufferedInputStream(new FileInputStream(deb)));
             TarArchiveInputStream tar = openDebDataTar(ar)) {
            TarArchiveEntry te;
            while ((te = tar.getNextEntry()) != null) {
                if (te.isDirectory()) continue;
                String name = te.getName();
                String outName = null;
                if (name.endsWith("/bin/proot")) {
                    outName = "proot";
                } else if (name.endsWith("/libexec/proot/loader")) {
                    outName = "loader";
                } else if (name.endsWith("/libexec/proot/loader32")) {
                    outName = "loader32";
                }
                if (outName == null) continue;
                copyStream(tar, new File(destDir, outName), buf);
                found++;
            }
        }
        if (found == 0) {
            throw new IOException("deb 中未找到 proot 二进制");
        }
    }

    /** 从 deb 流式提取其中的 .so 库到 libDir（符号链接从磁盘复制为实体文件，零内存缓存）。 */
    private void extractLibsFromDeb(File deb, File libDir) throws IOException {
        byte[] buf = new byte[IO_BUFFER_SIZE];
        java.util.Set<String> extracted = new java.util.LinkedHashSet<>();
        java.util.Map<String, String> symlinks = new java.util.HashMap<>();
        try (ArArchiveInputStream ar = new ArArchiveInputStream(
                new BufferedInputStream(new FileInputStream(deb)));
             TarArchiveInputStream tar = openDebDataTar(ar)) {
            TarArchiveEntry te;
            while ((te = tar.getNextEntry()) != null) {
                String name = te.getName();
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (!base.contains(".so")) continue;
                if (te.isSymbolicLink()) {
                    String tgt = te.getLinkName();
                    symlinks.put(base, tgt.substring(tgt.lastIndexOf('/') + 1));
                } else if (!te.isDirectory()) {
                    copyStream(tar, new File(libDir, base), buf);
                    extracted.add(base);
                }
            }
        }
        if (extracted.isEmpty()) {
            throw new IOException("deb 中未找到 .so 库");
        }
        // 符号链接（如 libtalloc.so.2 -> libtalloc.so.2.4.3）复制为实体文件
        for (java.util.Map.Entry<String, String> en : symlinks.entrySet()) {
            String linkName = en.getKey();
            File target = new File(libDir, en.getValue());
            if (target.isFile() && !extracted.contains(linkName)) {
                try (InputStream in = new FileInputStream(target)) {
                    copyStream(in, new File(libDir, linkName), buf);
                }
            }
        }
        log("已提取库: " + extracted);
    }

    private static void copyStream(InputStream in, File dest, byte[] buf) throws IOException {
        try (OutputStream fos = new FileOutputStream(dest)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
        }
    }

    /**
     * 读取 64 位小端 ELF 程序头里的最大 p_align，用于判断二进制能否在
     * 16KB 页内核（部分 Android 15/16 设备）上 exec。读不出返回 -1。
     */
    static long elfMaxAlign(File f) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            byte[] ident = new byte[6];
            raf.readFully(ident);
            if (ident[0] != 0x7F || ident[1] != 'E' || ident[2] != 'L' || ident[3] != 'F'
                    || ident[4] != 2 /* 64 位 */ || ident[5] != 1 /* 小端 */) {
                return -1;
            }
            long phoff = readLeLong(raf, 0x20);
            int phentsize = readLeShort(raf, 0x36);
            int phnum = readLeShort(raf, 0x38);
            long max = 0;
            for (int i = 0; i < phnum; i++) {
                long align = readLeLong(raf, phoff + (long) i * phentsize + 0x30);
                if (align > max) max = align;
            }
            return max;
        } catch (Exception e) {
            return -1;
        }
    }

    private static long readLeLong(java.io.RandomAccessFile raf, long off) throws IOException {
        raf.seek(off);
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v |= ((long) raf.read() & 0xFF) << (8 * i);
        }
        return v;
    }

    private static int readLeShort(java.io.RandomAccessFile raf, long off) throws IOException {
        raf.seek(off);
        return (raf.read() & 0xFF) | ((raf.read() & 0xFF) << 8);
    }

    static void deleteRecursively(File f) {
        if (f == null) return;
        boolean isLink = Files.isSymbolicLink(f.toPath());
        if (!isLink && !f.exists()) return;
        if (!isLink && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursively(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
