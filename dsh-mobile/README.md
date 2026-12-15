# Harness（dsh-mobile）

[DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) 的 Android 容器服务端与管理端：App 内置 Ubuntu 22.04 (aarch64) 容器运行 Node.js + `@deepseek-ai/dsh web` 与 SSH 服务，启动时自动检测 `su` / `sudo`（优先适配 KernelSU）以真 **chroot** 模式运行，无可用 root 时自动回退 **proot**；移除内置 WebView 界面，服务就绪后自动进入原生 Material 3 设置页管理容器。

## 功能

- **chroot 优先 + proot 自动回退**：启动与安装期自动按 `su -M`（KernelSU / Magisk / APatch mount-master）→ `su` → 无密码 `sudo -n` 顺序探测 root 与 `chroot` 能力；具备权限时通过 `unshare -m` + `--make-rslave` 建立私有挂载命名空间运行真 `chroot`（绑定 `/dev`、`/dev/pts`、`/dev/shm`、`/proc`、`/sys`、`/tmp`），消除 proot 的系统调用兼容与性能损耗；无 root 时自动回退 `proot`
- **内置 Ubuntu 容器**：运行完整 Ubuntu 22.04 (aarch64) rootfs 与 Node.js 24.9+，首启联网下载（rootfs + Node.js + dsh），默认走国内镜像（rootfs/Node/Termux/apt 用中科大源，npm 用 npmmirror）；安装阶段自动配置 `APT::Sandbox::User "root"` 与 `/etc/hosts` 适配 Android 内核网络限制
- **干净工作目录**：dsh 的 HOME 与 cwd 是容器内独立的 `/home/dsh`（不用 `/root`，避免安装残留与 npm 缓存污染工作区）；chroot 模式下动态将容器内 `dsh` 用户 UID/GID 对齐到当前 App UID，并通过 `/home/dsh` setgid（`2755`）与 `umask 0002` 及 `/opt/node` 属主同步，保证 SSH 用户 `dsh`、root 进程与宿主机 App 侧读写均不发生权限冲突
- **SD 卡目录映射**：外置 SD 卡 bind 到容器 `/mnt/sd` 和工作目录内 `/home/dsh/sd`；`/sdcard/dsh-shared` 兜底映射到 `/mnt/shared` 与 `/home/dsh/shared`，方便传入/传出文件
- **Material 3 原生管理界面**：`MainActivity`（启动加载页）与 `SettingsActivity`（主管理页）采用标准 Material 3 控件与 **Material You** 动态取色（Android 12+ 自动跟随壁纸取色，Android 8–11 回退默认主题色）；服务就绪后自动从启动页跳转至设置页，集中管理运行模式探测、SD 映射、端口、服务启停/重启、SSH、后台保活、镜像源、运行/安装日志与容器重置
- **内置容器终端与文件管理器**：原生 `TerminalActivity` 与 `FileManagerActivity` 可直接在容器 `/home/dsh` 下执行命令或导入导出文件
- **前台服务保活**：容器由前台服务 `HarnessService` 持有，通知栏实时展示运行模式与端口并支持一键停止；`dsh web` 先启动，SSH 的 `openssh-server` 安装与启动在后台线程异步进行（写独立 `dsh-sshd.log`）
- **插件自愈**：当 `dsh web` 因用户插件加载失败崩溃（`failed to import loader entry <id> (<pkg>)`）时，服务自动将该插件从 profile 的 `dsh.profile.bundles` 临时摘除并重启，保证服务可用
- **容器 SSH**：`openssh-server` 随服务自启（仅监听 `127.0.0.1:8022`），已为 `dsh` 用户适配 Android `aid_inet`（3003）网络组；本机终端/Termux 可直接 `ssh dsh@127.0.0.1 -p 8022`（普通用户与 `root` 同密码均可登录），电脑可走 `adb forward`；密码首次自动生成，设置页可查看、复制与修改端口
- **命令沙箱配置**：容器启动默认设置 `DSH_PERMISSION_MODE=danger-full-access`，避免手机容器内因缺少 bwrap/Landlock 导致命令被拒
- **本仓库补丁包（harness overlay）**：APK 携带由 `dsh-mobile/tools/build-harness-overlay.mjs` 导出的 `assets/harness-overlay/`（含逐文件 sha256 清单与目标 harness 版本），安装与服务启动前自动核对版本并按哈希校验覆写容器内对应包（当前为 `@deepseek-ai/dsh-fs-local`）

## 使用

1. 安装 APK，首次启动进入安装向导（`SetupActivity`），等待 rootfs、Node.js 24、`@deepseek-ai/dsh` 及 SSH 下载安装完成
2. 之后每次打开应用，`MainActivity` 会先探测运行环境（`chroot · KernelSU` / `chroot` / `proot`）并拉起前台服务；服务 HTTP 就绪后自动进入 `SettingsActivity` 设置页
3. 需要从本地浏览器或外部客户端访问 Web 后端时，服务默认监听 `http://127.0.0.1:3080`（端口可在设置页修改，认证日志位于 `dsh-web.log`）
4. 需要 SD 卡映射：设置 → 开启「所有文件访问权限」→ 选择外置 SD 目录 → 重启服务
5. 容器内访问宿主机文件：`/mnt/sd`（外置 SD）、`/mnt/shared`（共享存储 `dsh-shared`）；工作目录 `/home/dsh` 下的 `sd/` 与 `shared/` 是同样两个入口
6. 划卡清任务后服务被杀是 OEM 行为：到 设置 → 后台保活 里将「忽略电池优化」加入白名单，并按引导开启「自启动 / 允许后台活动」
7. 在 ROOT 权限变化（例如在 KernelSU 管理器中授予或收回权限）后，可在设置页点击「运行模式」重新探测并在重启服务后生效

## 构建

环境：JDK 17+、Android SDK 36（`compileSdk = 36`、`minSdk = 26`、`targetSdk = 28`，为满足 Android 10+ SELinux 对应用私有目录二进制 `exec` 的限制，不可升至 29+）、Gradle 9.5.0（自带 wrapper）、AGP 9.3.1。

```bash
cd dsh-mobile
./gradlew :app:assembleRelease
# 输出 app/build/outputs/apk/release/app-release.apk
```

注意：aarch64 Linux 主机（Google 只发布 x86_64 `aapt2`）需配合二进制转译执行 `aapt2`，可通过 `-Pandroid.aapt2FromMavenOverride=<wrapper脚本>` 覆盖（如本机无 `box64` 时使用 `qemu-x86_64` 包装脚本；x86_64 主机与 CI 直接构建即可）。签名配置在 `app/build.gradle.kts`（仓库自带调试级 `dsh-mobile.keystore`，正式发布请自行替换）。

## 门禁（改工具脚本或补丁层后运行）

离线校验脚本位于 `dsh-mobile/tools/`：

```bash
node dsh-mobile/tools/verify-tool-scripts.mjs       # 工具脚本语法校验
```

修改 `dsh-mobile/tools/build-harness-overlay.mjs` 中的 `OVERLAY_PACKAGES` 后，依次执行：

```bash
pnpm run build:lib:host
node dsh-mobile/tools/build-harness-overlay.mjs
node dsh-mobile/tools/verify-harness-overlay.mjs    # 需要 PATH 上有 javac
```

## 结构

- `RootDetector` — 启动期与设置页探测 `su`（优先 KernelSU `-M`）/ `sudo`、busybox、`chroot` 与 `unshare -m` 能力，决定 `CHROOT` 或 `PROOT`
- `ChrootRunner` — 生成并执行 `bootstrap/chroot-exec.sh`，在隔离挂载命名空间中挂载系统/存储目录并运行真 `chroot`，提供 pidfile 进程树清理、陈旧 apt 清理、属主同步及卸载删除
- `ProotRunner` — 容器统一调度入口（有可用 root 走 `ChrootRunner`，否则自动回退 `proot`），负责启动 `dsh web` 与容器 `sshd`
- `BootstrapInstaller` — 下载/解压 rootfs、proot（回退组件）、Node.js 24，配置 apt/hosts，安装 `@deepseek-ai/dsh` 与 SSH 并应用补丁包
- `HarnessOverlay` + `HarnessOverlayAssets` — `assets/harness-overlay/` 补丁包按版本与 sha256 校验覆盖容器内包
- `NodePtyFixer` — `node-pty` 原生模块（`pty.node`）自检与 `node-gyp` 重建
- `HarnessService` — 前台服务持有容器进程，记录运行模式、隔离崩溃插件、退出自动重启（上限 5 次）
- `MainActivity` — 标准 Material 3 启动加载页（Material You 动态取色），检测运行环境并等待服务就绪后自动跳转 `SettingsActivity`
- `SettingsActivity` — 标准 Material 3 设置页（Material You 动态取色）：运行模式、SD 映射、端口、服务控制、SSH 信息、后台保活、镜像、日志、终端/文件管理器入口与重置
- `SetupActivity` / `TerminalActivity` / `FileManagerActivity` — 首启安装向导、原生容器终端与宿主机/容器文件管理器
