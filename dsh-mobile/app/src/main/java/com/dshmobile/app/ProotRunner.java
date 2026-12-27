package com.dshmobile.app;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 容器执行统一入口：root 走 chroot，Shizuku 走 UserService proot，否则回退本地 proot。 */
public final class ProotRunner {

    public static boolean isChrootMode() {
        return RootDetector.get().isChroot();
    }

    public static boolean isShizukuProotMode() {
        return RootDetector.get().isShizukuProot();
    }

    /** 容器基本可用性检查：chroot 不依赖 proot 二进制，Shizuku 模式检查 /data/local/tmp。 */
    public static boolean isContainerReady(Context ctx) {
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isShizukuProot()) return ShizukuBridge.isContainerReady();
        if (!new File(rootfsDir(ctx), "bin/bash").isFile()) return false;
        return env.isChroot() || prootBin(ctx).isFile();
    }

    public static File pidFile(Context ctx, String tag) {
        if (tag == null || tag.isEmpty()) return null;
        return new File(new File(baseDir(ctx), "pids"), tag + ".pid");
    }

    public static File baseDir(Context ctx) {
        return new File(ctx.getFilesDir(), "bootstrap");
    }

    public static File rootfsDir(Context ctx) {
        return new File(baseDir(ctx), "rootfs");
    }

    public static File prootBin(Context ctx) {
        return new File(baseDir(ctx), "proot");
    }

    /** proot 动态依赖库（libtalloc.so.2 / libandroid-shmem.so）目录。 */
    public static File libDir(Context ctx) {
        return new File(baseDir(ctx), "lib");
    }

    /** 设置 proot 进程所需的宿主侧环境变量（chroot 模式无需设置）。 */
    public static void applyEnv(Context ctx, ProcessBuilder pb) {
        if (isChrootMode()) return;
        applyEnvForDir(baseDir(ctx), pb);
    }

    /** 按指定 bootstrap 目录设置 proot 运行时环境变量（供宿主与 Shizuku UserService 共用）。 */
    static void applyEnvForDir(File baseDir, ProcessBuilder pb) {
        pb.environment().put("PROOT_TMP_DIR", ensureTmpDir(baseDir).getAbsolutePath());
        File libDir = new File(baseDir, "lib");
        if (libDir.isDirectory()) {
            pb.environment().put("LD_LIBRARY_PATH", libDir.getAbsolutePath());
        }
        // loader 必须显式指定：Termux proot 的编译内置路径指向 Termux 私有目录，跨 uid 不可读
        File loader = new File(baseDir, "loader");
        if (loader.isFile()) {
            pb.environment().put("PROOT_LOADER", loader.getAbsolutePath());
        }
        File loader32 = new File(baseDir, "loader32");
        if (loader32.isFile()) {
            pb.environment().put("PROOT_LOADER_32", loader32.getAbsolutePath());
        }
        pb.environment().put("UV_USE_IO_URING", "0");
    }

    public static File tmpDir(Context ctx) {
        return ensureTmpDir(baseDir(ctx));
    }

    static File ensureTmpDir(File baseDir) {
        File d = new File(baseDir, "tmp");
        //noinspection ResultOfMethodCallIgnored
        if (d.mkdirs() || d.isDirectory()) {
            BootstrapInstaller.chmodPath(d, 01777);
        }
        return d;
    }

    /** 共享存储兜底目录，容器内 /mnt/shared。 */
    public static File sharedDir() {
        File d = new File("/sdcard/dsh-shared");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    /**
     * 容器内 dsh 的干净工作目录（HOME 与 cwd）。
     * 不用 /root：安装工具链、npm 缓存、dsh 配置都会往 $HOME 写隐藏文件，
     * 且历史版本在 /root 留过杂物——工作区选择器里看起来就是"一大堆文件夹"。
     * 单独给 dsh 一个干净的 /home/dsh，SD 卡与共享目录也直接挂到它下面，
     * 打开工作区选择器只能看到 sd/ 与 shared/ 两个 purposeful 的入口。
     */
    public static File homeDir(Context ctx) {
        return ensureHomeDir(rootfsDir(ctx));
    }

    static File ensureHomeDir(File rootfs) {
        File d = new File(rootfs, "home/dsh");
        BootstrapInstaller.mkdirsWithMode(d, rootfs, 0755);
        return d;
    }

    /**
     * 组装容器命令（有 root 用 chroot，无 root 用 proot）。
     *
     * @param inner 容器内要执行的命令及其参数
     */
    public static List<String> buildCommand(Context ctx, List<String> inner) throws IOException {
        return buildCommand(ctx, inner, null);
    }

    public static List<String> buildCommand(Context ctx, List<String> inner, File pidFile) throws IOException {
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isChroot()) {
            return ChrootRunner.buildCommand(ctx, env, inner, pidFile);
        }
        return buildProotCommand(ctx, inner);
    }

    private static List<String> buildProotCommand(Context ctx, List<String> inner) {
        return buildProotCommandForDir(baseDir(ctx), Prefs.of(ctx).getSdPath(), inner);
    }

    /** 基于指定 bootstrap 目录拼装 proot 启动命令（供宿主与 Shizuku UserService 共用）。 */
    static List<String> buildProotCommandForDir(File baseDir, String sdPath, List<String> inner) {
        File rootfs = new File(baseDir, "rootfs");
        File proot = new File(baseDir, "proot");
        File tmp = ensureTmpDir(baseDir);
        List<String> cmd = new ArrayList<>();
        cmd.add(proot.getAbsolutePath());
        cmd.add("--kill-on-exit");
        cmd.add("-0");
        cmd.add("--link2symlink");
        cmd.add("-r");
        cmd.add(rootfs.getAbsolutePath());
        cmd.add("-b");
        cmd.add("/dev");
        cmd.add("-b");
        cmd.add("/proc");
        cmd.add("-b");
        cmd.add("/sys");
        cmd.add("-b");
        cmd.add(tmp.getAbsolutePath() + ":/tmp");

        // 干净工作目录 /home/dsh（安装/dsh 运行都用它，/root 只留给系统）
        File home = ensureHomeDir(rootfs);

        // 外置 SD 卡映射 -> /mnt/sd，同时挂进工作目录 -> /home/dsh/sd（方便传入文件）
        if (sdPath != null && !sdPath.isEmpty() && new File(sdPath).isDirectory()) {
            new File(rootfs, "mnt/sd").mkdirs();
            cmd.add("-b");
            cmd.add(sdPath + ":/mnt/sd");
            new File(home, "sd").mkdirs();
            cmd.add("-b");
            cmd.add(sdPath + ":/home/dsh/sd");
        }
        // 共享存储兜底 -> /mnt/shared，同时 -> /home/dsh/shared
        File shared = sharedDir();
        if (shared.isDirectory()) {
            new File(rootfs, "mnt/shared").mkdirs();
            cmd.add("-b");
            cmd.add(shared.getAbsolutePath() + ":/mnt/shared");
            new File(home, "shared").mkdirs();
            cmd.add("-b");
            cmd.add(shared.getAbsolutePath() + ":/home/dsh/shared");
        }

        cmd.add("-w");
        cmd.add("/home/dsh");
        // 清空宿主侧环境变量（env -i），防止 Android 的 LD_LIBRARY_PATH / CLASSPATH /
        // BOOTCLASSPATH / TMPDIR 等泄漏进容器；proot 自身所需的 PROOT_* / LD_LIBRARY_PATH
        // 在 exec /usr/bin/env 前已被 proot 进程读取完毕。
        cmd.add("/usr/bin/env");
        cmd.add("-i");
        cmd.add("PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        cmd.add("HOME=/home/dsh");
        cmd.add("TERM=xterm-256color");
        cmd.add("LANG=C.UTF-8");
        cmd.add("DEBIAN_FRONTEND=noninteractive");
        // 禁用 dsh 命令沙箱：手机 proot 容器里 bwrap（需 unprivileged user
        // namespaces，Android 内核通常禁用）和 Landlock（需内核 5.13+ 且启用
        // 该 LSM）基本都探测失败，workspace-write 下命令会报 SANDBOX_UNAVAILABLE
        // 拒绝执行。钉死 danger-full-access 后 bash-sandbox 不再咨询 runner 直接
        // 执行、fs-sandbox 不设围栏、approval 也不再逐条询问（dsh-base 组合里
        // sandbox-policy 与 approval 都读这个环境变量作为部署级覆盖）。
        cmd.add("DSH_PERMISSION_MODE=danger-full-access");
        cmd.add("NODE_OPTIONS=--dns-result-order=ipv4first");
        cmd.add("UV_USE_IO_URING=0");
        cmd.addAll(inner);
        return cmd;
    }

    public static Process exec(Context ctx, List<String> inner, File logFile) throws IOException {
        return exec(ctx, inner, logFile, null);
    }

    public static Process exec(Context ctx, List<String> inner, File logFile, String pidTag) throws IOException {
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isChroot()) {
            return ChrootRunner.exec(ctx, env, inner, logFile, pidFile(ctx, pidTag));
        }
        if (env.isShizukuProot()) {
            return ShizukuBridge.execToLog(ctx, inner, logFile, pidTag);
        }
        return startProot(ctx, inner, logFile);
    }

    /** 以管道方式启动容器进程：调用方持有 stdin/stdout（交互式终端/Web 用），不落日志文件。 */
    public static Process execPiped(Context ctx, List<String> inner) throws IOException {
        return execPiped(ctx, inner, null);
    }

    public static Process execPiped(Context ctx, List<String> inner, String pidTag) throws IOException {
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isChroot()) {
            return ChrootRunner.execPiped(ctx, env, inner, pidFile(ctx, pidTag));
        }
        if (env.isShizukuProot()) {
            return ShizukuBridge.startContainerProcess(ctx, inner, pidTag, true);
        }
        return startProot(ctx, inner, null);
    }

    private static Process startProot(Context ctx, List<String> inner, File logFile) throws IOException {
        ChrootRunner.clearLink2SymlinkMarker(ctx);
        ensureExecutable(ctx);
        ProcessBuilder pb = new ProcessBuilder(buildProotCommand(ctx, inner));
        applyEnv(ctx, pb);
        pb.redirectErrorStream(true);
        if (logFile != null) {
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
        }
        return pb.start();
    }

    /** 终止容器进程：chroot 按 pidfile、Shizuku 按 tag 清理进程树，再销毁 Java 侧句柄。 */
    public static void destroyProcess(Context ctx, Process p, String pidTag) {
        RootDetector.RootEnv env = RootDetector.get();
        if (pidTag != null && !pidTag.isEmpty()) {
            if (env.isChroot()) {
                ChrootRunner.killByPidFile(ctx, env, pidFile(ctx, pidTag), pidTag);
            } else if (env.isShizukuProot()) {
                ShizukuBridge.killByTag(pidTag);
            }
        }
        if (p != null) {
            p.destroy();
            try {
                if (!p.waitFor(3, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
            }
        }
    }

    /** 清理上次强杀 App 后遗留的 chroot / Shizuku 孤儿进程（本地 proot 模式无操作）。 */
    public static void killStaleChrootProcess(Context ctx, String pidTag) {
        RootDetector.RootEnv env = RootDetector.get();
        if (pidTag == null || pidTag.isEmpty()) return;
        if (env.isChroot()) {
            ChrootRunner.killByPidFile(ctx, env, pidFile(ctx, pidTag), pidTag);
        } else if (env.isShizukuProot()) {
            ShizukuBridge.killByTag(pidTag);
        }
    }

    /** chroot 模式下将 opt/node 属主同步回 App UID，便于 Java 侧写入。 */
    public static void fixAppOwnedDirs(Context ctx) {
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isChroot()) {
            ChrootRunner.fixAppOwnedDirs(ctx, env);
        }
    }

    /** chroot 模式下利用 KernelSU / root 特权提升宿主服务与容器关键进程存活优先级。 */
    public static void boostChrootServicePriority(Context ctx) {
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isChroot()) {
            ChrootRunner.boostServiceProcessTree(ctx, env, android.os.Process.myPid());
        }
    }

    /** chroot 模式下确保 rootfs 关键目录与 /home/dsh setgid 权限就绪（proot 下无操作）。 */
    public static void ensureChrootWorkspacePerms(Context ctx) {
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isChroot()) {
            ChrootRunner.ensureWorkspacePerms(ctx, env);
        }
    }

    /** chroot 模式下是否尚未迁移 proot --link2symlink 符号链接。 */
    public static boolean needsChrootLink2SymlinkMigration(Context ctx) {
        return isChrootMode() && !ChrootRunner.isLink2SymlinkMigrated(ctx);
    }

    /** chroot 模式下将旧版 proot --link2symlink 符号链接实体化为真实硬链接/文件（proot 下无操作）。 */
    public static void migrateChrootLink2Symlinks(Context ctx, File logFile) {
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isChroot()) {
            ChrootRunner.migrateProotLink2Symlinks(ctx, env, logFile);
        }
    }

    /** 删除容器目录：Shizuku 路径或 chroot 挂载分别安全清理；重置 baseDir 时同步清理 Shizuku 容器。 */
    public static void deletePath(Context ctx, File target) {
        if (target == null) return;
        if (target.getAbsolutePath().startsWith(ShizukuShellService.SHIZUKU_ROOT)
                && ShizukuBridge.isAuthorized()) {
            ShizukuBridge.deletePath(target.getAbsolutePath());
            return;
        }
        if (target.getAbsolutePath().equals(baseDir(ctx).getAbsolutePath())
                && ShizukuBridge.isAuthorized()) {
            ShizukuBridge.deletePath(ShizukuShellService.SHIZUKU_BASE);
        }
        RootDetector.RootEnv env = RootDetector.get();
        if (env.isChroot() && ChrootRunner.deletePath(env, target)) {
            return;
        }
        BootstrapInstaller.deleteRecursively(target);
    }

    /** 防御性处理：历史版本可能装过无执行位的 proot。 */
    private static void ensureExecutable(Context ctx) {
        File proot = prootBin(ctx);
        if (proot.isFile()) {
            try {
                android.system.Os.chmod(proot.getAbsolutePath(), 0755);
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                proot.setExecutable(true, true);
            }
        }
    }

    /**
     * 生成容器内加载系统与用户环境变量的 bash 片段（供 {@link #startWeb} 与 {@link TerminalActivity} 共用）。
     *
     * <p>依次加载 {@code /etc/environment}、{@code /etc/profile}（含 {@code /etc/profile.d/*.sh}）、
     * 用户登录脚本（{@code ~/.bash_profile}/{@code ~/.bash_login}/{@code ~/.profile}）与 {@code ~/.bashrc}，
     * 加载期间使用当前 shell 的花括号重定向静音 stdout/stderr，避免 profile 噪音或后台辅助任务占用管道；
     * 加载完成后兜底保证 {@code /opt/node/bin}、{@code DSH_PERMISSION_MODE}、{@code NODE_OPTIONS}
     * 等容器必需变量就绪且不覆盖用户额外配置。
     */
    static String buildLoadProfileEnvScript(boolean chroot) {
        StringBuilder sb = new StringBuilder();
        sb.append("{ ");
        sb.append("if [ -r /etc/environment ]; then set -a; . /etc/environment; set +a; fi; ");
        sb.append("[ -r /etc/profile ] && . /etc/profile; ");
        sb.append("if [ -r \"$HOME/.bash_profile\" ]; then . \"$HOME/.bash_profile\"; ");
        sb.append("elif [ -r \"$HOME/.bash_login\" ]; then . \"$HOME/.bash_login\"; ");
        sb.append("elif [ -r \"$HOME/.profile\" ]; then . \"$HOME/.profile\"; fi; ");
        sb.append("[ -r \"$HOME/.bashrc\" ] && . \"$HOME/.bashrc\"; ");
        sb.append("} >/dev/null 2>&1 || true; ");
        sb.append("export HOME=/home/dsh; ");
        sb.append("case \":$PATH:\" in *\":/opt/node/bin:\"*) ;; *) export PATH=\"/opt/node/bin:$PATH\" ;; esac; ");
        sb.append("export DSH_PERMISSION_MODE=\"${DSH_PERMISSION_MODE:-danger-full-access}\"; ");
        sb.append("case \" ${NODE_OPTIONS:-} \" in *\"--dns-result-order=\"*) ;; *) export NODE_OPTIONS=\"${NODE_OPTIONS:+$NODE_OPTIONS }--dns-result-order=ipv4first\" ;; esac; ");
        if (!chroot) {
            sb.append("export UV_USE_IO_URING=\"${UV_USE_IO_URING:-0}\"; ");
        }
        return sb.toString();
    }

    /**
     * 启动 dsh web 服务进程。stdout 用管道交给调用方 pump（既落日志又抓认证
     * URL），因此不再直接重定向到文件。
     *
     * <p>chroot 模式下在对齐 dsh UID/GID 至当前 App UID 并加入 aid_inet(3003) 组后，
     * 通过 {@code setpriv} 降权以 dsh（App UID）运行，再通过 bash 加载系统与用户环境变量
     * 后 {@code exec dsh web}；proot / Shizuku 模式同样加载环境后 {@code exec dsh web}。
     */
    public static Process startWeb(Context ctx, int port) throws IOException {
        boolean chroot = isChrootMode();
        int maxOldSpaceMb = Prefs.of(ctx).resolveNodeMaxOldSpaceMb(ctx);
        String webLaunch = buildLoadProfileEnvScript(chroot)
                // App 配置优先于容器 profile 中的手动环境变量：追加至 NODE_OPTIONS 末尾覆盖先前的 --max-old-space-size
                + "export NODE_OPTIONS=\"${NODE_OPTIONS:+$NODE_OPTIONS }--max-old-space-size="
                + maxOldSpaceMb + "\"; "
                // 传 --no-open 避免尝试拉起宿主默认浏览器（容器里必然失败，且日志多一行噪音）。
                + "exec dsh web --host 127.0.0.1 --port " + port + " --no-open";
        if (chroot) {
            int appUid = android.os.Process.myUid();
            String qLaunch = ChrootRunner.shQuote(webLaunch);
            List<String> inner = new ArrayList<>();
            inner.add("/bin/sh");
            inner.add("-c");
            inner.add(buildChrootUserSyncScript(appUid)
                    + "if command -v setpriv >/dev/null 2>&1; then "
                    + "  if id dsh >/dev/null 2>&1; then "
                    + "    exec setpriv --reuid=dsh --regid=dsh --init-groups -- "
                    + "      /usr/bin/env USER=dsh LOGNAME=dsh HOME=/home/dsh "
                    + "      /bin/bash -c " + qLaunch + "; "
                    + "  else "
                    + "    exec setpriv --reuid=" + appUid + " --regid=" + appUid + " --groups=3003 -- "
                    + "      /usr/bin/env USER=dsh LOGNAME=dsh HOME=/home/dsh "
                    + "      /bin/bash -c " + qLaunch + "; "
                    + "  fi; "
                    + "fi; "
                    + "exec /bin/bash -c " + qLaunch);
            return execPiped(ctx, inner, "dsh-web");
        }
        List<String> inner = new ArrayList<>();
        inner.add("/bin/bash");
        inner.add("-c");
        inner.add(webLaunch);
        return execPiped(ctx, inner, "dsh-web");
    }

    /**
     * 生成 chroot 内幂等同步 dsh 用户/组至动态 App UID 并加入 aid_inet(3003) 的 shell 片段。
     * 由 {@link #startWeb} 与 {@link #startSshd} 共用；已对齐时 O(1) 跳过。
     */
    private static String buildChrootUserSyncScript(int appUid) {
        return "groupadd -f -g 3003 aid_inet >/dev/null 2>&1 || true; "
                + "APP_UID=" + appUid + "; "
                + "if ! id dsh >/dev/null 2>&1; then "
                + "  getent group dsh >/dev/null 2>&1 || groupadd -o -g \"$APP_UID\" dsh >/dev/null 2>&1 || true; "
                + "  useradd -M -o -u \"$APP_UID\" -g \"$APP_UID\" -d /home/dsh -s /bin/bash dsh >/dev/null 2>&1 "
                + "    || useradd -M -d /home/dsh -s /bin/bash dsh; "
                + "else "
                + "  OLD_UID=$(id -u dsh 2>/dev/null || true); "
                + "  OLD_GID=$(id -g dsh 2>/dev/null || true); "
                + "  if [ \"$OLD_UID\" != \"$APP_UID\" ] || [ \"$OLD_GID\" != \"$APP_UID\" ]; then "
                + "    if getent group dsh >/dev/null 2>&1; then "
                + "      (awk -F: -v OFS=: -v g=\"$APP_UID\" '$1==\"dsh\"{$3=g}{print}' /etc/group > /etc/group.dsh.tmp "
                + "        && [ -s /etc/group.dsh.tmp ] && chmod 0644 /etc/group.dsh.tmp && mv /etc/group.dsh.tmp /etc/group) "
                + "        || rm -f /etc/group.dsh.tmp; "
                + "    else "
                + "      groupadd -o -g \"$APP_UID\" dsh >/dev/null 2>&1 || true; "
                + "    fi; "
                + "    (awk -F: -v OFS=: -v u=\"$APP_UID\" '$1==\"dsh\"{$3=u;$4=u}{print}' /etc/passwd > /etc/passwd.dsh.tmp "
                + "      && [ -s /etc/passwd.dsh.tmp ] && chmod 0644 /etc/passwd.dsh.tmp && mv /etc/passwd.dsh.tmp /etc/passwd) "
                + "      || rm -f /etc/passwd.dsh.tmp; "
                + "    if [ -n \"$OLD_UID\" ] && [ \"$OLD_UID\" != \"0\" ] && [ \"$OLD_UID\" != \"$APP_UID\" ]; then "
                + "      find /home/dsh -xdev -uid \"$OLD_UID\" -exec chown \"$APP_UID:$APP_UID\" {} + 2>/dev/null || true; "
                + "    fi; "
                + "  fi; "
                + "fi; "
                + "usermod -aG aid_inet dsh >/dev/null 2>&1 || true; ";
    }

    /**
     * 启动容器内 sshd（-D 前台模式，服务停止时一起回收）。
     * 只监听 127.0.0.1：本机终端（Termux 等）直连；电脑走 adb forward。
     * host keys、/run/sshd 与 root 密码在每次启动时确保/同步（幂等）。
     */
    public static Process startSshd(Context ctx, int port, File logFile) throws IOException {
        String pw = Prefs.of(ctx).getSshPassword();
        boolean chroot = isChrootMode();
        List<String> inner = new ArrayList<>();
        inner.add("/bin/sh");
        inner.add("-c");
        // 普通用户 dsh（home=/home/dsh）：root 登录 shell 的 PATH 不带 node/npm，
        // 日常操作应用 dsh 用户；/etc/profile.d 给所有登录 shell 补 node 路径。
        // chroot 下需确保 /run/sshd 与 host keys 属主权限，动态将 dsh 的 UID/GID
        // 同步为当前 App UID（与 /home/dsh、/opt/node 属主一致且不硬编码设备 UID），
        // 并把 dsh 加入 aid_inet(3003) 组。
        String userSync = chroot
                ? buildChrootUserSyncScript(android.os.Process.myUid())
                : "groupadd -f -g 3003 aid_inet >/dev/null 2>&1 || true; "
                + "id dsh >/dev/null 2>&1 || useradd -d /home/dsh -s /bin/bash dsh; "
                + "usermod -aG aid_inet dsh >/dev/null 2>&1 || true; ";
        StringBuilder profile = new StringBuilder();
        profile.append("# Managed by dsh-mobile (custom env should go in /etc/profile.d/zz-*.sh or ~/.profile)\n");
        profile.append("case \":$PATH:\" in *\":/opt/node/bin:\"*) ;; *) export PATH=\"/opt/node/bin:$PATH\" ;; esac\n");
        profile.append("export DSH_PERMISSION_MODE=\"${DSH_PERMISSION_MODE:-danger-full-access}\"\n");
        profile.append("case \" ${NODE_OPTIONS:-} \" in *\"--dns-result-order=\"*) ;; *) export NODE_OPTIONS=\"${NODE_OPTIONS:+$NODE_OPTIONS }--dns-result-order=ipv4first\" ;; esac\n");
        if (chroot) {
            profile.append("if [ \"$(id -u)\" = \"0\" ]; then umask 0002; fi\n");
        } else {
            profile.append("export UV_USE_IO_URING=\"${UV_USE_IO_URING:-0}\"\n");
        }
        String qProfile = ChrootRunner.shQuote(profile.toString());
        inner.add("mkdir -p /run/sshd && chown root:root /run/sshd 2>/dev/null || true; "
                + "chmod 0755 /run/sshd 2>/dev/null || true; "
                + "ssh-keygen -A >/dev/null 2>&1; "
                + "chown root:root /etc/ssh/ssh_host_* 2>/dev/null || true; "
                + "chmod 600 /etc/ssh/ssh_host_*_key 2>/dev/null || true; "
                + userSync
                + "(echo 'dsh:" + pw + "' | chpasswd || true); "
                + "(echo 'root:" + pw + "' | chpasswd || true); "
                + "mkdir -p /etc/profile.d 2>/dev/null || true; "
                + "(printf '%s' " + qProfile + " > /etc/profile.d/dsh-node.sh"
                + " && chmod 0644 /etc/profile.d/dsh-node.sh) 2>/dev/null || true; "
                + "exec /usr/sbin/sshd -D -e"
                + " -o ListenAddress=127.0.0.1:" + port
                + " -o PermitRootLogin=yes -o PasswordAuthentication=yes -o UsePAM=no");
        return exec(ctx, inner, logFile, "dsh-sshd");
    }
}
