package com.dshmobile.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 基于 root（优先 KernelSU）的真 chroot 容器执行引擎。
 *
 * <p>核心设计：
 * <ul>
 *   <li>通过固定脚本 {@code bootstrap/chroot-exec.sh} 接收位置参数，避免 {@code su -c}
 *       + {@code unshare -m} + 容器命令多层嵌套引号出错。</li>
 *   <li>优先使用 {@code su -M}（KernelSU mount-master）进入全局挂载命名空间，再通过
 *       {@code unshare -m} + {@code mount --make-rslave /} 建立进程私有挂载命名空间：
 *       容器进程退出后由内核自动回收全部 bind mount，绝不泄漏回宿主。</li>
 *   <li>为容器内绑定 {@code /dev}、{@code /dev/pts}、{@code /dev/shm}、{@code /proc}、
 *       {@code /sys}、{@code /tmp}、SD 卡与共享目录，支持 PTY（sshd / node-pty）。</li>
 *   <li>通过 {@code exec} 链保持 PID 一致，配合 pidfile 可在停止服务时精准回收 root 子进程。</li>
 * </ul>
 */
public final class ChrootRunner {

    private static final String SCRIPT_NAME = "chroot-exec.sh";
    private static final String MIGRATE_L2S_SCRIPT_NAME = "dsh-migrate-l2s.cjs";
    private static final String L2S_MARKER_NAME = ".l2s-migrated";
    /** 服务常驻关键进程（dsh web / sshd）保护目标 OOM 分值，避开 Android LMKD 后台查杀区间。 */
    static final int SERVICE_OOM_SCORE_ADJ = -900;
    /** 宿主 App 进程保护目标 OOM 分值：略低于容器主进程，降低服务进程树被连带收回概率。 */
    static final int APP_OOM_SCORE_ADJ = -800;

    /**
     * 将旧版 proot --link2symlink 产生的宿主绝对路径/二跳 .l2s.* 符号链接在真 chroot 内
     * 实体化为真实硬链接/普通文件。
     *
     * <p>必须先全局扫描全部分区根目录再修改，否则跨目录引用（如 profiles/web/node_modules
     * 与 .local/share/pnpm/store、attachments/v1/objects 与 tmp）会被提前移走 backing 文件。
     */
    static final String MIGRATE_L2S_SCRIPT =
            "'use strict';\n"
                    + "const fs = require('fs');\n"
                    + "const path = require('path');\n"
                    + "const rawPrefix = (process.argv[2] || '').replace(/\\/+$/, '');\n"
                    + "if (!rawPrefix || !rawPrefix.startsWith('/')) process.exit(0);\n"
                    + "const scanRoots = process.argv.length > 3\n"
                    + "  ? process.argv.slice(3)\n"
                    + "  : ['/home/dsh', '/opt/node', '/usr', '/var', '/etc'];\n"
                    + "const prefixes = [rawPrefix];\n"
                    + "if (rawPrefix.startsWith('/data/user/0/')) {\n"
                    + "  prefixes.push('/data/data/' + rawPrefix.slice('/data/user/0/'.length));\n"
                    + "} else if (rawPrefix.startsWith('/data/data/')) {\n"
                    + "  prefixes.push('/data/user/0/' + rawPrefix.slice('/data/data/'.length));\n"
                    + "}\n"
                    + "function stripPrefix(target) {\n"
                    + "  for (const p of prefixes) {\n"
                    + "    if (target === p) return '/';\n"
                    + "    if (target.startsWith(p + '/')) return target.slice(p.length);\n"
                    + "  }\n"
                    + "  return null;\n"
                    + "}\n"
                    + "function isL2sTarget(target) {\n"
                    + "  return stripPrefix(target) !== null\n"
                    + "    || target.includes('/.l2s.')\n"
                    + "    || path.basename(target).startsWith('.l2s.');\n"
                    + "}\n"
                    + "function resolveStep(linkPath, target) {\n"
                    + "  const stripped = stripPrefix(target);\n"
                    + "  if (stripped !== null) return path.normalize(stripped);\n"
                    + "  if (target.startsWith('/')) return path.normalize(target);\n"
                    + "  return path.resolve(path.dirname(linkPath), target);\n"
                    + "}\n"
                    + "const SKIP_PATHS = new Set([\n"
                    + "  '/home/dsh/sd', '/home/dsh/shared', '/dev', '/proc', '/sys', '/mnt', '/tmp',\n"
                    + "]);\n"
                    + "let rootDev;\n"
                    + "try {\n"
                    + "  rootDev = fs.lstatSync(process.argv.length > 3 ? scanRoots[0] : '/').dev;\n"
                    + "} catch (_) {\n"
                    + "  process.exit(0);\n"
                    + "}\n"
                    + "const byBacking = new Map();\n"
                    + "const metaLinks = [];\n"
                    + "let unresolved = 0;\n"
                    + "function resolveBacking(startLink, firstTarget) {\n"
                    + "  let cur = resolveStep(startLink, firstTarget);\n"
                    + "  for (let hop = 0; hop < 8; hop++) {\n"
                    + "    let st;\n"
                    + "    try { st = fs.lstatSync(cur); } catch (_) { return null; }\n"
                    + "    if (st.isSymbolicLink()) {\n"
                    + "      let nextTarget;\n"
                    + "      try { nextTarget = fs.readlinkSync(cur); } catch (_) { return null; }\n"
                    + "      cur = resolveStep(cur, nextTarget);\n"
                    + "      continue;\n"
                    + "    }\n"
                    + "    if (st.isFile() && st.dev === rootDev) return cur;\n"
                    + "    return null;\n"
                    + "  }\n"
                    + "  return null;\n"
                    + "}\n"
                    + "const stack = [];\n"
                    + "for (const r of scanRoots) {\n"
                    + "  try {\n"
                    + "    const st = fs.lstatSync(r);\n"
                    + "    if (st.isDirectory() && st.dev === rootDev) stack.push(r);\n"
                    + "  } catch (_) {}\n"
                    + "}\n"
                    + "while (stack.length > 0) {\n"
                    + "  const dir = stack.pop();\n"
                    + "  if (SKIP_PATHS.has(dir)) continue;\n"
                    + "  let entries;\n"
                    + "  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { continue; }\n"
                    + "  for (const ent of entries) {\n"
                    + "    const full = dir === '/' ? '/' + ent.name : dir + '/' + ent.name;\n"
                    + "    if (ent.isDirectory()) {\n"
                    + "      if (SKIP_PATHS.has(full)) continue;\n"
                    + "      try {\n"
                    + "        if (fs.lstatSync(full).dev === rootDev) stack.push(full);\n"
                    + "      } catch (_) {}\n"
                    + "    } else if (ent.isSymbolicLink()) {\n"
                    + "      let target;\n"
                    + "      try { target = fs.readlinkSync(full); } catch (_) { continue; }\n"
                    + "      const isMeta = ent.name.startsWith('.l2s.');\n"
                    + "      if (!isMeta && !isL2sTarget(target)) continue;\n"
                    + "      const backing = resolveBacking(full, target);\n"
                    + "      if (!backing) { unresolved++; continue; }\n"
                    + "      if (isMeta) {\n"
                    + "        metaLinks.push({ linkPath: full, backingPath: backing });\n"
                    + "      } else {\n"
                    + "        let arr = byBacking.get(backing);\n"
                    + "        if (!arr) { arr = []; byBacking.set(backing, arr); }\n"
                    + "        arr.push(full);\n"
                    + "      }\n"
                    + "    }\n"
                    + "  }\n"
                    + "}\n"
                    + "let seq = 0, linked = 0, copied = 0, renamed = 0, errors = 0;\n"
                    + "const migratedBackings = new Set();\n"
                    + "function linkOrCopyReplace(backing, dest, st) {\n"
                    + "  const tmp = path.join(path.dirname(dest), '.dsh-l2s-tmp-' + process.pid + '-' + (seq++));\n"
                    + "  try {\n"
                    + "    try {\n"
                    + "      fs.linkSync(backing, tmp);\n"
                    + "      linked++;\n"
                    + "    } catch (_) {\n"
                    + "      fs.copyFileSync(backing, tmp);\n"
                    + "      try { fs.chmodSync(tmp, st.mode & 0o7777); } catch (_) {}\n"
                    + "      try { fs.chownSync(tmp, st.uid, st.gid); } catch (_) {}\n"
                    + "      try { fs.utimesSync(tmp, st.atime, st.mtime); } catch (_) {}\n"
                    + "      copied++;\n"
                    + "    }\n"
                    + "    fs.renameSync(tmp, dest);\n"
                    + "    return true;\n"
                    + "  } catch (_) {\n"
                    + "    try { fs.unlinkSync(tmp); } catch (_) {}\n"
                    + "    errors++;\n"
                    + "    return false;\n"
                    + "  }\n"
                    + "}\n"
                    + "for (const [backing, realPaths] of byBacking.entries()) {\n"
                    + "  let st;\n"
                    + "  try {\n"
                    + "    st = fs.lstatSync(backing);\n"
                    + "    if (!st.isFile()) continue;\n"
                    + "  } catch (_) {\n"
                    + "    unresolved += realPaths.length;\n"
                    + "    continue;\n"
                    + "  }\n"
                    + "  let allOk = true;\n"
                    + "  for (let i = 1; i < realPaths.length; i++) {\n"
                    + "    if (!linkOrCopyReplace(backing, realPaths[i], st)) allOk = false;\n"
                    + "  }\n"
                    + "  const first = realPaths[0];\n"
                    + "  if (allOk && path.basename(backing).startsWith('.l2s.')) {\n"
                    + "    try {\n"
                    + "      fs.renameSync(backing, first);\n"
                    + "      renamed++;\n"
                    + "    } catch (_) {\n"
                    + "      if (linkOrCopyReplace(backing, first, st)) {\n"
                    + "        try { fs.unlinkSync(backing); } catch (_) {}\n"
                    + "      } else {\n"
                    + "        allOk = false;\n"
                    + "      }\n"
                    + "    }\n"
                    + "  } else {\n"
                    + "    if (!linkOrCopyReplace(backing, first, st)) allOk = false;\n"
                    + "  }\n"
                    + "  if (allOk) migratedBackings.add(backing);\n"
                    + "}\n"
                    + "let metaRemoved = 0;\n"
                    + "for (const m of metaLinks) {\n"
                    + "  if (!migratedBackings.has(m.backingPath)) continue;\n"
                    + "  try { fs.unlinkSync(m.linkPath); metaRemoved++; } catch (_) {}\n"
                    + "}\n"
                    + "console.log('[l2s-migrate] groups=' + byBacking.size + ' linked=' + linked\n"
                    + "  + ' copied=' + copied + ' renamed=' + renamed + ' metaRemoved=' + metaRemoved\n"
                    + "  + ' unresolved=' + unresolved + ' errors=' + errors);\n"
                    + "if (errors > 0) process.exit(1);\n";

    static final String CHROOT_EXEC_SCRIPT =
            "#!/system/bin/sh\n"
                    + "export PATH=/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:/sbin:/system/bin:/system/xbin:/vendor/bin:$PATH\n"
                    + "ROOTFS=\"$1\"; shift\n"
                    + "HOST_TMP=\"$1\"; shift\n"
                    + "SD_DIR=\"$1\"; shift\n"
                    + "SHARED_DIR=\"$1\"; shift\n"
                    + "PID_FILE=\"$1\"; shift\n"
                    + "BB=\"$1\"; shift\n"
                    + "RSLAVE=\"$1\"; shift\n"
                    + "HAS_UNSHARE=\"$1\"; shift\n"
                    + "[ \"$1\" = \"--\" ] && shift\n"
                    + "\n"
                    + "if [ \"$HAS_UNSHARE\" = \"1\" ] && [ \"$DSH_IN_NS\" != \"1\" ]; then\n"
                    + "  export DSH_IN_NS=1\n"
                    + "  case \"$RSLAVE\" in\n"
                    + "    bb:*) exec \"$BB\" unshare -m sh \"$0\" \"$ROOTFS\" \"$HOST_TMP\" \"$SD_DIR\" \"$SHARED_DIR\" \"$PID_FILE\" \"$BB\" \"$RSLAVE\" \"$HAS_UNSHARE\" -- \"$@\" ;;\n"
                    + "    *) exec unshare -m sh \"$0\" \"$ROOTFS\" \"$HOST_TMP\" \"$SD_DIR\" \"$SHARED_DIR\" \"$PID_FILE\" \"$BB\" \"$RSLAVE\" \"$HAS_UNSHARE\" -- \"$@\" ;;\n"
                    + "  esac\n"
                    + "fi\n"
                    + "\n"
                    + "do_mount() {\n"
                    + "  if [ -n \"$BB\" ]; then\n"
                    + "    \"$BB\" mount \"$@\" 2>/dev/null || mount \"$@\"\n"
                    + "  else\n"
                    + "    mount \"$@\"\n"
                    + "  fi\n"
                    + "}\n"
                    + "\n"
                    + "if [ \"$HAS_UNSHARE\" = \"1\" ]; then\n"
                    + "  case \"$RSLAVE\" in\n"
                    + "    bb:--make-rslave) \"$BB\" mount --make-rslave / 2>/dev/null || true ;;\n"
                    + "    bb:--make-rprivate) \"$BB\" mount --make-rprivate / 2>/dev/null || true ;;\n"
                    + "    sys:--make-rslave) mount --make-rslave / 2>/dev/null || true ;;\n"
                    + "    sys:-o_rslave) mount -o rslave / 2>/dev/null || true ;;\n"
                    + "    sys:--make-rprivate) mount --make-rprivate / 2>/dev/null || true ;;\n"
                    + "  esac\n"
                    + "fi\n"
                    + "\n"
                    + "is_mounted() {\n"
                    + "  grep -qF \" $1 \" /proc/mounts 2>/dev/null\n"
                    + "}\n"
                    + "\n"
                    + "bind_mount() {\n"
                    + "  SRC=\"$1\"; DST=\"$2\"\n"
                    + "  [ -e \"$SRC\" ] || return 0\n"
                    + "  mkdir -p \"$DST\" 2>/dev/null || true\n"
                    + "  if [ \"$HAS_UNSHARE\" = \"1\" ] || ! is_mounted \"$DST\"; then\n"
                    + "    do_mount --bind \"$SRC\" \"$DST\" 2>/dev/null || true\n"
                    + "  fi\n"
                    + "}\n"
                    + "\n"
                    + "mkdir -p \"$ROOTFS/dev\" \"$ROOTFS/proc\" \"$ROOTFS/sys\" \"$ROOTFS/tmp\" \"$ROOTFS/home/dsh\" 2>/dev/null || true\n"
                    + "bind_mount /dev \"$ROOTFS/dev\"\n"
                    + "mkdir -p \"$ROOTFS/dev/pts\" \"$ROOTFS/dev/shm\" 2>/dev/null || true\n"
                    + "if [ \"$HAS_UNSHARE\" = \"1\" ] || ! is_mounted \"$ROOTFS/dev/pts\"; then\n"
                    + "  do_mount --bind /dev/pts \"$ROOTFS/dev/pts\" 2>/dev/null || do_mount -t devpts -o gid=5,mode=620,ptmxmode=666 devpts \"$ROOTFS/dev/pts\" 2>/dev/null || true\n"
                    + "fi\n"
                    + "if [ \"$HAS_UNSHARE\" = \"1\" ] || ! is_mounted \"$ROOTFS/dev/shm\"; then\n"
                    + "  do_mount -t tmpfs -o mode=1777 tmpfs \"$ROOTFS/dev/shm\" 2>/dev/null || true\n"
                    + "fi\n"
                    + "bind_mount /proc \"$ROOTFS/proc\"\n"
                    + "bind_mount /sys \"$ROOTFS/sys\"\n"
                    + "bind_mount \"$HOST_TMP\" \"$ROOTFS/tmp\"\n"
                    + "\n"
                    + "if [ -n \"$SD_DIR\" ] && [ -d \"$SD_DIR\" ]; then\n"
                    + "  bind_mount \"$SD_DIR\" \"$ROOTFS/mnt/sd\"\n"
                    + "  bind_mount \"$SD_DIR\" \"$ROOTFS/home/dsh/sd\"\n"
                    + "fi\n"
                    + "\n"
                    + "SRC_SHARED=\"\"\n"
                    + "if [ -n \"$SHARED_DIR\" ] && [ -d \"$SHARED_DIR\" ]; then\n"
                    + "  SRC_SHARED=\"$SHARED_DIR\"\n"
                    + "elif [ -d /data/media/0/dsh-shared ]; then\n"
                    + "  SRC_SHARED=\"/data/media/0/dsh-shared\"\n"
                    + "fi\n"
                    + "if [ -n \"$SRC_SHARED\" ]; then\n"
                    + "  bind_mount \"$SRC_SHARED\" \"$ROOTFS/mnt/shared\"\n"
                    + "  bind_mount \"$SRC_SHARED\" \"$ROOTFS/home/dsh/shared\"\n"
                    + "fi\n"
                    + "\n"
                    + "if [ -n \"$PID_FILE\" ]; then\n"
                    + "  mkdir -p \"$(dirname \"$PID_FILE\")\" 2>/dev/null || true\n"
                    + "  echo \"$$\" > \"$PID_FILE\" 2>/dev/null || true\n"
                    + "  case \"$(basename \"$PID_FILE\")\" in\n"
                    + "    dsh-web.pid|dsh-sshd.pid)\n"
                    + "      printf '%s' '" + SERVICE_OOM_SCORE_ADJ + "' > \"/proc/$$/oom_score_adj\" 2>/dev/null || true\n"
                    + "      renice -n -5 -p \"$$\" >/dev/null 2>&1 || true\n"
                    + "      for cg_dir in /dev/memcg /dev/cpuctl /dev/cpuset /dev/freezer /sys/fs/cgroup/memory /sys/fs/cgroup/cpu /sys/fs/cgroup/freezer; do\n"
                    + "        [ -w \"$cg_dir/cgroup.procs\" ] && printf '%s' \"$$\" > \"$cg_dir/cgroup.procs\" 2>/dev/null || true\n"
                    + "        [ -w \"$cg_dir/tasks\" ] && printf '%s' \"$$\" > \"$cg_dir/tasks\" 2>/dev/null || true\n"
                    + "      done\n"
                    + "      for fg_dir in /dev/cpuctl/top-app /dev/cpuctl/foreground /dev/cpuset/top-app /dev/cpuset/foreground; do\n"
                    + "        [ -w \"$fg_dir/cgroup.procs\" ] && printf '%s' \"$$\" > \"$fg_dir/cgroup.procs\" 2>/dev/null || true\n"
                    + "      done\n"
                    + "      ;;\n"
                    + "  esac\n"
                    + "fi\n"
                    + "\n"
                    + "CHROOT_ENV=\"PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\"\n"
                    + "if [ -n \"$BB\" ] && \"$BB\" --list 2>/dev/null | grep -qx chroot; then\n"
                    + "  exec \"$BB\" chroot \"$ROOTFS\" /usr/bin/env -i \"$CHROOT_ENV\" HOME=/home/dsh TERM=xterm-256color LANG=C.UTF-8 DEBIAN_FRONTEND=noninteractive DSH_PERMISSION_MODE=danger-full-access NODE_OPTIONS=--dns-result-order=ipv4first /bin/sh -c 'umask 0002; cd /home/dsh 2>/dev/null || true; exec \"$@\"' _ \"$@\"\n"
                    + "else\n"
                    + "  exec chroot \"$ROOTFS\" /usr/bin/env -i \"$CHROOT_ENV\" HOME=/home/dsh TERM=xterm-256color LANG=C.UTF-8 DEBIAN_FRONTEND=noninteractive DSH_PERMISSION_MODE=danger-full-access NODE_OPTIONS=--dns-result-order=ipv4first /bin/sh -c 'umask 0002; cd /home/dsh 2>/dev/null || true; exec \"$@\"' _ \"$@\"\n"
                    + "fi\n";

    private ChrootRunner() {
    }

    /** 确保 bootstrap/chroot-exec.sh 已落盘且内容最新。 */
    public static File ensureScript(Context ctx) throws IOException {
        File base = ProotRunner.baseDir(ctx);
        //noinspection ResultOfMethodCallIgnored
        base.mkdirs();
        File script = new File(base, SCRIPT_NAME);
        byte[] want = CHROOT_EXEC_SCRIPT.getBytes(StandardCharsets.UTF_8);
        boolean needWrite = !script.isFile() || script.length() != want.length;
        if (!needWrite) {
            try {
                byte[] existing = Files.readAllBytes(script.toPath());
                needWrite = !Arrays.equals(existing, want);
            } catch (IOException e) {
                needWrite = true;
            }
        }
        if (needWrite) {
            Files.write(script.toPath(), want);
        }
        try {
            android.system.Os.chmod(script.getAbsolutePath(), 0700);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            script.setExecutable(true, true);
        }
        return script;
    }

    /** 组装经由 su/sudo 启动 chroot 容器的命令列表。 */
    public static List<String> buildCommand(Context ctx, RootDetector.RootEnv env,
                                            List<String> inner, File pidFile) throws IOException {
        File script = ensureScript(ctx);
        Prefs prefs = Prefs.of(ctx);
        File rootfs = ProotRunner.rootfsDir(ctx);
        File tmp = ProotRunner.tmpDir(ctx);
        File home = ProotRunner.homeDir(ctx);
        //noinspection ResultOfMethodCallIgnored
        home.mkdirs();

        String sd = prefs.getSdPath();
        if (sd == null || !new File(sd).isDirectory()) sd = "";
        File shared = ProotRunner.sharedDir();
        String sharedPath = shared.isDirectory() ? shared.getAbsolutePath() : "";
        String pidPath = pidFile == null ? "" : pidFile.getAbsolutePath();
        String bb = env.busyboxPath == null ? "" : env.busyboxPath;
        String rslave = env.rslaveSpec == null ? "" : env.rslaveSpec;
        String hasUnshare = env.hasUnshare ? "1" : "0";

        List<String> scriptArgs = new ArrayList<>();
        scriptArgs.add(script.getAbsolutePath());
        scriptArgs.add(rootfs.getAbsolutePath());
        scriptArgs.add(tmp.getAbsolutePath());
        scriptArgs.add(sd);
        scriptArgs.add(sharedPath);
        scriptArgs.add(pidPath);
        scriptArgs.add(bb);
        scriptArgs.add(rslave);
        scriptArgs.add(hasUnshare);
        scriptArgs.add("--");
        scriptArgs.addAll(inner);

        if (env.provider == RootDetector.Provider.SUDO) {
            List<String> cmd = new ArrayList<>();
            cmd.add(env.rootBin);
            cmd.add("-n");
            cmd.add("sh");
            cmd.addAll(scriptArgs);
            return cmd;
        }

        StringBuilder sb = new StringBuilder("exec sh");
        for (String arg : scriptArgs) {
            sb.append(' ').append(shQuote(arg));
        }
        return buildRootShellCommand(env, sb.toString());
    }

    private static List<String> buildRootShellCommand(RootDetector.RootEnv env, String script) {
        List<String> cmd = new ArrayList<>();
        cmd.add(env.rootBin);
        if (env.provider == RootDetector.Provider.SUDO) {
            cmd.add("-n");
            cmd.add("sh");
            cmd.add("-c");
            cmd.add(script);
        } else {
            if (env.mountMaster) cmd.add("-M");
            cmd.add("-c");
            cmd.add(script);
        }
        return cmd;
    }

    /**
     * 生成安全读取 /proc/&lt;pid&gt;/cmdline 的 shell 片段。
     * 优先使用 Android mksh 的 read -r -d ''（零 fork）；不支持时回退到
     * busybox tr，最后回退到 cat|tr，避免把 /proc 文件直接重定向给宿主 Toybox tr。
     */
    private static String buildReadCmdlineHelper(RootDetector.RootEnv env) {
        String bb = env != null && env.busyboxPath != null ? env.busyboxPath : "";
        StringBuilder sb = new StringBuilder();
        sb.append("BB=").append(shQuote(bb)).append('\n');
        sb.append("USE_READ_NUL=0\n");
        sb.append("if (printf 'a\\0b\\0' | { IFS= read -r -d '' _a && IFS= read -r -d '' _b && [ \"$_a\" = \"a\" ] && [ \"$_b\" = \"b\" ]; }) 2>/dev/null; then\n");
        sb.append("  USE_READ_NUL=1\n");
        sb.append("fi\n");
        sb.append("read_cmdline() {\n");
        sb.append("  CMD=\"\"\n");
        sb.append("  if [ \"$USE_READ_NUL\" = \"1\" ]; then\n");
        sb.append("    _arg=\"\"\n");
        sb.append("    while IFS= read -r -d '' _arg; do\n");
        sb.append("      CMD=\"${CMD:+$CMD }$_arg\"\n");
        sb.append("      _arg=\"\"\n");
        sb.append("    done 2>/dev/null < \"$1\"\n");
        sb.append("    [ -n \"$_arg\" ] && CMD=\"${CMD:+$CMD }$_arg\"\n");
        sb.append("  elif [ -n \"$BB\" ] && [ -x \"$BB\" ]; then\n");
        sb.append("    CMD=$(cat \"$1\" 2>/dev/null | \"$BB\" tr '\\0' ' ' 2>/dev/null)\n");
        sb.append("  else\n");
        sb.append("    CMD=$(cat \"$1\" 2>/dev/null | tr '\\0' ' ' 2>/dev/null)\n");
        sb.append("  fi\n");
        sb.append("}\n");
        return sb.toString();
    }

    public static Process exec(Context ctx, RootDetector.RootEnv env,
                               List<String> inner, File logFile, File pidFile) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(buildCommand(ctx, env, inner, pidFile));
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
        return pb.start();
    }

    public static Process execPiped(Context ctx, RootDetector.RootEnv env,
                                    List<String> inner, File pidFile) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(buildCommand(ctx, env, inner, pidFile));
        pb.redirectErrorStream(true);
        return pb.start();
    }

    /** 以 root 身份执行一段简短宿主维护脚本（有界超时，不抛异常）。 */
    public static boolean runRootShell(RootDetector.RootEnv env, String script, long timeoutMs) {
        if (env == null || !env.isChroot()) return false;
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(buildRootShellCommand(env, script));
            pb.redirectErrorStream(true);
            // 直接丢弃输出到 /dev/null：既避免管道写满死锁，也无需额外分配读取线程与缓冲
            File devNull = new File("/dev/null");
            if (devNull.exists()) {
                pb.redirectOutput(devNull);
            }
            p = pb.start();
            boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                Log.w("ChrootRunner", "runRootShell timed out after " + timeoutMs + "ms");
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
    }

    /**
     * 按 pidfile 终止 chroot 内的容器进程及其后代（防止停止或强杀 App 后 root/dsh
     * 守护进程成为孤儿继续占端口）。先校验 /proc/&lt;pid&gt;/root 与本容器 rootfs 一致，
     * 防止重启后 PID 复用误杀无关宿主进程。cmdline 读取使用统一 helper，不依赖 awk。
     */
    public static void killByPidFile(Context ctx, RootDetector.RootEnv env, File pidFile) {
        killByPidFile(ctx, env, pidFile, null);
    }

    /**
     * 按 pidfile 终止 chroot 内进程树；当 {@code pidTag} 为 {@code "dsh-web"} 或
     * {@code "dsh-sshd"} 且存在脱离 pidfile 的孤儿进程（如 App 被杀或强退后托管至 PID 1）时，
     * 追加按本容器 rootfs + cmdline 精确回收，在单次 su 往返内完成。
     */
    public static void killByPidFile(Context ctx, RootDetector.RootEnv env,
                                     File pidFile, String pidTag) {
        if (env == null || !env.isChroot()) return;
        boolean matchWebOrphan = "dsh-web".equals(pidTag);
        boolean matchSshdOrphan = "dsh-sshd".equals(pidTag);
        boolean hasPidFile = pidFile != null && pidFile.isFile();
        if (!hasPidFile && !matchWebOrphan && !matchSshdOrphan) return;
        String rootPath = shQuote(ProotRunner.rootfsDir(ctx).getAbsolutePath());
        StringBuilder script = new StringBuilder();
        script.append("R=").append(rootPath).append("\n")
                .append(buildReadCmdlineHelper(env))
                .append("collect_tree() {\n")
                .append("  QUEUE=\"$1\"\n")
                .append("  FOUND=\"\"\n")
                .append("  while [ -n \"$QUEUE\" ]; do\n")
                .append("    NEXT=\"\"\n")
                .append("    for d in /proc/[0-9]*; do\n")
                .append("      [ -r \"$d/status\" ] || continue\n")
                .append("      [ \"$(readlink \"$d/root\" 2>/dev/null)\" = \"$R\" ] || continue\n")
                .append("      CPID=\"${d#/proc/}\"\n")
                .append("      case \" $1 $FOUND \" in *\" $CPID \"*) continue ;; esac\n")
                .append("      while IFS=: read -r k v; do\n")
                .append("        if [ \"$k\" = \"PPid\" ]; then\n")
                .append("          v=${v#\"${v%%[! \t]*}\"}\n")
                .append("          case \" $QUEUE \" in\n")
                .append("            *\" $v \"*)\n")
                .append("              FOUND=\"$FOUND $CPID\"\n")
                .append("              NEXT=\"$NEXT $CPID\"\n")
                .append("              ;;\n")
                .append("          esac\n")
                .append("          break\n")
                .append("        fi\n")
                .append("      done < \"$d/status\"\n")
                .append("    done\n")
                .append("    QUEUE=\"$NEXT\"\n")
                .append("  done\n")
                .append("  echo \"$FOUND\"\n")
                .append("}\n")
                .append("kill_roots() {\n")
                .append("  ROOTS=\"$1\"\n")
                .append("  [ -n \"$ROOTS\" ] || return 0\n")
                .append("  ALL=\"$ROOTS $(collect_tree \"$ROOTS\")\"\n")
                .append("  for p in $ALL; do kill -TERM \"$p\" 2>/dev/null || true; done\n")
                .append("  i=0\n")
                .append("  while [ $i -lt 10 ]; do\n")
                .append("    ALIVE=0\n")
                .append("    for p in $ROOTS; do\n")
                .append("      if kill -0 \"$p\" 2>/dev/null; then ALIVE=1; break; fi\n")
                .append("    done\n")
                .append("    [ $ALIVE -eq 0 ] && break\n")
                .append("    sleep 0.2 2>/dev/null || sleep 1\n")
                .append("    i=$((i+1))\n")
                .append("  done\n")
                .append("  ALL=\"$ROOTS $(collect_tree \"$ROOTS\")\"\n")
                .append("  for p in $ALL; do kill -KILL \"$p\" 2>/dev/null || true; done\n")
                .append("}\n")
                .append("TARGETS=\"\"\n");
        if (hasPidFile) {
            String pf = shQuote(pidFile.getAbsolutePath());
            script.append("if [ -f ").append(pf).append(" ]; then\n")
                    .append("  PID=$(cat ").append(pf).append(" 2>/dev/null)\n")
                    .append("  rm -f ").append(pf).append(" 2>/dev/null || true\n")
                    .append("  if [ -n \"$PID\" ] && [ \"$PID\" -gt 1 ] 2>/dev/null; then\n")
                    .append("    PROOT=$(readlink \"/proc/$PID/root\" 2>/dev/null || true)\n")
                    .append("    if [ \"$PROOT\" = \"$R\" ]; then TARGETS=\"$PID\"; fi\n")
                    .append("  fi\n")
                    .append("fi\n");
        }
        if (matchWebOrphan || matchSshdOrphan) {
            script.append("for d in /proc/[0-9]*; do\n")
                    .append("  [ -r \"$d/cmdline\" ] || continue\n")
                    .append("  [ \"$(readlink \"$d/root\" 2>/dev/null)\" = \"$R\" ] || continue\n")
                    .append("  read_cmdline \"$d/cmdline\"\n")
                    .append("  case \"$CMD\" in\n");
            if (matchWebOrphan) {
                script.append("    *\"dsh web --host 127.0.0.1\"*)\n")
                        .append("      CPID=\"${d#/proc/}\"\n")
                        .append("      case \" $TARGETS \" in *\" $CPID \"*) ;; *) TARGETS=\"$TARGETS $CPID\" ;; esac\n")
                        .append("      ;;\n");
            }
            if (matchSshdOrphan) {
                // 仅匹配 App 托管的 127.0.0.1 sshd 实例，避免误伤用户在容器内自启的其他 sshd
                script.append("    *\"/sshd\"*\"-o ListenAddress=127.0.0.1:\"*)\n")
                        .append("      CPID=\"${d#/proc/}\"\n")
                        .append("      case \" $TARGETS \" in *\" $CPID \"*) ;; *) TARGETS=\"$TARGETS $CPID\" ;; esac\n")
                        .append("      ;;\n");
            }
            script.append("  esac\n")
                    .append("done\n");
        }
        script.append("TARGETS=${TARGETS# }\n")
                .append("kill_roots \"$TARGETS\"\n");
        runRootShell(env, script.toString(), 5000L);
    }

    /** 清理 chroot 内残留的 root 属主 apt-get / dpkg 进程（按 /proc/&lt;pid&gt;/root 匹配本容器）。 */
    public static void killStaleApt(Context ctx, RootDetector.RootEnv env) {
        if (env == null || !env.isChroot()) return;
        String rootPath = shQuote(ProotRunner.rootfsDir(ctx).getAbsolutePath());
        String script = "R=" + rootPath + "\n"
                + buildReadCmdlineHelper(env)
                + "for d in /proc/[0-9]*; do\n"
                + "  ROOT=$(readlink \"$d/root\" 2>/dev/null)\n"
                + "  [ \"$ROOT\" = \"$R\" ] || continue\n"
                + "  read_cmdline \"$d/cmdline\"\n"
                + "  case \"$CMD\" in\n"
                + "    *apt-get*|*/dpkg*|*unattended-upgrade*)\n"
                + "      kill -KILL \"${d#/proc/}\" 2>/dev/null || true\n"
                + "      ;;\n"
                + "  esac\n"
                + "done\n";
        runRootShell(env, script, 4000L);
    }

    /**
     * 把 Java 侧会直接改写的 /opt/node 属主同步回 App UID（npm / node-gyp / overlay 变更后调用）：
     * 避免 HarnessOverlay / ensureNode24 以 App UID 写入时遇到 EACCES；
     * /home/dsh 改由 {@link #ensureWorkspacePerms} 借 setgid + umask 0002 共享，不再在此全量 chown -R。
     */
    public static void fixAppOwnedDirs(Context ctx, RootDetector.RootEnv env) {
        if (env == null || !env.isChroot()) return;
        int uid = android.os.Process.myUid();
        File rootfs = ProotRunner.rootfsDir(ctx);
        String nodeDir = shQuote(new File(rootfs, "opt/node").getAbsolutePath());
        String script = "if [ -d " + nodeDir + " ]; then\n"
                + "  chown -R " + uid + ":" + uid + " " + nodeDir + " 2>/dev/null || true\n"
                + "  chmod 2755 " + nodeDir + " 2>/dev/null || true\n"
                + "fi\n";
        runRootShell(env, script, 15_000L);
    }

    /**
     * 确保 chroot 关键目录权限、网络配置文件（resolv.conf / gai.conf）与 /home/dsh setgid 就绪
     * （已就绪时通过 Os.stat O(1) 直接返回，不触发 su 进程或全量 chown -R）。
     *
     * <p>/home/dsh 设为 {@code AppUid:AppUid} + {@code 2755}（不设 g+w 以满足 OpenSSH
     * StrictModes，同时通过 setgid + root 侧 umask 0002 让 root 新建的子目录与文件自动继承
     * 组 AppUid 并带 g+rwX，使 SSH 用户 dsh 与 App 侧均可直接编辑）。
     */
    public static void ensureWorkspacePerms(Context ctx, RootDetector.RootEnv env) {
        if (env == null || !env.isChroot()) return;
        int uid = android.os.Process.myUid();
        File rootfs = ProotRunner.rootfsDir(ctx);
        File homeParent = new File(rootfs, "home");
        File homeDir = new File(homeParent, "dsh");
        File optDir = new File(rootfs, "opt");
        File etcDir = new File(rootfs, "etc");
        File runDir = new File(rootfs, "run");
        File profileD = new File(etcDir, "profile.d");
        File profileFile = new File(etcDir, "profile");
        File environmentFile = new File(etcDir, "environment");
        File bashrcFile = new File(etcDir, "bash.bashrc");
        File hostsFile = new File(etcDir, "hosts");
        File nsswitchFile = new File(etcDir, "nsswitch.conf");
        File resolvFile = new File(etcDir, "resolv.conf");
        File gaiFile = new File(etcDir, "gai.conf");
        File credsFile = new File(homeDir, ".dsh/.credentials.yaml");
        File gnupgDir = new File(homeDir, ".gnupg");
        File tmpDir = ProotRunner.tmpDir(ctx);

        boolean rootOk = hasMode(rootfs, 0755);
        boolean homeParentOk = hasMode(homeParent, 0755);
        boolean optOk = !optDir.exists() || hasMode(optDir, 0755);
        boolean etcOk = !etcDir.exists() || hasMode(etcDir, 0755);
        boolean runOk = !runDir.exists() || hasMode(runDir, 0755);
        boolean profileDOk = !profileD.exists() || hasMode(profileD, 0755);
        boolean profileFileOk = !profileFile.isFile() || isWorldReadable(profileFile);
        boolean environmentFileOk = !environmentFile.isFile() || isWorldReadable(environmentFile);
        boolean bashrcFileOk = !bashrcFile.isFile() || isWorldReadable(bashrcFile);
        boolean profileDFilesOk = areDirFilesWorldReadable(profileD);
        boolean hostsOk = !hostsFile.exists() || hasMode(hostsFile, 0644);
        boolean nsswitchOk = !nsswitchFile.exists() || hasMode(nsswitchFile, 0644);
        boolean resolvOk = resolvFile.isFile()
                && resolvFile.length() > 0
                && !Files.isSymbolicLink(resolvFile.toPath())
                && hasMode(resolvFile, 0644);
        boolean gaiOk = hasMode(gaiFile, 0644) && BootstrapInstaller.hasIpv4FirstGaiConf(gaiFile);
        boolean credsOk = !credsFile.exists() || hasOwnerAndMode(credsFile, uid, 0600);
        boolean gnupgOk = !gnupgDir.isDirectory() || hasOwnerAndMode(gnupgDir, uid, 0700);
        boolean tmpOk = hasMode(tmpDir, 01777);
        boolean homeReady = hasOwnerAndMode(homeDir, uid, 02755);
        if (rootOk && homeParentOk && optOk && etcOk && runOk && profileDOk
                && profileFileOk && environmentFileOk && bashrcFileOk && profileDFilesOk
                && hostsOk && nsswitchOk && resolvOk && gaiOk
                && credsOk && gnupgOk && tmpOk && homeReady) {
            return;
        }

        StringBuilder sb = new StringBuilder();
        String qRoot = shQuote(rootfs.getAbsolutePath());
        String qHomeParent = shQuote(homeParent.getAbsolutePath());
        String qHome = shQuote(homeDir.getAbsolutePath());
        String qOpt = shQuote(optDir.getAbsolutePath());
        String qEtc = shQuote(etcDir.getAbsolutePath());
        String qRun = shQuote(runDir.getAbsolutePath());
        String qProfileD = shQuote(profileD.getAbsolutePath());
        String qProfileFile = shQuote(profileFile.getAbsolutePath());
        String qEnvironmentFile = shQuote(environmentFile.getAbsolutePath());
        String qBashrcFile = shQuote(bashrcFile.getAbsolutePath());
        String qHosts = shQuote(hostsFile.getAbsolutePath());
        String qNsswitch = shQuote(nsswitchFile.getAbsolutePath());
        String qResolv = shQuote(resolvFile.getAbsolutePath());
        String qGai = shQuote(gaiFile.getAbsolutePath());
        String qCreds = shQuote(credsFile.getAbsolutePath());
        String qGnupg = shQuote(gnupgDir.getAbsolutePath());
        String qTmp = shQuote(tmpDir.getAbsolutePath());

        if (!rootOk) {
            sb.append("[ -d ").append(qRoot).append(" ] && chmod 0755 ").append(qRoot).append(" 2>/dev/null || true\n");
        }
        if (!homeParentOk) {
            sb.append("mkdir -p ").append(qHomeParent).append(" 2>/dev/null || true\n");
            sb.append("chmod 0755 ").append(qHomeParent).append(" 2>/dev/null || true\n");
        }
        if (!optOk) {
            sb.append("chmod 0755 ").append(qOpt).append(" 2>/dev/null || true\n");
        }
        if (!etcOk) {
            sb.append("chmod 0755 ").append(qEtc).append(" 2>/dev/null || true\n");
        }
        if (!runOk) {
            sb.append("chmod 0755 ").append(qRun).append(" 2>/dev/null || true\n");
        }
        if (!profileDOk) {
            sb.append("chmod 0755 ").append(qProfileD).append(" 2>/dev/null || true\n");
        }
        if (!profileFileOk) {
            sb.append("[ -f ").append(qProfileFile).append(" ] && chmod 0644 ").append(qProfileFile).append(" 2>/dev/null || true\n");
        }
        if (!environmentFileOk) {
            sb.append("[ -f ").append(qEnvironmentFile).append(" ] && chmod 0644 ").append(qEnvironmentFile).append(" 2>/dev/null || true\n");
        }
        if (!bashrcFileOk) {
            sb.append("[ -f ").append(qBashrcFile).append(" ] && chmod 0644 ").append(qBashrcFile).append(" 2>/dev/null || true\n");
        }
        if (!profileDFilesOk) {
            sb.append("for f in ").append(qProfileD).append("/*; do [ -f \"$f\" ] && chmod a+r \"$f\" 2>/dev/null || true; done\n");
        }
        if (!hostsOk) {
            sb.append("chmod 0644 ").append(qHosts).append(" 2>/dev/null || true\n");
        }
        if (!nsswitchOk) {
            sb.append("chmod 0644 ").append(qNsswitch).append(" 2>/dev/null || true\n");
        }
        if (!resolvOk) {
            sb.append("R=").append(qResolv).append('\n');
            sb.append("if [ -L \"$R\" ]; then\n");
            sb.append("  CONTENT=$(cat \"$R\" 2>/dev/null || true)\n");
            sb.append("  rm -f \"$R\" 2>/dev/null || true\n");
            sb.append("  if [ -n \"$CONTENT\" ]; then\n");
            sb.append("    printf '%s\\n' \"$CONTENT\" > \"$R\" 2>/dev/null || true\n");
            sb.append("  else\n");
            sb.append("    printf 'nameserver 223.5.5.5\\nnameserver 8.8.8.8\\n' > \"$R\" 2>/dev/null || true\n");
            sb.append("  fi\n");
            sb.append("elif [ ! -s \"$R\" ]; then\n");
            sb.append("  printf 'nameserver 223.5.5.5\\nnameserver 8.8.8.8\\n' > \"$R\" 2>/dev/null || true\n");
            sb.append("fi\n");
            sb.append("chmod 0644 \"$R\" 2>/dev/null || true\n");
        }
        if (!gaiOk) {
            sb.append("G=").append(qGai).append('\n');
            sb.append("if ! grep -q '^precedence ::ffff:0:0/96' \"$G\" 2>/dev/null; then\n");
            sb.append("  printf '\\nprecedence ::ffff:0:0/96  100\\n' >> \"$G\" 2>/dev/null || true\n");
            sb.append("fi\n");
            sb.append("chmod 0644 \"$G\" 2>/dev/null || true\n");
        }
        if (!tmpOk) {
            sb.append("mkdir -p ").append(qTmp).append(" 2>/dev/null || true\n");
            sb.append("chmod 1777 ").append(qTmp).append(" 2>/dev/null || true\n");
        }
        if (!homeReady) {
            sb.append("H=").append(qHome).append('\n');
            sb.append("mkdir -p \"$H\" 2>/dev/null || true\n");
            sb.append("chown ").append(uid).append(':').append(uid).append(" \"$H\" 2>/dev/null || true\n");
            sb.append("chmod 2755 \"$H\" 2>/dev/null || true\n");
            // 仅把先前 root(uid 0) 遗留文件的属主改回 App UID，绝不放宽既有 0600 敏感文件权限；
            // 仅对非隐藏工作区子目录设置 setgid（跳过 sd/shared 与所有 .* 隐藏配置目录）。
            sb.append("for entry in \"$H\"/* \"$H\"/.[!.]* \"$H\"/..?*; do\n");
            sb.append("  [ -e \"$entry\" ] || continue\n");
            sb.append("  [ -L \"$entry\" ] && continue\n");
            sb.append("  base=\"${entry##*/}\"\n");
            sb.append("  case \"$base\" in sd|shared|.ssh|.gnupg) continue ;; esac\n");
            sb.append("  find \"$entry\" -xdev -uid 0 -exec chown -h ").append(uid).append(':').append(uid).append(" {} \\; 2>/dev/null || true\n");
            sb.append("  case \"$base\" in .* ) continue ;; esac\n");
            sb.append("  if [ -d \"$entry\" ]; then\n");
            sb.append("    find \"$entry\" -xdev -type d -exec chgrp ").append(uid).append(" {} \\; -exec chmod g+s {} \\; 2>/dev/null || true\n");
            sb.append("  fi\n");
            sb.append("done\n");
        }
        // 严格恢复敏感凭据与 GPG 目录的仅属主权限（含自愈旧版 g+rwX 放宽过的文件）
        if (!credsOk) {
            sb.append("[ -f ").append(qCreds).append(" ] && chown ").append(uid).append(':').append(uid).append(' ').append(qCreds).append(" 2>/dev/null || true\n");
            sb.append("[ -f ").append(qCreds).append(" ] && chmod 0600 ").append(qCreds).append(" 2>/dev/null || true\n");
        }
        if (!gnupgOk) {
            sb.append("if [ -d ").append(qGnupg).append(" ]; then\n");
            sb.append("  chown -R ").append(uid).append(':').append(uid).append(' ').append(qGnupg).append(" 2>/dev/null || true\n");
            sb.append("  chmod -R go-rwx ").append(qGnupg).append(" 2>/dev/null || true\n");
            sb.append("  find ").append(qGnupg).append(" -xdev -type d -exec chmod 0700 {} \\; 2>/dev/null || chmod 0700 ").append(qGnupg).append(" 2>/dev/null || true\n");
            sb.append("fi\n");
        }
        runRootShell(env, sb.toString(), 15_000L);
    }

    private static boolean hasMode(File f, int expectedMode) {
        if (!f.exists()) return false;
        try {
            android.system.StructStat st = android.system.Os.stat(f.getAbsolutePath());
            return (st.st_mode & 07777) == expectedMode;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isWorldReadable(File f) {
        if (!f.exists()) return true;
        try {
            android.system.StructStat st = android.system.Os.stat(f.getAbsolutePath());
            return (st.st_mode & 0444) == 0444;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean areDirFilesWorldReadable(File dir) {
        if (!dir.isDirectory()) return true;
        File[] files = dir.listFiles();
        if (files == null) return true;
        for (File f : files) {
            if (f.isFile() && !isWorldReadable(f)) return false;
        }
        return true;
    }

    private static boolean hasOwnerAndMode(File f, int uid, int expectedMode) {
        if (!f.exists()) return false;
        try {
            android.system.StructStat st = android.system.Os.stat(f.getAbsolutePath());
            return st.st_uid == uid && st.st_gid == uid && (st.st_mode & 07777) == expectedMode;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isLink2SymlinkMigrated(Context ctx) {
        return new File(ProotRunner.baseDir(ctx), L2S_MARKER_NAME).isFile();
    }

    /** proot 启动时清除迁移标记，确保后续切回 chroot 时自动迁移新产生的 .l2s.* 符号链接。 */
    public static void clearLink2SymlinkMarker(Context ctx) {
        File marker = new File(ProotRunner.baseDir(ctx), L2S_MARKER_NAME);
        if (marker.exists()) {
            //noinspection ResultOfMethodCallIgnored
            marker.delete();
        }
    }

    /**
     * 首次切入真 chroot（或从 proot 切回 chroot）时，将容器内遗留的 proot --link2symlink
     * 宿主绝对路径符号链接实体化为真实硬链接/普通文件。已迁移时 O(1) 跳过。
     */
    public static boolean migrateProotLink2Symlinks(Context ctx, RootDetector.RootEnv env, File logFile) {
        if (env == null || !env.isChroot()) return true;
        File marker = new File(ProotRunner.baseDir(ctx), L2S_MARKER_NAME);
        if (marker.isFile()) return true;
        File rootfs = ProotRunner.rootfsDir(ctx);
        if (!new File(rootfs, "opt/node/bin/node").isFile()) return false;

        File tmpScript = new File(ProotRunner.tmpDir(ctx), MIGRATE_L2S_SCRIPT_NAME);
        Process p = null;
        try {
            Files.write(tmpScript.toPath(), MIGRATE_L2S_SCRIPT.getBytes(StandardCharsets.UTF_8));
            try {
                android.system.Os.chmod(tmpScript.getAbsolutePath(), 0644);
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                tmpScript.setReadable(true, false);
            }
            List<String> inner = Arrays.asList(
                    "/opt/node/bin/node",
                    "/tmp/" + MIGRATE_L2S_SCRIPT_NAME,
                    rootfs.getAbsolutePath()
            );
            File targetLog = logFile != null ? logFile : new File("/dev/null");
            p = exec(ctx, env, inner, targetLog, null);
            boolean done = p.waitFor(90_000L, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroyForcibly();
                return false;
            }
            if (p.exitValue() == 0) {
                Files.write(marker.toPath(),
                        (System.currentTimeMillis() + "\n").getBytes(StandardCharsets.UTF_8));
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
            //noinspection ResultOfMethodCallIgnored
            tmpScript.delete();
        }
    }

    /**
     * 在 chroot 模式下使用 root 特权加固宿主与容器关键进程（dsh web / sshd）的存活优先级：
     * <ul>
     *   <li>将宿主 App 与受管服务进程写入高保护 {@code oom_score_adj}，脱离 LMKD 后台查杀区间；</li>
     *   <li>尝试迁出 {@code /apps} 与受限后台 cgroup，防止退后台后被冻结或降频；</li>
     *   <li>放宽 Android Phantom Process Killer 限制（幂等）。</li>
     *   <li>稳态优先按 dsh-web.pid / dsh-sshd.pid 精确加固；仅 pidfile 缺失/失效时
     *       才回退扫描 /proc，避免每 120s 全量扫描。</li>
     * </ul>
     */
    public static void boostServiceProcessTree(Context ctx, RootDetector.RootEnv env, int appPid) {
        if (env == null || !env.isChroot()) return;
        File webPidFile = ProotRunner.pidFile(ctx, "dsh-web");
        File sshdPidFile = ProotRunner.pidFile(ctx, "dsh-sshd");
        String rootPath = shQuote(ProotRunner.rootfsDir(ctx).getAbsolutePath());
        String qWebPid = shQuote(webPidFile != null ? webPidFile.getAbsolutePath() : "");
        String qSshdPid = shQuote(sshdPidFile != null ? sshdPidFile.getAbsolutePath() : "");
        String script = "R=" + rootPath + "\n"
                + "APP_PID=" + appPid + "\n"
                + buildReadCmdlineHelper(env)
                + "boost_pid() {\n"
                + "  P=\"$1\"; ADJ=\"$2\"; NICE_V=\"$3\"\n"
                + "  [ -n \"$P\" ] && [ \"$P\" -gt 1 ] 2>/dev/null && [ -d \"/proc/$P\" ] || return 0\n"
                + "  printf '%s' \"$ADJ\" > \"/proc/$P/oom_score_adj\" 2>/dev/null || true\n"
                + "  [ -n \"$NICE_V\" ] && renice -n \"$NICE_V\" -p \"$P\" >/dev/null 2>&1 || true\n"
                + "  for cg_dir in /dev/memcg /dev/cpuctl /dev/cpuset /dev/freezer /sys/fs/cgroup/memory /sys/fs/cgroup/cpu /sys/fs/cgroup/freezer; do\n"
                + "    [ -w \"$cg_dir/cgroup.procs\" ] && printf '%s' \"$P\" > \"$cg_dir/cgroup.procs\" 2>/dev/null || true\n"
                + "    [ -w \"$cg_dir/tasks\" ] && printf '%s' \"$P\" > \"$cg_dir/tasks\" 2>/dev/null || true\n"
                + "  done\n"
                + "  for fg_dir in /dev/cpuctl/top-app /dev/cpuctl/foreground /dev/cpuset/top-app /dev/cpuset/foreground; do\n"
                + "    [ -w \"$fg_dir/cgroup.procs\" ] && printf '%s' \"$P\" > \"$fg_dir/cgroup.procs\" 2>/dev/null || true\n"
                + "  done\n"
                + "}\n"
                + "boost_pid \"$APP_PID\" '" + APP_OOM_SCORE_ADJ + "' '-2'\n"
                + "WEB_OK=0\n"
                + "SSHD_OK=0\n"
                + "if [ ! -x \"$R/usr/sbin/sshd\" ]; then\n"
                + "  SSHD_OK=1\n"
                + "fi\n"
                + "if [ -n " + qWebPid + " ] && [ -f " + qWebPid + " ]; then\n"
                + "  PID=$(cat " + qWebPid + " 2>/dev/null)\n"
                + "  if [ -n \"$PID\" ] && [ \"$PID\" -gt 1 ] 2>/dev/null && [ \"$(readlink \"/proc/$PID/root\" 2>/dev/null || true)\" = \"$R\" ]; then\n"
                + "    read_cmdline \"/proc/$PID/cmdline\"\n"
                + "    case \"$CMD\" in\n"
                + "      *\"dsh web --host 127.0.0.1\"*)\n"
                + "        boost_pid \"$PID\" '" + SERVICE_OOM_SCORE_ADJ + "' '-5'\n"
                + "        WEB_OK=1\n"
                + "        ;;\n"
                + "    esac\n"
                + "  fi\n"
                + "fi\n"
                + "if [ \"$SSHD_OK\" = \"0\" ] && [ -n " + qSshdPid + " ] && [ -f " + qSshdPid + " ]; then\n"
                + "  PID=$(cat " + qSshdPid + " 2>/dev/null)\n"
                + "  if [ -n \"$PID\" ] && [ \"$PID\" -gt 1 ] 2>/dev/null && [ \"$(readlink \"/proc/$PID/root\" 2>/dev/null || true)\" = \"$R\" ]; then\n"
                + "    read_cmdline \"/proc/$PID/cmdline\"\n"
                + "    case \"$CMD\" in\n"
                + "      *\"/sshd\"*\"-o ListenAddress=127.0.0.1:\"*)\n"
                + "        boost_pid \"$PID\" '" + SERVICE_OOM_SCORE_ADJ + "' '-5'\n"
                + "        SSHD_OK=1\n"
                + "        ;;\n"
                + "    esac\n"
                + "  fi\n"
                + "fi\n"
                + "if [ \"$WEB_OK\" = \"0\" ] || [ \"$SSHD_OK\" = \"0\" ]; then\n"
                + "  for d in /proc/[0-9]*; do\n"
                + "    [ -r \"$d/cmdline\" ] || continue\n"
                + "    [ \"$(readlink \"$d/root\" 2>/dev/null)\" = \"$R\" ] || continue\n"
                + "    read_cmdline \"$d/cmdline\"\n"
                + "    if [ \"$WEB_OK\" = \"0\" ]; then\n"
                + "      case \"$CMD\" in\n"
                + "        *\"dsh web --host 127.0.0.1\"*)\n"
                + "          boost_pid \"${d#/proc/}\" '" + SERVICE_OOM_SCORE_ADJ + "' '-5'\n"
                + "          WEB_OK=1\n"
                + "          ;;\n"
                + "      esac\n"
                + "    fi\n"
                + "    if [ \"$SSHD_OK\" = \"0\" ]; then\n"
                + "      case \"$CMD\" in\n"
                + "        *\"/sshd\"*\"-o ListenAddress=127.0.0.1:\"*)\n"
                + "          boost_pid \"${d#/proc/}\" '" + SERVICE_OOM_SCORE_ADJ + "' '-5'\n"
                + "          SSHD_OK=1\n"
                + "          ;;\n"
                + "      esac\n"
                + "    fi\n"
                + "  done\n"
                + "fi\n"
                + "if command -v device_config >/dev/null 2>&1; then\n"
                + "  CUR_PH=$(device_config get activity_manager max_phantom_processes 2>/dev/null || true)\n"
                + "  if [ \"$CUR_PH\" != \"2147483647\" ]; then\n"
                + "    device_config set_sync_disabled_for_tests persistent >/dev/null 2>&1 || true\n"
                + "    device_config put activity_manager max_phantom_processes 2147483647 >/dev/null 2>&1 || true\n"
                + "  fi\n"
                + "fi\n"
                + "if command -v settings >/dev/null 2>&1; then\n"
                + "  CUR_MON=$(settings get global settings_enable_monitor_phantom_procs 2>/dev/null || true)\n"
                + "  if [ \"$CUR_MON\" != \"false\" ] && [ \"$CUR_MON\" != \"0\" ]; then\n"
                + "    settings put global settings_enable_monitor_phantom_procs false >/dev/null 2>&1 || true\n"
                + "  fi\n"
                + "fi\n";
        runRootShell(env, script, 5000L);
    }

    /**
     * 以 root 身份安全删除容器目录（重置容器或清理 opt/node）：
     * 先按路径长度倒序卸载目标下的所有残留挂载点，防止 rm 误伤宿主 /dev 或 /sdcard。
     * 纯 POSIX sh 实现，不依赖 awk。
     */
    public static boolean deletePath(RootDetector.RootEnv env, File target) {
        if (env == null || !env.isChroot() || target == null) return false;
        String path = target.getAbsolutePath();
        // 防御：绝不允许删除根目录或非应用私有路径
        if (path.length() < 10 || "/".equals(path)) return false;
        String q = shQuote(path);
        String script = "T=" + q + "\n"
                + "MPS=\"\"\n"
                + "while read -r _dev mp _rest; do\n"
                + "  case \"$mp\" in\n"
                + "    \"$T\"|\"$T\"/*)\n"
                + "      MPS=\"$mp\n"
                + "$MPS\"\n"
                + "      ;;\n"
                + "  esac\n"
                + "done < /proc/mounts\n"
                + "if [ -n \"$MPS\" ]; then\n"
                + "  printf '%s\\n' \"$MPS\" | sort -r | while IFS= read -r mp; do\n"
                + "    [ -n \"$mp\" ] && umount -l \"$mp\" 2>/dev/null || true\n"
                + "  done\n"
                + "fi\n"
                + "rm -rf \"$T\"\n";
        return runRootShell(env, script, 20_000L) && !target.exists();
    }

    /** POSIX 单引号转义：对所有特殊字符（空格、$、`、引号、换行）绝对安全。 */
    public static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
