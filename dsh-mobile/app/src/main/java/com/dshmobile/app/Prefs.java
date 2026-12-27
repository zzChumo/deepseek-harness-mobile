package com.dshmobile.app;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.FileReader;

/** 应用设置集中读写。 */
public final class Prefs {
    private static final String NAME = "dsh_settings";

    public static final String KEY_SD_PATH = "sd_path";
    public static final String KEY_PORT = "port";
    public static final String KEY_ROOTFS_URL = "rootfs_url";
    public static final String KEY_NODE_MIRROR = "node_mirror";
    public static final String KEY_NPM_REGISTRY = "npm_registry";
    public static final String KEY_SSH_PORT = "ssh_port";
    public static final String KEY_SSH_PASSWORD = "ssh_password";
    public static final String KEY_SETUP_DONE = "setup_done";
    public static final String KEY_NODE_MAX_OLD_SPACE_MB = "node_max_old_space_mb";
    public static final String KEY_WEB_WATCHDOG_ENABLED = "web_watchdog_enabled";

    public static final int DEFAULT_SSH_PORT = 8022;
    public static final int DEFAULT_NODE_HEAP_RAM_PERCENT = 34;
    public static final int MIN_NODE_MAX_OLD_SPACE_MB = 2048;
    public static final int MAX_NODE_MAX_OLD_SPACE_MB = 65536;

    // 默认走国内镜像（中科大 USTC）：rootfs/Node/Termux 池都有对应目录。
    // npm registry USTC 没有镜像，用 npmmirror（原淘宝源）。
    public static final String DEFAULT_ROOTFS_URL =
            "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/22.04/release/ubuntu-base-22.04.5-base-arm64.tar.gz";
    public static final String DEFAULT_NODE_MIRROR = "https://mirrors.ustc.edu.cn/node";
    public static final String DEFAULT_NPM_REGISTRY = "https://registry.npmmirror.com";
    public static final int DEFAULT_PORT = 3080;

    private final SharedPreferences sp;

    private Prefs(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static Prefs of(Context ctx) {
        return new Prefs(ctx);
    }

    public String getSdPath() {
        return sp.getString(KEY_SD_PATH, null);
    }

    public void setSdPath(String path) {
        sp.edit().putString(KEY_SD_PATH, path).apply();
    }

    public int getPort() {
        return sp.getInt(KEY_PORT, DEFAULT_PORT);
    }

    public void setPort(int port) {
        sp.edit().putInt(KEY_PORT, port).apply();
    }

    public String getRootfsUrl() {
        return sp.getString(KEY_ROOTFS_URL, DEFAULT_ROOTFS_URL);
    }

    public void setRootfsUrl(String url) {
        sp.edit().putString(KEY_ROOTFS_URL, url).apply();
    }

    public String getNodeMirror() {
        return sp.getString(KEY_NODE_MIRROR, DEFAULT_NODE_MIRROR);
    }

    public void setNodeMirror(String url) {
        sp.edit().putString(KEY_NODE_MIRROR, url).apply();
    }

    public String getNpmRegistry() {
        return sp.getString(KEY_NPM_REGISTRY, DEFAULT_NPM_REGISTRY);
    }

    public void setNpmRegistry(String url) {
        sp.edit().putString(KEY_NPM_REGISTRY, url).apply();
    }

    public boolean isSetupDone() {
        return sp.getBoolean(KEY_SETUP_DONE, false);
    }

    public void setSetupDone(boolean done) {
        sp.edit().putBoolean(KEY_SETUP_DONE, done).apply();
    }

    public int getSshPort() {
        return sp.getInt(KEY_SSH_PORT, DEFAULT_SSH_PORT);
    }

    public void setSshPort(int port) {
        sp.edit().putInt(KEY_SSH_PORT, port).apply();
    }

    /** 自定义的 V8 老生代堆上限（MB）；返回 0 表示自动按设备总物理内存计算。 */
    public int getNodeMaxOldSpaceMb() {
        int v = sp.getInt(KEY_NODE_MAX_OLD_SPACE_MB, 0);
        return v >= MIN_NODE_MAX_OLD_SPACE_MB && v <= MAX_NODE_MAX_OLD_SPACE_MB ? v : 0;
    }

    /** 设置自定义 V8 老生代堆上限（MB）；传入 <= 0 时清除自定义值并恢复自动计算。 */
    public void setNodeMaxOldSpaceMb(int mb) {
        if (mb <= 0) {
            sp.edit().remove(KEY_NODE_MAX_OLD_SPACE_MB).apply();
        } else {
            sp.edit().putInt(KEY_NODE_MAX_OLD_SPACE_MB, mb).apply();
        }
    }

    /** 返回当前生效的 V8 老生代堆上限（MB）：优先使用 App 自定义值，否则按总物理内存 34% 计算且不低于 2048 MB。 */
    public int resolveNodeMaxOldSpaceMb(Context ctx) {
        int custom = getNodeMaxOldSpaceMb();
        return custom > 0 ? custom : computeDefaultNodeMaxOldSpaceMb(ctx);
    }

    /** 是否启用 dsh web 稳态 HTTP 探活看门狗（默认开启）。 */
    public boolean isWebWatchdogEnabled() {
        return sp.getBoolean(KEY_WEB_WATCHDOG_ENABLED, true);
    }

    /** 设置是否启用 dsh web 稳态 HTTP 探活看门狗。 */
    public void setWebWatchdogEnabled(boolean enabled) {
        sp.edit().putBoolean(KEY_WEB_WATCHDOG_ENABLED, enabled).apply();
    }

    /** 读取设备总物理内存（MB，不含 zram/swap）；无额外权限要求，失败返回 0。 */
    public static long readTotalPhysicalRamMb(Context ctx) {
        if (ctx != null) {
            try {
                ActivityManager am = (ActivityManager) ctx.getApplicationContext()
                        .getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    if (mi.totalMem > 0L) {
                        return mi.totalMem / (1024L * 1024L);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("MemTotal:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) {
                        long kb = Long.parseLong(parts[1]);
                        if (kb > 0L) return kb / 1024L;
                    }
                    break;
                }
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }

    /** 默认 V8 老生代堆上限：设备总物理内存的 34%，低于 2048 MB 时固定为 2048 MB。 */
    public static int computeDefaultNodeMaxOldSpaceMb(Context ctx) {
        long totalMb = readTotalPhysicalRamMb(ctx);
        long scaled = totalMb > 0L ? (totalMb * DEFAULT_NODE_HEAP_RAM_PERCENT) / 100L : 0L;
        long clamped = Math.max(MIN_NODE_MAX_OLD_SPACE_MB, Math.min(scaled, MAX_NODE_MAX_OLD_SPACE_MB));
        return (int) clamped;
    }

    /** SSH 的 root 密码：首次读取时生成并持久化（换密码=重置后重装生成新的）。 */
    public String getSshPassword() {
        String pw = sp.getString(KEY_SSH_PASSWORD, null);
        if (pw == null || pw.isEmpty()) {
            String chars = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789";
            java.security.SecureRandom r = new java.security.SecureRandom();
            StringBuilder sb = new StringBuilder(10);
            for (int i = 0; i < 10; i++) {
                sb.append(chars.charAt(r.nextInt(chars.length())));
            }
            pw = sb.toString();
            sp.edit().putString(KEY_SSH_PASSWORD, pw).apply();
        }
        return pw;
    }
}
