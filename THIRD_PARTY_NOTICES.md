# 第三方许可声明

> 状态：阶段 0（L0）已完成真机基线与加固补丁同步（CI 云端自动编译真实 16 KB 对齐 PRoot 二进制并归档源码与构建脚本）。
> 维护规则见 [第三方许可与合规](docs/03-工程/06-第三方许可与合规.md)。

## 本项目许可

本项目主仓采用 MIT License，全文见 [LICENSE](LICENSE)（版权持有人：`chen121212dong`，2026）。

## PRoot（GPL-2.0-or-later）与 talloc（LGPL-3.0-or-later）

本项目以独立原生二进制/独立进程方式分发 PRoot。上游 `termux/proot` 采用 GNU General Public License v2.0 or later（`GPL-2.0-or-later`），其静态链接的内存池依赖 `talloc` 采用 `LGPL-3.0-or-later`；二者静态链接组合后的 `libproot.so` 产物遵循 `GPL-3.0` 兼容条款分发，独立于本主仓 MIT 许可。

- 组件名称：PRoot（含独立 unbundled loader，`PROOT_LOADER`）+ 静态链接 `libtalloc.a`
- 上游版本与源码锁定（由 `scripts/build_proot_arm64.sh` 与 `.github/workflows/build-proot-arm64.yml` 在云端校验 SHA-256 并自动归档，同时归档构建脚本 `scripts/build_proot_arm64.sh` 及内联 `replace.h` 胶水代码）：
  - `termux/proot` `v5.1.107.105`（未修改）：`https://github.com/termux/proot/archive/v5.1.107.105.zip`，源码 SHA-256：`d41ccba799f2998b19f13b89cf1bcc756cdd1f264f8d74f41fbf6bcf77990971`
  - Samba `talloc` `2.5.0`（未修改，经 `build_proot_arm64.sh` 静态编译）：`https://www.samba.org/ftp/talloc/talloc-2.5.0.tar.gz`，源码 SHA-256：`912afa237510ae542a7733998eb18a12bcda35ab6729c8e2ddb43e8d0ebab007`
- 16 KB 对齐构建参数：Android NDK（API 26+），`PROOT_UNBUNDLE_LOADER=/usr/libexec/proot`，`LDFLAGS` 与 `LOADER_LDFLAGS` 均显式注入 `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`。
- 仓库与云端产物区分：
  - Git 源码树中 `android/core-runtime/src/main/jniLibs/arm64-v8a/libproot.so`（4104 B）与 `libproot-loader.so`（4159 B）保持为轻量 16 KB ELF64 单元验证桩，不向主仓提交大体积二进制；
  - GitHub Actions 流水线（`stage0-ci.yml` 与 `build-proot-arm64.yml`）在 `:app:assembleDebug` 打包前自动交叉编译真实 16 KB 对齐 `libproot.so` 与 `libproot-loader.so` 并通过 `scripts/check_16kb_alignment.py` 与体积下限及 stub 指纹审计，随 APK 一同归档 `COPYING.GPL-2.0.txt`、`PROOT_SHA256SUMS.txt`、两份对应上游源码压缩包及 `build_proot_arm64.sh` 构建脚本，完整履行 GPL/LGPL 对应源码与构建脚本提供义务。
- 许可：GPL-2.0-or-later（PRoot）/ LGPL-3.0-or-later（talloc），组合静态二进制适用 GPL-3.0（GPL-2.0 / GPL-3.0 / LGPL-3.0 全文见 GNU 官方与随包上游归档），独立于主仓 MIT 声明。

## arm64 glibc Rootfs（首次启动按需下载，不打入空壳 APK）

- 构建流水线：`scripts/build_rootfs_arm64.sh` 与 `.github/workflows/build-rootfs-arm64.yml`
- 基础镜像：官方 Debian `bookworm-slim`（`linux/arm64`，glibc，零 musl/Alpine），预装 `git`（GPL-2.0）、`curl`（MIT 变体）、`ca-certificates`（MPL-2.0 / GPL-2.0）与官方 Node.js `v24.24.0`（`node-v24.24.0-linux-arm64.tar.xz`，SHA-256：`1d72b6c0f94bed300f455af7a57c373b1b899cf6768c51176b336a200db5de31`，MIT）。Debian 基础包（含 `glibc` LGPL-2.1、`bash`/`coreutils` GPL-3.0 等）对应源码可通过官方归档 `https://snapshot.debian.org/` 与 `deb-src http://deb.debian.org/debian bookworm main` 获取。
- 清单契约：`scripts/rootfs-manifest.json`（打包至 APK `assets/morphstage-runtime/rootfs-manifest.json`），已发布 `stage0-rootfs-v1`（`morphstage-rootfs-arm64-glibc.tar.gz`，SHA-256：`da839c9f645312be7c169005133a05c3ef83eda8962b11d5ed0f608ecc33ac57`）。

## 其他第三方组件（阶段 0 锁定清单）

`/linux-kernel/` 与 `/plugins-builtin/default-stage/` 采用零外部第三方运行时依赖（仅使用 Node.js 内置模块与浏览器标准 API）。Android 侧构建与测试引入的开源依赖（与 `android/gradle/libs.versions.toml` 一致）如下：

| 组件 | 版本 | 许可 | 来源 | 是否修改 | 源码获取方式 |
|---|---|---|---|---|---|
| Node.js（运行时环境，不打包进本仓源码） | `>=22.18`（真机 rootfs 基线 `v24.24.0`） | MIT | https://nodejs.org | 否 | https://github.com/nodejs/node |
| Jetpack Compose BOM（UI / Foundation / Material3） | `2026.12.00` | Apache-2.0 | Google Maven | 否 | https://android.googlesource.com/platform/frameworks/support |
| AndroidX Core KTX | `1.19.0` | Apache-2.0 | Google Maven | 否 | https://android.googlesource.com/platform/frameworks/support |
| AndroidX Activity Compose | `1.9.3` | Apache-2.0 | Google Maven | 否 | https://android.googlesource.com/platform/frameworks/support |
| AndroidX Lifecycle（runtime-ktx / compose / viewmodel） | `2.10.0` | Apache-2.0 | Google Maven | 否 | https://android.googlesource.com/platform/frameworks/support |
| OkHttp（及测试用 MockWebServer） | `4.12.0` | Apache-2.0 | Maven Central | 否 | https://github.com/square/okhttp |
| Google Gson | `2.13.1` | Apache-2.0 | Maven Central | 否 | https://github.com/google/gson |
| Kotlinx Coroutines（core / android / test） | `1.10.2` | Apache-2.0 | Maven Central | 否 | https://github.com/Kotlin/kotlinx.coroutines |
| JUnit 4（仅测试依赖，不打入 APK） | `4.13.2` | EPL-1.0 | Maven Central | 否 | https://github.com/junit-team/junit4 |
| Robolectric（仅测试依赖，不打入 APK） | `4.18.1` | MIT | Maven Central | 否 | https://github.com/robolectric/robolectric |
| AndroidX Test Core（仅测试依赖，不打入 APK） | `1.7.0` | Apache-2.0 | Google Maven | 否 | https://github.com/android/android-test |

## 许可边界

- 严禁复制 `dsh-go` AGPL 主仓源码（已纳入 `scripts/audit_compliance.py` 自动化门禁）。
- 严禁引入 musl/Alpine rootfs（已纳入 `RootfsManager` 运行时拒绝与 `scripts/audit_compliance.py` 静态门禁）。
- 新增依赖前核对许可，并同步更新本文件。

## 发布前检查

- [x] `LICENSE` 为 MIT，版权持有人（`chen121212dong`）与年份（`2026`）已确认。
- [x] 阶段 0 已引入的 Android 开源依赖已与 `android/gradle/libs.versions.toml` 逐项核对登记。
- [x] `scripts/audit_compliance.py` 已确认无 `dsh-go` AGPL 源码、无 musl/Alpine rootfs。
- [x] CI 云端打包流水线（`stage0-ci.yml` / `build-proot-arm64.yml`）已自动编译真实 16 KB 对齐 PRoot（GPL-2.0-or-later）与静态 `talloc`（LGPL-3.0-or-later）二进制，并随产物归档版本、SHA-256、上游源码包及 `build_proot_arm64.sh` 构建脚本。
