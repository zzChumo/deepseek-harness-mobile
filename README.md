# DSH Mobile / Harness for Android

> 本仓库为 [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness) 的下游移植分支，Android 端源码位于 [`dsh-mobile/`](dsh-mobile/)；上游 `packages/` 目录保留原始实现，移动端定制均收敛于 `dsh-mobile/`。  
> This repository is a downstream fork of [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness) with the Android port under [`dsh-mobile/`](dsh-mobile/). Upstream packages remain untouched; mobile changes live strictly inside `dsh-mobile/`.

<a href="https://kotlinlang.org/" target="_blank"><img src="https://img.shields.io/badge/Kotlin-7f52ff.svg?logo=kotlin&logoColor=white&style=for-the-badge" alt="Kotlin"/></a>
<a href="https://developer.android.com/" target="_blank"><img src="https://img.shields.io/badge/Android-34a853?logo=android&logoColor=white&style=for-the-badge" alt="Android"/></a>
  
  
## 须知 / Cautions

**该项目仅适用于来自Root用户的高后台保活需求。对于普通/非Shizuku用户，我们推荐使用[sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile)。**

**This project was made for high-level background persistence requirements from root users. For regular/non-Shizuku users, we recommend [sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile).**
  
---
  
**中文**：DeepSeek Harness 的 Android 容器宿主与管理端。应用内置 Ubuntu 22.04 (aarch64) rootfs，运行 Node.js 24、`@deepseek-ai/dsh web` 与 OpenSSH 服务。启动期按 `su -M`（优先 KernelSU）/ `su` / `sudo -n` → **Shizuku**（`UserService`，运行于 `u:r:shell:s0`）→ 本地回退的优先级探测运行时：具备 root 时在独立 mount namespace 中以原生 `chroot` 运行容器；非 root 设备激活并授权 Shizuku 后，通过 Shizuku `UserService` 将容器托管至 `/data/local/tmp/dsh-mobile/bootstrap` 并运行 `proot`（在 `targetSdk = 36` 下规避 `untrusted_app` 私有目录 `exec` 限制）。原内置 WebView 已移除；服务就绪后直接进入采用标准 Material 3 Filled 样式及 Material You 动态取色的配置界面（`SettingsActivity`），默认配置国内软件源，集成容器终端、文件管理、SSH 与前台托管服务。

**English**: An Android container host and manager for DeepSeek Harness. It runs Node.js 24, `@deepseek-ai/dsh web`, and OpenSSH inside an Ubuntu 22.04 (aarch64) rootfs. On startup it probes `su -M` (prioritizing KernelSU) / `su` / non-interactive `sudo` → **Shizuku** (`UserService` in `u:r:shell:s0`) → legacy fallback: with root it runs native `chroot` in an isolated mount namespace; on non-root devices with Shizuku authorized, it hosts the container under `/data/local/tmp/dsh-mobile/bootstrap` and executes `proot` via the Shizuku `UserService` (bypassing `targetSdk = 36` `untrusted_app` `exec` restrictions). The embedded WebView has been removed; once the HTTP server is ready, the app opens a Material 3 Filled configuration interface (`SettingsActivity`) with Material You dynamic colors, domestic mirror defaults, SSH access, a native shell terminal, a file manager, and foreground service hosting.

## 下载 / Download

发布包见仓库 [Releases](../../releases) 页面。

## 核心特性

- **三阶运行时调度（`chroot` → `proot · Shizuku` → 本地回退）**：按 `su -M`（KernelSU / Magisk / APatch mount-master）→ `su` → 非交互 `sudo -n` → `Shizuku UserService` 顺序探测。具备 root 时通过 `unshare -m` + `--make-rslave` 构建进程私有 mount namespace 运行原生 `chroot`；非 root 环境经用户授权 Shizuku 后，通过 `ShizukuShellService`（`u:r:shell:s0`）托管 `/data/local/tmp/dsh-mobile/bootstrap` 运行 `proot`。
- **容器运行时环境**：内置完整 Ubuntu 22.04 (aarch64) rootfs 与 Node.js `^24.22.3 || >=26.13.1`（默认软件源：USTC Ubuntu Ports / Node.js / Termux 镜像及 `npmmirror`）。初始化阶段写入 `APT::Sandbox::User "root"`、`/etc/hosts`、`/etc/resolv.conf` 与 IPv4 优先的 `/etc/gai.conf`，并在 Node 运行参数中注入 `NODE_OPTIONS=--dns-result-order=ipv4first`。
- **权限模型与 `link2symlink` 迁移**：`dsh` 工作目录固定为 `/home/dsh`。`chroot` 模式下动态将容器用户 `dsh` 的 UID/GID 同步至当前宿主 `AppUid`，结合 `aid_inet`（`3003`）、`/home/dsh` 的 `2755` setgid、`umask 0002` 与 `/opt/node` 属主同步保障进程间共享读写；从 `proot` 切换至原生 `chroot` 时，自动执行 `dsh-migrate-l2s.cjs` 将残留 `.l2s.*` 符号链接原子化为真实硬链接/普通文件，并维持 `.dsh/.credentials.yaml`（`0600`）与 `.gnupg`（`0700`）的严格属主权限。
- **存储挂载**：外部存储目录（需授权 `MANAGE_EXTERNAL_STORAGE`）与 `/sdcard/dsh-shared` 分别 bind mount 至容器 `/mnt/sd`（`/home/dsh/sd`）与 `/mnt/shared`（`/home/dsh/shared`）。
- **Material 3 Filled 原生界面**：`MainActivity`（启动页）、`SettingsActivity`（主配置页）与 `FileManagerActivity`（容器文件管理）统一采用标准 Material 3 Filled 样式（Filled Card / Filled Button / Filled TextField）、Material Icons 与 Material You 动态取色（Android 12+），并适配 `targetSdk = 36` Edge-to-Edge 安全内边距。
- **原生终端与文件管理**：`TerminalActivity` 提供持久化 bash 管道会话；`FileManagerActivity` 支持容器目录浏览、SAF 文件导入、导出至 `/mnt/shared` 与递归删除。
- **前台托管与异常隔离**：`HarnessService`（`foregroundServiceType="specialUse"`）持有 `dsh web`（以 `setpriv` 降权至 `dsh` UID 运行）与异步拉起的 `sshd`（监听 `127.0.0.1:8022`）。检测到插件导入失败（兼容 0.2.x loader 行与 0.3.x `startupDiagnostic`）时自动将该插件从 `dsh.profile.bundles` 隔离并重启，退出自动重拉上限为 5 次。
- **运行时覆盖层与沙箱策略**：默认注入 `DSH_PERMISSION_MODE=danger-full-access`；启动前基于 `assets/harness-overlay/manifest.tsv` 校验 `@deepseek-ai/dsh`（当前目标版本 `0.3.0-rc.2`）及文件 SHA-256，不一致时原子覆盖（保持 `0644` 权限）。

## 使用流程

1. 安装 APK，首次启动通过 `SetupActivity` 完成 rootfs、Node.js 24、`@deepseek-ai/dsh` 及 `openssh-server` 部署。
2. 常规启动时，`MainActivity` 探测运行时后端并拉起 `HarnessService`，待 `http://127.0.0.1:<port>/` 返回有效 HTTP 响应后自动跳转 `SettingsActivity`。
3. 启用外部存储挂载：在 **存储挂载** 中授予「所有文件访问权限」，配置外部目录后重启服务生效。
4. 运行时切换：Root 授权状态变更后，可在 **容器服务 → 运行时后端** 重新探测并在重启服务后应用。
5. 后台策略：在 **后台运行** 中配置电池优化豁免与系统自启动/后台活动权限，减少 OEM 后台进程清理。

## 构建说明

构建环境：JDK 17+、Android SDK 36（`compileSdk = 36`、`minSdk = 26`、`targetSdk = 36`）、Gradle 9.5.0（wrapper）、AGP 9.3.1。

> **非 Root 设备运行要求**：`targetSdk = 36` 已完整适配 Android 15/16 Edge-to-Edge 及前台服务类型声明；KernelSU / `su` 真 `chroot` 模式直接运行，非 root 设备在 Android 10+ 上需启动 **Shizuku** 并授予本应用授权后，以 `proot · Shizuku` 模式在 `/data/local/tmp/dsh-mobile/bootstrap` 下运行。

```bash
cd dsh-mobile
./gradlew :app:assembleRelease
# 构建产物位于 app/build/outputs/apk/release/app-release.apk
```

说明：aarch64 Linux 主机需通过 `-Pandroid.aapt2FromMavenOverride=<wrapper_script>` 指定转译后的 `aapt2`（例如 `qemu-x86_64`）；x86_64 主机与 GitHub Actions CI 可直接构建。

## 模块结构

- `RootDetector` — 探测 `su`（含 `-M` 参数）、`sudo`、busybox、`chroot`、`unshare -m` 与 Shizuku 可用性，输出 `CHROOT` / `SHIZUKU_PROOT` / `PROOT` 运行时描述。
- `ShizukuBridge` / `ShizukuShellService` / `ShizukuProcess` / `IShizukuShellService` — Shizuku Binder 客户端桥接与手写 AIDL 协议接口，托管 `u:r:shell:s0` 域下的进程生命周期、管道 I/O、安装流程与沙箱内文件代理。
- `ChrootRunner` — 管理 `bootstrap/chroot-exec.sh` 与 `dsh-migrate-l2s.cjs`，负责私有 mount namespace 构建、真 `chroot` 执行、pidfile 进程树回收、目录权限同步及安全卸载删除。
- `ProotRunner` — 容器进程统一调度入口（`chroot` / `proot · Shizuku` / 本地 `proot` 分发），负责 `dsh web`（含 `setpriv` 降权与 UID 同步）及 `sshd` 拉起。
- `BootstrapInstaller` — 执行 rootfs、`proot` 回退组件、Node.js 24、`@deepseek-ai/dsh` 与 `openssh-server` 的拉取、解压与环境初始化。
- `HarnessOverlay` / `HarnessOverlayAssets` — `assets/harness-overlay/` 覆盖层的解压、版本匹配、SHA-256 校验与原子写入。
- `NodePtyFixer` — `node-pty` 原生模块（`pty.node`）完整性检查与 `node-gyp` 重建。
- `HarnessService` — 前台托管服务，管理 `dsh web` / `sshd` 生命周期、异常插件隔离与有限次数重拉。
- `MainActivity` / `SettingsActivity` / `SetupActivity` / `TerminalActivity` / `FileManagerActivity` / `Ui` — 启动加载、配置管理、初始化向导、Shell 终端、容器文件管理及 Material 3 / Inset 公共组件。

## 上游仓库

DeepSeek Harness 核心实现（CLI / Web UI / 插件体系）参见 [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness) 及本仓库上游目录。
