# AI 可塑安卓个人操作系统

> 项目基线：v4.0-Final（封板定稿版）  
> 当前状态：阶段 0（L0）开发中——Linux 微内核、出厂主舞台、工程审计脚本与架构基线文档已完成；Android 四模块工程并行推进中

## 项目简介

一台装在手机里的“随身满血个人 AI 操作系统”：内置免 Root PRoot glibc Linux、万物皆插件与槽位热挂载、多 Agent 桥接与 Handoff、双隔离 WebView、满血手机操控与零后台语音秒唤。

## 文档入口

- [项目文档中心](docs/README.md)：按生命周期组织的 30 份工作文档与索引
- [原始开发文档 v4.0（封板定稿版）](AI%20可塑安卓个人操作系统项目开发文档%20v4.0（封板定稿版）.md)：决策基线，只读保留

建议阅读顺序：

1. [项目章程](docs/00-项目管理/01-项目章程.md)
2. [范围与原则](docs/00-项目管理/02-范围与原则.md)
3. [产品需求](docs/01-产品/01-PRD.md)
4. [总体架构](docs/02-架构/01-总体架构.md)
5. [阶段 0 计划](docs/04-计划/02-WBS与阶段0计划.md)

## 关键约束

- 平台：Android，`minSdk 26` / `targetSdk 35`，仅 `arm64-v8a`；主力适配 vivo OriginOS
- 分发：GitHub Releases / ADB 侧载；零遥测
- 许可：主仓 MIT；PRoot（GPL-2.0）独立声明；不复制 `dsh-go` AGPL 主仓源码
- 护栏：glibc（禁止 musl/Alpine）、16 KB 内存页对齐、信号异常诊断、手机操控解耦可降级

## 仓库状态

- `/linux-kernel/`：阶段 0 零依赖 TypeScript 微内核已完成（HTTP/WS + Auth Token、热重载、存储分区隔离、Git 自动提交与一键回滚、零遥测脱敏诊断，13/13 自动化测试通过）。
- `/plugins-builtin/default-stage/`：阶段 0 本地离线零遥测 Edge-to-Edge 出厂主舞台页面已完成。
- `/scripts/`：16 KB ELF 对齐与 APK ABI 检查器（`check_16kb_alignment.py`）、零遥测/许可/架构边界审计（`audit_compliance.py`）、PRoot 获取校验助手（`fetch_proot_arm64.sh`）、主机侧基线实测（`measure_kernel_baseline.mjs`）与阶段 0 一键验收脚本（`verify_stage0.sh`）已完成。
- `/android/`：四模块原生薄壳工程（`:app`、`:core-runtime`、`:core-automation`、`:ui-browser`）正在并行实现中。

快速验证（阶段 0 自动化检查）：

```bash
./scripts/verify_stage0.sh
```
