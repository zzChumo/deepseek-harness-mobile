package com.dshmobile.app;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * node-pty 原生模块（pty.node）自检与修复。
 *
 * npm 安装 dsh 时若当前架构缺少预编译二进制，node-pty 需 node-gyp 现场编译；
 * 编译失败会被当 optional 依赖静默跳过，但 dsh web 终端子进程将无法加载 pty.node。
 * 兼容 0.2.x 直接依赖与 0.3.x 经 {@code @deepseek-ai/dsh-subprocess-local} 引入的多种 npm 提升布局。
 */
public final class NodePtyFixer {

    private static final String[] PTY_CANDIDATE_DIRS = {
            "opt/node/lib/node_modules/@deepseek-ai/dsh/node_modules/node-pty",
            "opt/node/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-subprocess-local/node_modules/node-pty",
            "opt/node/lib/node_modules/@deepseek-ai/dsh-subprocess-local/node_modules/node-pty",
            "opt/node/lib/node_modules/node-pty",
    };
    private static final String NODE_GYP =
            "/opt/node/lib/node_modules/npm/node_modules/node-gyp/bin/node-gyp.js";

    private NodePtyFixer() {
    }

    /** 找出所有已安装但缺失 pty.node 的 node-pty 目录（相对 rootfs 的 POSIX 路径）。 */
    private static List<String> brokenPtyDirs(File rootfs) {
        List<String> broken = new ArrayList<>();
        for (String rel : PTY_CANDIDATE_DIRS) {
            File dir = new File(rootfs, rel);
            if (!dir.isDirectory()) continue;
            if (!hasPtyBinary(dir)) {
                broken.add(rel);
            }
        }
        return broken;
    }

    private static boolean hasPtyBinary(File dir) {
        return new File(dir, "build/Release/pty.node").isFile()
                || new File(dir, "build/Debug/pty.node").isFile()
                || new File(dir, "prebuilds/linux-arm64/pty.node").isFile();
    }

    /** dsh 已安装但任一 node-pty 副本缺失 pty.node 时返回 true。 */
    public static boolean needsFix(File rootfs) {
        return !brokenPtyDirs(rootfs).isEmpty();
    }

    /**
     * 容器内用 node-gyp 重建 pty.node。
     * 先试本地头文件（--nodedir=/opt/node，完全离线）；失败再回退到从 Node
     * 下载镜像取头文件（--dist-url，与 Node 本体同一个源，安装时已验证可达）。
     * 工具链（python3/make/g++）由安装流程先行装好。
     *
     * @param logFile 追加写 node-gyp 输出的日志文件
     * @return 修复成功（全部候选目录均已有 pty.node）返回 true
     */
    public static boolean fix(Context ctx, File logFile) {
        File rootfs = ProotRunner.rootfsDir(ctx);
        for (String rel : brokenPtyDirs(rootfs)) {
            attempt(ctx, rel, "--nodedir=/opt/node", logFile);
        }
        if (!needsFix(rootfs)) {
            return true;
        }
        String distUrl = "--dist-url=" + Prefs.of(ctx).getNodeMirror();
        for (String rel : brokenPtyDirs(rootfs)) {
            attempt(ctx, rel, distUrl, logFile);
        }
        return !needsFix(rootfs);
    }

    /** 在指定 bootstrap 目录（Shizuku UserService 沙箱）内通过本地 proot 重建 pty.node。 */
    static boolean fixForDir(File baseDir, String nodeMirror, String sdPath, File logFile) {
        File rootfs = new File(baseDir, "rootfs");
        for (String rel : brokenPtyDirs(rootfs)) {
            attemptForDir(baseDir, sdPath, rel, "--nodedir=/opt/node", logFile);
        }
        if (!needsFix(rootfs)) {
            return true;
        }
        String mirror = (nodeMirror == null || nodeMirror.isEmpty())
                ? Prefs.DEFAULT_NODE_MIRROR
                : nodeMirror;
        String distUrl = "--dist-url=" + mirror;
        for (String rel : brokenPtyDirs(rootfs)) {
            attemptForDir(baseDir, sdPath, rel, distUrl, logFile);
        }
        return !needsFix(rootfs);
    }

    private static void attempt(Context ctx, String ptyRelDir, String gypArgs, File logFile) {
        try {
            Process p = ProotRunner.exec(ctx, Arrays.asList("/bin/bash", "-c",
                    "cd /" + ptyRelDir + " && exec /opt/node/bin/node "
                            + NODE_GYP + " rebuild " + gypArgs), logFile);
            p.waitFor();
        } catch (Exception ignored) {
            // 失败由调用方通过 needsFix 复判
        }
    }

    private static void attemptForDir(File baseDir, String sdPath, String ptyRelDir,
                                      String gypArgs, File logFile) {
        try {
            List<String> inner = Arrays.asList("/bin/bash", "-c",
                    "cd /" + ptyRelDir + " && exec /opt/node/bin/node "
                            + NODE_GYP + " rebuild " + gypArgs);
            ProcessBuilder pb = new ProcessBuilder(
                    ProotRunner.buildProotCommandForDir(baseDir, sdPath, inner));
            ProotRunner.applyEnvForDir(baseDir, pb);
            pb.redirectErrorStream(true);
            if (logFile != null) {
                pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
            }
            Process p = pb.start();
            p.waitFor();
        } catch (Exception ignored) {
        }
    }
}
