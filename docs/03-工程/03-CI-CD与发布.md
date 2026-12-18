# CI/CD 与发布

状态：阶段 0 已落地 GitHub Actions CI　|　负责人：[负责人待定]　|　最近更新：2026-12-18

## 1. 发布形态

- 仅 GitHub Releases / ADB 侧载（Q2a）。
- 轻量空壳 APK；首次启动下载 rootfs 并校验 SHA-256，支持断点续传与镜像源。
- 仅 `arm64-v8a`；零遥测。
- 签名方案与 keystore 保管方式【待定，发布前确定；私钥不入库】。

## 2. 流水线（建议）

1. 检出代码，固定工具链与依赖版本。
2. 静态检查与许可扫描：禁止 musl rootfs、禁止 `dsh-go` AGPL 源码、第三方清单同步。
3. 构建 Android 各模块，检查产物仅含 `arm64-v8a`，检查原生二进制 16 KB 对齐。
4. 运行单元/集成测试与安全负向测试。
5. 生成 APK 与校验值，归档测试报告。
6. 真机冒烟通过后创建 Release：安装包、校验值、发布说明、许可声明。

> 阶段 0 已锁定 CI 平台为 **GitHub Actions**（仓库 `https://github.com/chen121212dong/morphstage`），包含三条协作工作流：
> - `.github/workflows/stage0-ci.yml`：
>   - `kernel-and-compliance`：在 `ubuntu-latest` 上使用 Node 24 执行 `linux-kernel` 自动化测试、`scripts/check_16kb_alignment.py --self-test`、`scripts/audit_compliance.py`（含 `scripts/rootfs-manifest.json` 校验）与主机侧基线测量。
>   - `android-build-and-test`：在 `ubuntu-latest` 上执行四模块单测后，通过 `scripts/build_proot_arm64.sh`（带缓存）云端交叉编译真实 16 KB 对齐 `arm64-v8a` `libproot.so` + `libproot-loader.so` 并注入 `jniLibs`，再执行 `:app:assembleDebug`、APK `arm64-v8a` & 16 KB & 真实体积审计，最终一并归档 Debug APK、`SHA256SUMS.txt`、`LICENSE`、`THIRD_PARTY_NOTICES.md`、`COPYING.GPL-2.0.txt`、`PROOT_SHA256SUMS.txt` 及 PRoot/talloc 源码包。
> - `.github/workflows/build-proot-arm64.yml`：独立手动/可复用触发的 16 KB `arm64-v8a` PRoot + loader 交叉编译与 Release 发布工作流。
> - `.github/workflows/build-rootfs-arm64.yml`：使用 QEMU arm64 + Debian `bookworm-slim` + 官方 Node.js `v24.24.0`（SHA-256 锁定）+ `git` 构建最小 arm64 glibc rootfs（`morphstage-rootfs-arm64-glibc.tar.gz`），静态审计零 musl 并发布至 GitHub Release `stage0-rootfs-v1` 同时生成锁定 SHA-256 的 `rootfs-manifest.json`。
> - **移动端本地开发约定**：在手机端开发时只运行秒级 Node 微内核测试与 Python 合规审计，重型 Android Gradle / NDK / Docker 打包统一交由 GitHub Actions 云端执行，避免本机满载卡顿发热。

## 3. 版本与制品

| 制品 | 内容 | 校验 |
|---|---|---|
| APK | Compose 壳 + 原生库 + 空壳资源 | 提供 SHA-256 校验值 |
| rootfs 包 | arm64 glibc 底座 | 下载时 SHA-256 校验 |
| 许可文件 | `THIRD_PARTY_NOTICES.md` | 与依赖清单一致 |
| 发布说明 | 变更、已知问题、升级/回滚说明 | 人工审核 |

## 4. GitHub Release 交付物与 ADB 侧载验证【建议】

### 4.1 每个 Release 至少包含

- 空壳 APK（仅 `arm64-v8a`）。
- SHA-256 校验值（APK；若 rootfs 包随版本发布则含 rootfs 包）。
- 发布说明：新增能力、修复、已知问题、升级/回滚说明。
- 许可材料：`LICENSE`（MIT）、`THIRD_PARTY_NOTICES.md`（含 PRoot GPL-2.0 声明与源码获取方式）。
- 安装说明：ADB 侧载命令与首次启动 rootfs 下载说明。

### 4.2 发布前 ADB 侧载与真机冒烟

- 在干净的 vivo OriginOS 真机环境执行 `adb install` 安装发布 APK，确认首次启动 rootfs 下载、SHA-256 校验与 Release 描述一致。
- 完成 PRoot 与 Node 服务启动、WebView 加载、Git 回滚、原生急救与诊断导出冒烟；失败则中止发布。
- 逐项核对 [验收标准](../01-产品/03-验收标准.md) 中的 AC-R-01..04，并归档对应证据。

## 5. 发布阻断项（任一不满足则不放行）【锁定要求 / 建议检查清单】

> 以下为落实 v4.0 锁定要求的发布检查清单；带阶段标注的条目仅从对应阶段起适用。具体检查形式与证据格式可由项目评审调整。

- [ ] 无任何遥测外发；诊断仅本地可导出。
- [ ] 隔离浏览器无法调用 PRoot/手机操控桥（阶段 2+）。
- [ ] 本地通信无令牌/错误令牌被拒绝。
- [ ] 外部动作与高权限命令的原生确认、硬超时、红色急停有效（阶段 3+）。
- [ ] 敏感场景（支付/密码/验证码/系统安全设置）强制人工接管（阶段 3+）。
- [ ] Git 回滚不覆盖 `/data/`；原生急救入口可用。
- [ ] rootfs SHA-256 校验与失败保留旧底座有效。
- [ ] 仅 `arm64-v8a`；原生二进制 16 KB 对齐；仅 glibc，无 musl/Alpine。
- [ ] APK 签名与 APK/rootfs SHA-256 校验值齐全，校验值与发布制品一致。
- [ ] 许可声明完整：主仓 MIT；PRoot GPL-2.0 许可文本与源码获取方式齐全；无 `dsh-go` AGPL 源码；`THIRD_PARTY_NOTICES.md` 与实际依赖一致。
- [ ] 诊断/备份导出默认排除凭据与敏感认证目录。

## 6. 回滚与待定事项

- **应用层回滚**：保留上一版本 APK 与 rootfs；校验失败不启用新底座。
- **用户代码/插件回滚**：Git 一键回滚，不影响 `/data/`。
- **【待定】**：正式 Release APK 签名方案与 keystore 保管（通过 GitHub Secrets 注入，私钥永不入库）、版本号发布节奏、rootfs 是否随 APK 同步发布及打包方式，需在首次正式发布前确定。
