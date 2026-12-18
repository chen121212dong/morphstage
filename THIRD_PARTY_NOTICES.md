# 第三方许可声明

> 状态：阶段 0（L0）进行中；`/linux-kernel/` 零外部依赖，Android 侧第三方库随 `:app` 构建锁定后同步。  
> 维护规则见 [第三方许可与合规](docs/03-工程/06-第三方许可与合规.md)。

## 本项目许可

本项目主仓采用 MIT License，全文见 [LICENSE](LICENSE)。

## PRoot（GPL-2.0）

本项目计划以独立原生二进制/独立进程方式分发 PRoot。PRoot 采用 GNU General Public License v2.0（GPL-2.0）。

- 组件名称：PRoot（含 loader）
- 版本：[待真机验证前锁定，参考上游 `termux/proot` 16 KB 对齐构建]
- 许可：GPL-2.0
- 来源与源码获取方式：上游参考 `https://github.com/termux/proot`；实际打包进 `jniLibs/arm64-v8a/` 前须通过 `scripts/fetch_proot_arm64.sh` 与 `scripts/check_16kb_alignment.py` 校验 16 KB 对齐，并在此记录精确 tag/commit、SHA-256 与对应源码归档地址
- 是否修改：[待实际二进制锁定后确认]

PRoot 的许可声明独立于本项目的 MIT 声明。分发 PRoot 二进制时，随附 GPL-2.0 许可证文本、对应源码（含修改）及适用的构建/安装说明；独立进程调用不自动豁免 PRoot 二进制本身的 GPL-2.0 义务。

## 其他第三方组件

阶段 0 已实现部分中，`/linux-kernel/` 与 `/plugins-builtin/default-stage/` 均采用零外部第三方运行时依赖（仅使用 Node.js 内置模块与标准浏览器 API）。Android 侧引入的开源依赖（如 Jetpack Compose、AndroidX、OkHttp、Kotlinx Coroutines、JUnit 等）将在阶段 0 集成审计后补齐精确版本号与源码链接：

| 组件 | 版本 | 许可 | 来源 | 是否修改 | 源码获取方式 |
|---|---|---|---|---|---|
| Node.js（运行时环境，不打包进本仓源码） | `>=22.18`（基线 `v24.22.3`） | MIT | https://nodejs.org | 否 | https://github.com/nodejs/node |
| Android 侧依赖（Compose / OkHttp / Coroutines / JUnit 等） | [待 Android 工程合入后锁定版本清单] | Apache-2.0 / EPL-1.0 | Maven Central / Google Maven | 否 | 对应上游仓库 |

## 许可边界

- 严禁复制 `dsh-go` AGPL 主仓源码。
- 不引入 musl/Alpine rootfs。
- 新增依赖前核对许可，并同步更新本文件。

## 发布前检查

- [ ] PRoot 版本、来源、是否修改与源码获取方式已补齐。
- [ ] GPL-2.0 许可证文本与对应源码获取方式随发布物提供（适用时）。
- [ ] 所有打包组件已登记；第三方清单与实际制品一致。
- [ ] `LICENSE` 版权持有人与年份已确认。
