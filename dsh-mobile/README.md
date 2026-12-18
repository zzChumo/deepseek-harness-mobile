# Harness（`dsh-mobile`）

[DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) 的 Android 容器宿主与管理端：内置 Ubuntu 22.04 (aarch64) rootfs 运行 Node.js 24、`@deepseek-ai/dsh web` 与 OpenSSH 服务；启动时按 `su` / `sudo`（真 `chroot`）→ **Shizuku**（`UserService` + `proot`，运行于 `/data/local/tmp/dsh-mobile/bootstrap`）→ 本地回退顺序探测运行时环境。原内置 WebView 已移除，服务就绪后自动进入采用标准 Material 3 Filled 样式的控制界面（`SettingsActivity`）。

## 技术特性

- **三阶调度（`chroot` → `proot · Shizuku` → 本地 `proot`）**：初始化与启动阶段按 `su -M`（KernelSU / Magisk / APatch mount-master）→ `su` → 非交互 `sudo -n` → `Shizuku UserService` 顺序探测。具备 root 时通过 `unshare -m` + `mount --make-rslave /` 运行原生 `chroot`；非 root 设备激活并授权 Shizuku 后，通过 `ShizukuShellService`（`u:r:shell:s0`，UID 2000）在 `/data/local/tmp/dsh-mobile/bootstrap` 托管容器与 `proot`（规避 `targetSdk = 36` 下 `untrusted_app` 私有目录 `exec` 限制），支持通过 `ParcelFileDescriptor` 管道代理终端交互、安装事件及文件管理操作。
- **容器运行时构建**：部署完整 Ubuntu 22.04 (aarch64) rootfs 与 Node.js `^24.22.3 || >=26.13.1`，默认指向国内镜像（USTC Ubuntu Ports / Node.js / Termux 镜像及 `npmmirror`）；自动配置 `APT::Sandbox::User "root"`、`/etc/hosts`、实体 `/etc/resolv.conf` 与 IPv4 优先的 `/etc/gai.conf`，并设置 `NODE_OPTIONS=--dns-result-order=ipv4first` 以规避部分 Android VPN 下的 `tun0` IPv6 路由异常。
- **权限模型与 `link2symlink` 迁移**：容器工作目录固定为 `/home/dsh`。`chroot` 模式下动态同步 `dsh` 用户的 UID/GID 至当前宿主 `AppUid`，加入 `aid_inet`（`3003`）组，结合 `/home/dsh` setgid（`2755`）、`umask 0002` 与 `/opt/node` 属主同步确保宿主机 App 与容器进程间可协同读写，同时自愈 `.dsh/.credentials.yaml`（`0600`）与 `.gnupg`（`0700`）。从 `proot` 切换至 `chroot` 时，自动执行 `dsh-migrate-l2s.cjs` 将 `--link2symlink` 生成的 `.l2s.*` 符号链接原子实体化为硬链接或普通文件，解决跨模式切换后的历史会话、附件及 pnpm 插件不可读问题。
- **存储挂载**：外部存储目录（需授权 `MANAGE_EXTERNAL_STORAGE`）bind mount 至 `/mnt/sd` 及 `/home/dsh/sd`；`/sdcard/dsh-shared` 默认挂载至 `/mnt/shared` 及 `/home/dsh/shared`。
- **Material 3 Filled 原生界面**：`MainActivity`（启动页）、`SettingsActivity`（主配置页）与 `FileManagerActivity`（容器文件管理）统一使用标准 Material 3 Filled 组件（Filled Card / Filled Button / Filled TextField）、Material Icons 与 Material You 动态取色（Android 12+）；全面适配 `targetSdk = 36` Edge-to-Edge 系统栏与输入法安全内边距。
- **容器终端与文件管理**：`TerminalActivity` 提供基于管道的持久化 bash 会话；`FileManagerActivity` 支持容器文件树浏览、SAF 多文件导入、导出至 `/mnt/shared`、新建目录与递归删除。
- **前台托管与自愈机制**：`HarnessService`（`foregroundServiceType="specialUse"`）以 `setpriv` 降权至 `dsh` UID 运行 `dsh web`，并在独立线程异步维护 `openssh-server`（日志分离至 `dsh-web.log` 与 `dsh-sshd.log`）。当 `dsh web` 因插件导入失败（兼容 0.2.x loader 行与 0.3.x `startupDiagnostic`）退出时，自动从 `dsh.profile.bundles` 隔离故障插件并重启，常规崩溃自动重拉上限为 5 次。
- **容器 SSH 服务**：`openssh-server` 仅监听 `127.0.0.1:8022`（端口可配），首次读取时生成随机高熵密码并持久化；支持本机终端直连与 `adb forward` 端口转发，`dsh` 与 `root` 账户均可登录。
- **沙箱策略与覆盖层同步**：容器环境注入 `DSH_PERMISSION_MODE=danger-full-access`；启动前解包 `assets/harness-overlay/`，按目标版本（当前为 `0.3.0-rc.2`）与 SHA-256 清单核对并原子覆盖容器中对应包文件（显式设置 `0644` 读权限），当前覆盖包为 `@deepseek-ai/dsh-fs-local`（注入无硬链接 `linkFileWithFallback` 降级）。

## 使用说明

1. 安装 APK，首次运行进入 `SetupActivity` 完成 rootfs、Node.js 24、`@deepseek-ai/dsh` 及 `openssh-server` 部署。
2. 常规启动由 `MainActivity` 探测运行环境并启动 `HarnessService`，轮询 `http://127.0.0.1:<port>/` 就绪后自动跳转至 `SettingsActivity`。
3. 本地客户端或浏览器可直连 `http://127.0.0.1:3080`（默认端口，认证 URL 与日志输出至 `dsh-web.log`）。
4. 外部存储挂载路径：在 **存储挂载** 中开启「所有文件访问权限」并选择外部目录，重启服务后可通过容器 `/mnt/sd`（`/home/dsh/sd`）及 `/mnt/shared`（`/home/dsh/shared`）读写宿主文件。
5. 后台保活配置：在 **后台运行** 中开启电池优化豁免，并前往系统应用详情授予自启动及后台活动权限。
6. 运行时切换：变更 KernelSU / `su` 授权后，在 **容器服务 → 运行时后端** 点击重新探测，随后重启服务即可切换后端。

## 构建说明

构建依赖：JDK 17+、Android SDK 36（`compileSdk = 36`、`minSdk = 26`、`targetSdk = 36`）、Gradle 9.5.0（wrapper）、AGP 9.3.1。

> **SELinux 与非 Root 运行说明**：`targetSdk = 36` 下应用主体处于 `untrusted_app` 域，Android 10+ SELinux 会阻止直接在 `filesDir` 中执行 `proot`。非 root 设备可先启动 **Shizuku**（无线调试或 ADB 激活）并在应用内授予 Shizuku 权限，应用将自动切换至 `proot · Shizuku` 模式运行；如需纯离线免 Shizuku 回退，可自行在 `app/build.gradle.kts` 将 `targetSdk` 降回 `28`。

```bash
cd dsh-mobile
./gradlew :app:assembleRelease
# 输出路径：app/build/outputs/apk/release/app-release.apk
```

aarch64 Linux 构建主机需通过 `-Pandroid.aapt2FromMavenOverride=<wrapper_script>` 指定经转译的 `aapt2`（例如 `qemu-x86_64`）；x86_64 主机与 CI 环境无需额外参数。签名配置位于 `app/build.gradle.kts`（仓库内置调试签名密钥 `dsh-mobile.keystore`，正式分发请替换为独立发布密钥）。

## 验证门禁

工具脚本与覆盖层离线检查位于 `dsh-mobile/tools/`：

```bash
node dsh-mobile/tools/verify-tool-scripts.mjs       # 校验 tools/*.mjs 语法
```

若变更了 `dsh-mobile/tools/build-harness-overlay.mjs` 中的 `OVERLAY_PACKAGES`，须按序重建并执行覆盖层回归检查：

```bash
pnpm run build:lib:host
node dsh-mobile/tools/build-harness-overlay.mjs
node dsh-mobile/tools/verify-harness-overlay.mjs    # 需确保 PATH 中存在 javac
```

## 类职责划分

- `RootDetector` — 探测 `su`（优先 KernelSU `-M`）、`sudo`、busybox、`chroot`、`unshare -m` 与 Shizuku 可用性，生成 `CHROOT` / `SHIZUKU_PROOT` / `PROOT` 运行时环境描述符。
- `ShizukuBridge` / `ShizukuShellService` / `ShizukuProcess` / `IShizukuShellService` / `HarnessApp` — 封装 Shizuku 授权回调、手写 Binder 接口与 `UserService` 生命周期，在 `/data/local/tmp/dsh-mobile` 沙箱中执行 `proot` 进程、安装自愈与容器文件代理。
- `ChrootRunner` — 维护 `bootstrap/chroot-exec.sh` 与 `dsh-migrate-l2s.cjs`，负责私有挂载命名空间搭建、真 `chroot` 执行、pidfile 进程树回收、`link2symlink` 实体化迁移、目录权限同步及卸载删除。
- `ProotRunner` — 容器调度统一入口（`chroot` / `proot · Shizuku` / 本地 `proot` 分发），负责 `dsh web`（含 `setpriv` 降权与 UID 同步）及 `sshd` 进程启动。
- `BootstrapInstaller` — 负责 rootfs、`proot` 回退组件、Node.js 24、`@deepseek-ai/dsh` 与 `openssh-server` 的下载、解压、权限还原及基础配置写入。
- `HarnessOverlay` / `HarnessOverlayAssets` — `assets/harness-overlay/` 覆盖层解包、版本校验、SHA-256 比对与原子写入。
- `NodePtyFixer` — 检测 `pty.node` 缺失并通过 `node-gyp` 离线/镜像回退重建 `node-pty` 原生模块。
- `HarnessService` — Android 前台服务宿主，管理 `dsh web` 与 `sshd` 进程生命周期、通知状态更新、故障插件隔离及有限重拉。
- `MainActivity` / `SettingsActivity` / `SetupActivity` / `TerminalActivity` / `FileManagerActivity` / `Ui` — 启动加载、配置管理、初始化部署、原生终端、容器文件管理及 Material 3 / SystemBar Insets 公共辅助类。
