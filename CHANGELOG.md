# Harness (dsh-mobile) Changelog

All notable downstream changes to Harness (`dsh-mobile`) are documented here.
Generated automatically from Conventional Commits.

## [1.0.49-Alpha] - 2026-12-29

### Bug Fixes

- **mobile**: Avoid Toybox tr spin loop on /proc cmdline reads and reduce steady-state scans ([`14318f7e`](https://github.com/zzChumo/deepseek-harness-mobile/commit/14318f7e5aab4b9381966c58e850352075cefa1c))
- **mobile**: Lower watchdog startup grace and note VPN startup caveat in settings ([`0562617f`](https://github.com/zzChumo/deepseek-harness-mobile/commit/0562617f55659305a9fdbea3a1c67512a43666ad))

### Refactoring

- **mobile**: Deduplicate UI helpers and simplify service and activity logic ([`3e1a9692`](https://github.com/zzChumo/deepseek-harness-mobile/commit/3e1a96920ebd66a1860d3305398e83f016f83290))

### Miscellaneous

- **mobile**: Bump version to 1.0.49-Alpha (10490) ([`4f08babb`](https://github.com/zzChumo/deepseek-harness-mobile/commit/4f08babbaabbb9b764e5e05817decff21dc8ba22))

## [1.0.48-Beta-1] - 2026-12-27

### Bug Fixes

- **mobile**: Harden HTTP probe and watchdog restart policy ([`7dfac82d`](https://github.com/zzChumo/deepseek-harness-mobile/commit/7dfac82dd2be37c3a192b0ac27d00474be86ad30))

## [1.0.48-Beta] - 2026-12-27

### Bug Fixes

- **mobile**: Use direct loopback socket for HTTP probe and add watchdog toggle ([`86e18676`](https://github.com/zzChumo/deepseek-harness-mobile/commit/86e186767d33dba5385996cdb069a635e1f8e35d))

### Miscellaneous

- **mobile**: Bump version to 1.0.48-Beta (10481) ([`1b89dcf6`](https://github.com/zzChumo/deepseek-harness-mobile/commit/1b89dcf6fc7f13f70a4bc6fb301f2edbf4b8a633))

## [1.0.48-Alpha] - 2026-12-27

### Features

- **mobile**: Add configurable V8 heap limit, HTTP watchdog recovery, and port-release wait ([`55d66b77`](https://github.com/zzChumo/deepseek-harness-mobile/commit/55d66b77ca504b482878cfe0b27197723c507161))

### Bug Fixes

- **mobile**: Prevent duplicate settings launch, trim log dialogs, and refine labels ([`554f281e`](https://github.com/zzChumo/deepseek-harness-mobile/commit/554f281efee8f936787155a35c82bac2ad082805))

### Documentation

- Update README notices and ignore backup files ([`b83b822a`](https://github.com/zzChumo/deepseek-harness-mobile/commit/b83b822a0b00b8a27f39b892800e138fab58d2e2))

### Miscellaneous

- **mobile**: Bump version to 1.0.48-Alpha (10480) ([`703c935f`](https://github.com/zzChumo/deepseek-harness-mobile/commit/703c935f527fa7b87b50b768cc6477e38d3ccb47))

## [1.0.47-Alpha] - 2026-12-24

### Features

- **mobile**: Add sshd supervisor, boost chroot process priority, and retain terminal focus ([`496a36a1`](https://github.com/zzChumo/deepseek-harness-mobile/commit/496a36a14257918c0eddaff5fee356d15728f816))

### CI & Packaging

- Remove unused upstream workflows ([`7f29d6cb`](https://github.com/zzChumo/deepseek-harness-mobile/commit/7f29d6cb2fddb0c9038f907baef0724963c87bf3))
- Remove broken opencode workflow ([`430057d1`](https://github.com/zzChumo/deepseek-harness-mobile/commit/430057d169985d279a39bdf7a5c91e2982e6fc85))

### Miscellaneous

- **mobile**: Bump version to 1.0.47-Alpha (10471) ([`4c532ed5`](https://github.com/zzChumo/deepseek-harness-mobile/commit/4c532ed56c0f1266888169e168bb9baba2f81100))

## [1.0.46-Release] - 2026-12-19

### Bug Fixes

- **mobile**: Align terminal header, input prompt, and send button ([`a10562f2`](https://github.com/zzChumo/deepseek-harness-mobile/commit/a10562f2aa1994b3fd7767cd4200f06bf812dea8))

### Miscellaneous

- **mobile**: Bump version to 1.0.46-Release (10463) ([`23c5b887`](https://github.com/zzChumo/deepseek-harness-mobile/commit/23c5b88704beb1255238e7e98e06e64494eb0734))

## [1.0.46-Beta] - 2026-12-19

### Bug Fixes

- **mobile**: Stabilize status detection and theme terminal with dark Material You ([`e54ec701`](https://github.com/zzChumo/deepseek-harness-mobile/commit/e54ec7011c6525a9343ee5e81288998f8e183299))

### Miscellaneous

- **mobile**: Bump version to 1.0.46-Beta (10462) ([`ce7a9604`](https://github.com/zzChumo/deepseek-harness-mobile/commit/ce7a9604fd4e850b7852c8c071957f8d4d11897e))
- Ignore AGENTS.md, CLAUDE.md, and packaging keyrings ([`c4287690`](https://github.com/zzChumo/deepseek-harness-mobile/commit/c4287690e715cf67f2c176bd9eee03cc244a16eb))

## [1.0.46-Alpha] - 2026-12-18

### Features

- **mobile**: Add Shizuku proot runtime, adapt dsh 0.3.0-rc.2, fix container env preservation, and bump to 1.0.46-Alpha ([`3045f3c8`](https://github.com/zzChumo/deepseek-harness-mobile/commit/3045f3c89e3306c8526be9f990eb829a4d629713))

## [1.0.45] - 2026-12-15

### Features

- **mobile**: Target SDK 36, switch M3 UI to filled, and migrate proot link2symlink files ([`149a56c2`](https://github.com/zzChumo/deepseek-harness-mobile/commit/149a56c2716031171bfdc9b001fbad0f54cf204d))
- **mobile**: Add chroot runtime with proot fallback, Material 3 UI, and remove WebView ([`7cbe4986`](https://github.com/zzChumo/deepseek-harness-mobile/commit/7cbe498620b556f14139c309752179579b989344))

### Bug Fixes

- **mobile**: Stop widening private file modes and self-heal .credentials.yaml and .gnupg ([`ad830918`](https://github.com/zzChumo/deepseek-harness-mobile/commit/ad830918622cef6a9678b7e26a95f520b9353b56))
- **mobile**: Run chroot dsh web as dsh UID, prefer IPv4, clean orphan pids, and refresh task label ([`57b9fa35`](https://github.com/zzChumo/deepseek-harness-mobile/commit/57b9fa354d5332d59fb4af4694a46e9da9495918))
- **mobile**: Preserve tar modes and sync dsh UID/setgid in chroot ([`36a3a075`](https://github.com/zzChumo/deepseek-harness-mobile/commit/36a3a0756f5b6409a32afa99e855de560fc9a591))
- **mobile**: Define harnessTonalButtonStyle for Material 3 tonal buttons ([`66a1cba2`](https://github.com/zzChumo/deepseek-harness-mobile/commit/66a1cba294fac4be5d5b41c39ce106aa8eda7579))

### Performance

- **mobile**: Reduce memory footprint and improve code readability ([`a0551ac5`](https://github.com/zzChumo/deepseek-harness-mobile/commit/a0551ac5aa4670328bf6524c751ba08a2ab710f9))

### CI & Packaging

- **mobile**: Add Mobile CI and automated changelog workflows ([`a0baffed`](https://github.com/zzChumo/deepseek-harness-mobile/commit/a0baffed508b90f2bd66a6796eefe3156f7338fc))

### Documentation

- Update READMEs for chroot runtime, Material 3 UI, and WebView removal ([`66c51788`](https://github.com/zzChumo/deepseek-harness-mobile/commit/66c517885b07752a7773df34416abeb6df3c659a))
- Adapt AGENTS.md for downstream dsh-mobile workflow ([`ccc7a9cf`](https://github.com/zzChumo/deepseek-harness-mobile/commit/ccc7a9cf08833d33c9376bd345bc7afb91ac011c))

### Miscellaneous

- **mobile**: Restrict AGENTS.md scope, expand .gitignore, and bump to 1.0.44 ([`41d48613`](https://github.com/zzChumo/deepseek-harness-mobile/commit/41d48613112864a382ef5787c0dae0f2d69d9c3d))
