# AI 可塑安卓个人操作系统

> 项目基线：v4.0-Final（封板定稿版）  
> 当前状态：阶段 0（L0）工程实现与自动化验收已完成（68 项自动化测试全通过、arm64 Debug APK 已验证、GitHub Actions 云端 CI 已就绪；待补 vivo OriginOS 真机实测与真实编译 PRoot 二进制替换）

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

- `/android/`：四模块原生薄壳工程已完成（`:core-runtime` 35 项、`:core-automation` 3 项、`:ui-browser` 4 项、`:app` 8 项，共 **50 项**单测全通过；已产出 `arm64-v8a` Debug APK 且 16 KB 对齐审计通过）。
- `/linux-kernel/`：阶段 0 零依赖 TypeScript 微内核已完成（HTTP/WS + Auth Token、热重载、存储分区隔离、Git 自动提交与一键回滚、零遥测脱敏诊断，**13 项**自动化测试全通过）。
- `/plugins-builtin/default-stage/`：阶段 0 本地离线零遥测 Edge-to-Edge 出厂主舞台页面已完成。
- `/scripts/` 与 `.github/workflows/stage0-ci.yml`：16 KB ELF/APK 对齐检查器（**5 项**自测通过）、零遥测/许可/边界审计、PRoot 获取助手、主机基线实测与 GitHub Actions 云端构建流水线已完成。

快速验证（移动端默认轻量模式，不触发本地 Gradle 重编译）：

```bash
./scripts/verify_stage0.sh
# 在 CI 或桌面端执行含 Android Gradle 编译与全量单测的完整验收：
./scripts/verify_stage0.sh --run-gradle
```
