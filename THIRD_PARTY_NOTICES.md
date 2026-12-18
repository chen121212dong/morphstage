# 第三方许可声明

> 状态：阶段 0（L0）已同步实际依赖清单（真机正式发布前需替换为真实编译 PRoot 二进制并补齐 GPL-2.0 源码归档）。  
> 维护规则见 [第三方许可与合规](docs/03-工程/06-第三方许可与合规.md)。

## 本项目许可

本项目主仓采用 MIT License，全文见 [LICENSE](LICENSE)（版权持有人：`chen121212dong`，2026）。

## PRoot（GPL-2.0）

本项目计划以独立原生二进制/独立进程方式分发 PRoot。PRoot 采用 GNU General Public License v2.0（GPL-2.0）。

- 组件名称：PRoot（含 loader）
- 当前阶段 0 仓库状态：`android/core-runtime/src/main/jniLibs/arm64-v8a/libproot.so`（4104 B）与 `libproot-loader.so`（4159 B）目前为用于验证 16 KB `PT_LOAD` 对齐与 APK `arm64-v8a` 打包链路的最小合法 ELF64 验证桩，**尚未打包第三方 GPL-2.0 PRoot 成品二进制**。
- 正式真机与发布版本要求：在 vivo OriginOS 真机运行及任何对外发布前，必须通过 `scripts/fetch_proot_arm64.sh` 与 `scripts/check_16kb_alignment.py` 替换为经 NDK r27+ 16 KB 对齐编译的真实 PRoot（上游参考 `https://github.com/termux/proot`），并在此锁定精确版本/commit、SHA-256、是否修改、完整 GPL-2.0 许可证文本与对应源码归档地址。
- 许可：GPL-2.0（独立于主仓 MIT 声明；分发 PRoot 二进制时须完整履行 GPL-2.0 对应源码提供义务）。

## 其他第三方组件（阶段 0 锁定清单）

`/linux-kernel/` 与 `/plugins-builtin/default-stage/` 采用零外部第三方运行时依赖（仅使用 Node.js 内置模块与浏览器标准 API）。Android 侧构建与测试引入的开源依赖（与 `android/gradle/libs.versions.toml` 一致）如下：

| 组件 | 版本 | 许可 | 来源 | 是否修改 | 源码获取方式 |
|---|---|---|---|---|---|
| Node.js（运行时环境，不打包进本仓源码） | `>=22.18`（基线 `v24.22.3`） | MIT | https://nodejs.org | 否 | https://github.com/nodejs/node |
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
- [ ] 真机发布前替换为真实编译的 PRoot（GPL-2.0）二进制，并补齐版本、SHA-256、GPL-2.0 全文与对应源码归档。
