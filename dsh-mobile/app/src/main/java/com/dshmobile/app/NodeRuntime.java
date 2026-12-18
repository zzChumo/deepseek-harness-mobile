package com.dshmobile.app;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 当前 harness 所需的 Node.js 版本检查（对应 engines: ^24.22.3 || >=26.13.1）。 */
final class NodeRuntime {
    static final int REQUIRED_MAJOR = 24;
    static final int REQUIRED_MINOR = 22;
    static final int REQUIRED_PATCH = 3;
    private static final int REQUIRED_NEXT_MAJOR = 26;
    private static final int REQUIRED_NEXT_MINOR = 13;
    private static final int REQUIRED_NEXT_PATCH = 1;
    private static final Pattern MAJOR_FIELD = Pattern.compile("#define\\s+NODE_MAJOR_VERSION\\s+(\\d+)");
    private static final Pattern MINOR_FIELD = Pattern.compile("#define\\s+NODE_MINOR_VERSION\\s+(\\d+)");
    private static final Pattern PATCH_FIELD = Pattern.compile("#define\\s+NODE_PATCH_VERSION\\s+(\\d+)");

    private NodeRuntime() {
    }

    /** 校验版本号是否满足 dsh 0.3.0-rc.2 的 Node.js 引擎约束（^24.22.3 || >=26.13.1）。 */
    static boolean isSupportedVersion(int majorVersion, int minorVersion, int patchVersion) {
        if (majorVersion == REQUIRED_MAJOR) {
            return minorVersion > REQUIRED_MINOR
                    || (minorVersion == REQUIRED_MINOR && patchVersion >= REQUIRED_PATCH);
        }
        if (majorVersion == REQUIRED_NEXT_MAJOR) {
            return minorVersion > REQUIRED_NEXT_MINOR
                    || (minorVersion == REQUIRED_NEXT_MINOR && patchVersion >= REQUIRED_NEXT_PATCH);
        }
        return majorVersion > REQUIRED_NEXT_MAJOR;
    }

    /** 官方 Node 包同时提供可执行文件与声明其版本号的头文件。 */
    static boolean isSupported(File rootfs) {
        if (!new File(rootfs, "opt/node/bin/node").isFile()) return false;
        File header = new File(rootfs, "opt/node/include/node/node_version.h");
        if (!header.isFile()) return false;
        try {
            String declarations = new String(Files.readAllBytes(header.toPath()), StandardCharsets.UTF_8);
            Matcher major = MAJOR_FIELD.matcher(declarations);
            Matcher minor = MINOR_FIELD.matcher(declarations);
            Matcher patch = PATCH_FIELD.matcher(declarations);
            if (!major.find() || !minor.find() || !patch.find()) return false;
            int majorVersion = Integer.parseInt(major.group(1));
            int minorVersion = Integer.parseInt(minor.group(1));
            int patchVersion = Integer.parseInt(patch.group(1));
            return isSupportedVersion(majorVersion, minorVersion, patchVersion);
        } catch (IOException | NumberFormatException e) {
            return false;
        }
    }
}
