# Harness（dsh-mobile）/ Harness for Android

> 本仓库是 [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness) 的下游分支，Android 端代码位于 [`dsh-mobile/`](dsh-mobile/)。上游代码保持原样，移动端相关改动都在 `dsh-mobile/` 目录内。
> This is a downstream fork of [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness) with an Android port under [`dsh-mobile/`](dsh-mobile/). Upstream code is kept untouched; everything mobile lives in that directory.

**中文**：DeepSeek Harness 的 Android 容器服务端与管理端。App 内置 Ubuntu 22.04 (aarch64) 容器运行 Node.js + `@deepseek-ai/dsh web` 与 SSH 服务；启动时自动检测 `su` / `sudo`（优先适配 KernelSU）以真 **chroot** 模式运行，无可用 root 时自动回退 **proot**；移除内置 WebView 界面，服务就绪后直接进入采用标准 Material 3 与 Material You 动态取色的原生设置页（`SettingsActivity`），默认走国内镜像，支持容器 SSH、原生终端、文件管理与后台保活。

**English**: An Android container host and manager for DeepSeek Harness. It runs Node.js, `@deepseek-ai/dsh web`, and SSH inside an Ubuntu 22.04 (aarch64) container; on startup it probes `su` / `sudo` (prioritizing KernelSU) to run via native **chroot** in an isolated mount namespace and automatically falls back to **proot** when root is unavailable. The built-in WebView UI has been removed—once the service is ready, the app opens a standard Material 3 settings screen (`SettingsActivity`) with Material You dynamic colors, China-friendly mirrors, container SSH, a native terminal, a file manager, and background keep-alive.

## 下载

见 [Releases](../../releases) 页面，下载最新 APK 安装。

## 功能

- **chroot 优先 + proot 自动回退**：启动与安装期按 `su -M`（KernelSU / Magisk / APatch mount-master）→ `su` → 无密码 `sudo -n` 顺序探测；具备 root 时通过 `unshare -m` + `--make-rslave` 私有挂载命名空间运行真 `chroot`，消除 proot 的系统调用限制与开销；无 root 时自动回退 `proot`
- **内置 Ubuntu 容器**：完整 Ubuntu 22.04 (aarch64) rootfs + Node.js 24.9+，默认走国内镜像（中科大源 / npmmirror），并自动配置 `APT::Sandbox::User "root"` 与 `/etc/hosts`
- **干净工作目录**：dsh 的 HOME 与 cwd 为容器内 `/home/dsh`，chroot 模式下动态将 `dsh` UID/GID 对齐至当前 App UID，并配合 `/home/dsh` setgid 与 `umask 0002` 保障容器与 App 侧共享读写
- **SD 卡目录映射**：外置 SD 卡 bind 到 `/mnt/sd` 与 `/home/dsh/sd`；`/sdcard/dsh-shared` 兜底映射到 `/mnt/shared` 与 `/home/dsh/shared`
- **Material 3 + Material You 原生界面**：`MainActivity`（启动页）与 `SettingsActivity`（主界面）采用标准 Material 3 控件与壁纸动态取色（Android 12+），提供运行模式探测/展示、服务启停与重启、日志查看、端口/镜像配置与容器重置
- **原生终端与文件管理器**：内置 `TerminalActivity` 与 `FileManagerActivity`，不依赖 Web UI 即可操作容器与传输文件
- **前台服务保活与插件自愈**：`HarnessService` 持有容器进程并在通知栏展示运行模式与端口；检测到失败插件（`failed to import loader entry`）时自动从 profile 临时隔离并重启
- **容器 SSH**：`openssh-server` 随服务自启（监听 `127.0.0.1:8022`），已为 `dsh` 用户适配 Android `aid_inet`（3003）组；支持本机 Termux 直连与 `adb forward`
- **命令沙箱配置与补丁包自愈**：默认设置 `DSH_PERMISSION_MODE=danger-full-access`，并通过 `assets/harness-overlay/` 按 sha256 清单自动校验并覆盖容器内补丁包

## 使用

1. 安装 APK，首次启动进入安装向导（`SetupActivity`），等待容器与 dsh 安装完成
2. 日常启动时，`MainActivity` 自动探测 `su` / `sudo` 环境并拉起容器服务，就绪后自动跳转 `SettingsActivity`
3. 需要 SD 卡映射：设置 → 开启「所有文件访问权限」→ 选择外置 SD 目录 → 重启服务
4. 授予或收回 root 权限后，可在设置页点击「运行模式」重新检测并在重启服务后生效
5. 后台保活：在设置 → 后台保活 中开启「忽略电池优化」及系统「自启动 / 允许后台活动」

## 构建

环境：JDK 17+、Android SDK 36（`compileSdk = 36`、`minSdk = 26`、`targetSdk = 28`，受 Android 10+ SELinux `exec` 限制不可升至 29+）、Gradle 9.5.0（自带 wrapper）、AGP 9.3.1。

```bash
cd dsh-mobile
./gradlew :app:assembleRelease
# 输出 app/build/outputs/apk/release/app-release.apk
```

注意：aarch64 Linux 主机需通过 `-Pandroid.aapt2FromMavenOverride=<wrapper脚本>` 提供 `aapt2` 转译（如 `qemu-x86_64` 或 `box64`）；x86_64 主机与 CI 可直接构建。

## 结构

- `RootDetector` — 启动期与设置页自动探测 `su`（优先 KernelSU）/ `sudo` 与 chroot/unshare 能力，无 root 时回退 `proot`
- `ChrootRunner` — 维护 `chroot-exec.sh`，负责私有挂载命名空间、真 `chroot` 执行、pidfile 进程树回收及属主同步
- `ProotRunner` — 容器统一调度入口（chroot / proot），启动 `dsh web` 与容器 `sshd`
- `BootstrapInstaller` — 下载/解压 rootfs、proot（回退组件）、Node.js 24，安装 `@deepseek-ai/dsh` 与 SSH 并应用补丁包
- `HarnessOverlay` / `HarnessOverlayAssets` — `assets/harness-overlay/` 补丁校验与覆盖
- `NodePtyFixer` — `node-pty` 原生模块自检与重建
- `HarnessService` — 前台服务持有容器进程，记录运行模式、隔离异常插件、退出自动重启
- `MainActivity` — 标准 Material 3 启动加载页（Material You 动态取色），检测运行环境后自动跳转 `SettingsActivity`
- `SettingsActivity` — 标准 Material 3 设置主界面（Material You 动态取色）
- `SetupActivity` / `TerminalActivity` / `FileManagerActivity` — 安装向导、原生容器终端与文件管理器

## 上游

DeepSeek Harness 本体（CLI / Web UI / 插件体系）见上游仓库 [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness) 及本仓库其余目录。
