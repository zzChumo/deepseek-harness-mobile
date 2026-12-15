# Repository workflow (DSH Mobile — downstream fork)

This repository is the downstream fork of `Ajwyunsx/deepseek-harness-mobile` (Android container port of `deepseek-ai/deepseek-harness`). Android code lives in `dsh-mobile/`; upstream harness workspaces live in `packages/`.

Workspace-wide rules (political topics, no unrequested changes, reuse before writing, `session_logs_search` for missing facts, Conventional Commits) live in `/home/dsh/test/AGENTS.md`; if the two ever disagree, the workspace file wins.

## Scope & reuse

- Working directory is strictly restricted to `/home/dsh/test/dsh-mobile/`. Do not modify, create, or delete any files outside this project directory unless explicitly requested.
- Reuse existing helpers in `dsh-mobile/` or upstream `packages/` before writing new implementations.
- Only read [docs/architecture.md](docs/architecture.md) and [docs/defensive-patterns/README.md](docs/defensive-patterns/README.md) when modifying `packages/`.

## Branch & commit policy

- `origin` (`https://github.com/zzChumo/deepseek-harness-mobile`) currently has `master` only (shallow clone `--depth=1`). Commit and push to `master` unless explicitly instructed to use another branch.
- Upstream (`Ajwyunsx/deepseek-harness-mobile` / `deepseek-ai/deepseek-harness`) is read-only; never merge it without explicit instruction.
- Commit messages: English, Conventional Commits (`<type>[optional scope]: <description>`, e.g. `feat(mobile): ...`, `fix(mobile): ...`, `chore: ...`).

## Build & verification

Android module (`dsh-mobile/`): Gradle `9.5.0` wrapper, AGP `9.3.1`, `compileSdk = 36`, `minSdk = 26`, **`targetSdk = 28`** (must remain `<= 28` so Android 10+ SELinux permits `exec` of `proot`/`node` in app-private storage).

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export GRADLE_USER_HOME=/root/.gradle
export ANDROID_HOME=/opt/android-sdk
export PATH=$JAVA_HOME/bin:$PATH

# aarch64 host note: repo dsh-mobile/tools/aapt2 uses box64 (not installed here);
# use /opt/aapt2wrap/aapt2 (qemu-x86_64) instead when invoking Gradle on this host:
cd /home/dsh/test/dsh-mobile/dsh-mobile
./gradlew compileDebugJavaWithJavac -Pandroid.aapt2FromMavenOverride=/opt/aapt2wrap/aapt2
```

Offline checks in `dsh-mobile/tools/` (run the ones matching your changes):

```bash
node dsh-mobile/tools/verify-tool-scripts.mjs       # tool script syntax
```

If `OVERLAY_PACKAGES` in `dsh-mobile/tools/build-harness-overlay.mjs` changed:

```bash
pnpm run build:lib:host
node dsh-mobile/tools/build-harness-overlay.mjs
node dsh-mobile/tools/verify-harness-overlay.mjs    # requires javac on PATH
```

## Packaging & release (requires explicit permission)

- **Never build APKs (`:app:assembleRelease`) or publish GitHub Releases on your own initiative.** Wait for an explicit request in the current turn.
- `dsh-mobile/app/build.gradle.kts` currently uses the repo's debug-grade `dsh-mobile.keystore`; never commit production keystores or passwords.

## Pushing code & credentials

- **Plain `git push` over HTTPS only; never upload code via the GitHub API.**
- Release metadata on an existing tag is the sole API exception, and only when a release was explicitly requested.
- If a push fails for network reasons, stop and ask before any single-operation API fallback.
- `origin` uses `/home/dsh/test/.git-credentials` (`zzChumo`). Never paste tokens or passwords into the repo, `AGENTS.md`, logs, or chat; if a tool needs a token, read it into a mode-600 temp file (`/tmp/.t`) and delete it immediately after use.
