# AI 可塑安卓个人操作系统项目开发文档（v4.0 · 封板定稿版）

**副标题：** 内置免 Root Linux、多 Agent 协作与满血手机操控的个人活体应用  
**文档状态：** 正式封板（单向门已全部锁定，可直接进入阶段 0 编码）  
**版本：** v4.0-Final　**日期：** 2026-12-17  
**精简决策码：** `1B · 2aA/2bA · 3A · 4A · 5A · 6aA`  
**项目名称 / 包名前缀：** 待定（占位：`io.github.<username>.<project>`）  
**开源协议：** 主仓 MIT License（独立列出 PRoot 的 GPL-2.0 声明与源码获取方式，绝不搬运 `dsh-go` AGPL 主仓源码）  
**目标平台：** Android（`minSdk 26` / `targetSdk 35`，**仅 `arm64-v8a`**；优先适配 **vivo OriginOS** 主力真机）  
**分发与遥测：** 仅 GitHub Releases / ADB 侧载；**彻底零遥测**

---

## 1. 项目愿景与不可妥协的灵魂

### 1.1 核心愿景：在应用里创造你想要的一切
我们造的不是束手束脚的静态网页安全容器，也不只是多 Agent 聊天客户端，而是一台**装在手机里的“随身满血个人 AI 操作系统”**：

- **极强执行力：** 内置免 Root PRoot Linux（`glibc` / Ubuntu 或 Debian），原地运行 Node.js/Bun、Python、Git、MCP 服务与主流 CLI Agent，彻底摆脱电脑依赖。
- **万物皆插件 + 槽位热挂载：** 界面、2D/3D 游戏、工具、MCP 能力、桌宠皮肤全都是统一结构的插件，支持热加载与槽位级热替换，让 AI 不仅能改造界面，还能随时扩展自己的能力。
- **可切换多 Agent 大脑：** 统一桥接 **DeepSeek Harness (DSH)、Claude Code、Codex** 以及任意 **ACP（Agent Client Protocol）** 协议引擎，支持携带上下文的无缝交接（Handoff）。
- **满血手机与网页操控：** 既能通过内置 WebView（支持油猴脚本与移动版 F12）丝滑操控网页，也能通过无障碍服务 + Shizuku/自连 ADB 接管手机其他 App 执行自动化。
- **鲜活陪伴与秒级唤醒：** 边缘常驻桌宠悬浮窗（点击扇形展开）+ 接管系统默认数字助理（长按电源键零后台秒唤），兼具极高沉浸感与防改死物理救援能力。

### 1.2 核心原则（只保留 3 条不挡路但保命的底线）
1. **内部折腾零打扰，外部动作有急停：** Agent 在内部工作区改界面、写插件、装 npm 包、做植物大战僵尸/3D 游戏——全部绿灯放行，不设多余审批阻断创造力；只有调用手机操控在外部真实 App 执行动作或运行 Shizuku 高权限命令时，才走原生确认并常驻红色急停按钮。
2. **代码与数据物理分家：** 代码与插件全部由内置 `git` 托管，改崩了一键 `git reset` 毫秒级回滚；聊天记录、游戏存档、个人笔记与油猴数据存在独立持久化目录，永不随回滚丢失。
3. **不死原生救援层 + 本机强鉴权：** 原生 Compose 壳与桌宠入口永远压在 WebView 之上（哪怕网页彻底白屏依然能点开急救重启）；本地通信端口强制绑定启动随机 Token（或受保护的 Unix Domain Socket），防止手机内其他 App 越权偷连。

---

## 2. 已锁定的单向门决定与工程护栏

| 维度 | 锁定决策 | 工程约束说明 |
|---|---|---|
| **Q1 镜像分发** | **B. 轻量空壳 APK + 首次启动下载** | APK 保持小巧，首次启动下载并校验 `SHA-256`（支持断点续传与镜像源）；严格划分**系统底座层（可替换升级）**与**用户安装层（升级保留）** |
| **Q2a 分发定位** | **A. 仅 GitHub Releases / ADB 侧载** | 不受应用商店对无障碍权限与动态代码策略的束缚，释放最大创造力 |
| **Q2b 开源协议** | **A. 主仓坚持 MIT** | 独立列出 PRoot（GPL-2.0）许可声明与源码获取方式，严禁直接复制 `dsh-go` AGPL 主仓源码 |
| **Q3 通信协议** | **A. 统一 HTTP/WebSocket + Auth Token** | Kotlin 壳只认一个内核 URL 与令牌，今天连本机 PRoot，未来一键改指家里 Windows 电脑算力 |
| **Q4 认证与 Key** | **A. 双轨制** | 统一模型渠道页托管 API Key 注入兼容引擎；同时允许各 CLI 保留原生账号/OAuth 登录态在 Linux 用户目录，导出备份时默认排除敏感目录 |
| **Q5 人群与遥测** | **A. 纯个人极客优先 + 彻底零遥测** | 只保留本地可导出诊断日志，UI 与文档先极致服务自己，顺手开源 |
| **Q6a ABI 架构** | **A. 仅 `arm64-v8a`** | 聚焦现代真实安卓手机，显著降低包体与编译维护负担 |
| **Q6b 主力真机** | **vivo OriginOS** | 阶段 0–3 的后台保活、无障碍权限维持、高刷/状态栏与 PRoot 兼容性优先围绕 vivo OriginOS 实测调通 |

**4 项强制工程护栏（阶段 0 起生效）：**
1. **锁死 `glibc`（Ubuntu / Debian）：** 绝不使用 `musl` / Alpine，从根源避开预编译工具链与 CLI Agent（如 Codex ARM64）的链接兼容坑。
2. **16 KB 内存页对齐 + 信号异常诊断：** 打包进 `jniLibs/arm64-v8a/` 的原生二进制文件均做好 16 KB ELF 段对齐，启动器内置 `SIGSYS` 等信号异常捕获与诊断日志。
3. **开源协议物理边界：** 明确隔离 MIT 主仓、PRoot（GPL-2.0）独立进程调用与外部 CLI，仓库附带 `THIRD_PARTY_NOTICES.md`。
4. **手机操控完全解耦可降级：** 独立模块实现，当 vivo OriginOS 或其他国产 ROM 回收无障碍权限或触发幽灵进程杀手（32 子进程上限）时，绝不拖垮主舞台与 Agent 对话。

---

## 3. 总体架构设计

### 3.1 四层黄金架构

```text
+-------------------------------------------------------------------------+
|               1. 原生薄壳与感官层 (Kotlin + Jetpack Compose)             |
|                                                                         |
|  [桌宠扇形悬浮窗 (默认应用内零权限 / 自动化时按需跨应用)]               |
|  [语音秒唤: 系统默认数字助理(零后台) + DeepLink + 可选离线唤醒词]        |
|  [手机操控(可降级外挂): 无障碍 + Shizuku/自连 ADB (Android 14+ 虚拟屏)]  |
|  [硬件桥: 震动 / 陀螺仪 / 通知 / STT/TTS / Keystore 双轨认证代理]        |
|  [物理急救: 重启 PRoot / 禁用崩溃插件 / 一键 Git 回滚 / 敏感交还确认]     |
+--------------------+----------------------------------+-----------------+
                     | 统一 HTTP/WS + Auth Token        | 双隔离 WebView
                     v (本地 PRoot ↔ 远期 Windows 切换)  v
+----------------------------------------+  +-----------------------------+
|  2. 内置免 Root PRoot Linux 运行时      |  |  3. 渲染与浏览器双舞台       |
|  (arm64-v8a · glibc Ubuntu/Debian)     |  |                             |
|                                        |  | [A. 可塑主舞台 WebView]     |
|  • Node.js/Bun + Python + Git + ffmpeg |  |   • 挂载原生超级能力桥       |
|  • 插件微内核 (Cordis/Tenon 槽位树)     |  |   • 承载 2D/3D 游戏/聊天/UI |
|  • 统一 agent-backends 桥接枢纽        |  |   • Edge-to-Edge 状态栏联动 |
|    ├── 原生适配: DSH / Claude / Codex   |  |                             |
|    └── 通用适配: ACP 协议 CLI Agents    |  | [B. 隔离内置浏览器 WebView]  |
|  • 本地 MCP Server 生态 (npx / uvx)     |  |   • 禁用高危宿主桥(防注入)   |
|  • 现代前端构建 (Vite / Three.js)       |  |   • 轻量油猴引擎 (.user.js)  |
|                                        |  |   • 内置 Eruda/vConsole F12 |
+----------------------------------------+  +-----------------------------+
```

---

## 4. 核心子系统规范

### 4.1 内置免 Root PRoot Linux 运行时
- **合规执行：** 交叉编译 `proot` 与 loader 伪装为 `libproot.so` 放入 `jniLibs/arm64-v8a/`，开启 `useLegacyPackaging = true` 并保持 **16 KB 内存页对齐**。
- **底座与用户层分离：**
  - `rootfs-base`（系统底座层，随版本可整体校验替换）；
  - `/workspace/plugins/` 与 `/workspace/shell/`（**Git 托管区**，Agent 大改前自动 `git commit`）；
  - `/data/`（**持久化数据区**，游戏存档、聊天记录、油猴数据永不随回滚覆盖）；
  - `/home/user/`（用户安装层与 CLI Agent 原生 OAuth 登录态，导出备份时默认排除敏感认证目录）。
- **进程与 ROM 兜底：** 限制并发后台 Agent 进程数（默认最多 4 个，闲置 30 分钟回收）；针对 **vivo OriginOS** 与 Android 12+ 的 Phantom Process Killer 提供状态检测与一键设置引导。

### 4.2 “万物皆插件 + 槽位热挂载”微内核
- 借鉴 **Cordis / Tenon** 范式：工具、游戏、UI、MCP、桌宠皮肤全为统一插件包，支持热加载、热禁用与槽位级热替换（失败自动保持旧部件运行）。
- 核心运行时槽位树（Slot Tree）：`shell.home`（主首页舞台）、`stage.fullscreen`（全屏 2D/3D 游戏与重型应用）、`chat.card`（对话交互卡片）、`shell.drawer`（抽屉入口）、`companion.avatar`（桌宠形象动画）、`browser.userscript`（油猴脚本）。

### 4.3 多 Agent 桥接枢纽（`agent-backends`）
- **双轨接入：** 统一 WebSocket/JSON 事件流，前端共用同一套工具调用卡、Diff 卡与审批卡。第一优先接入 **ACP 协议通用层**（通吃主流开源 CLI），并按需深度适配 **Claude Code、Codex CLI、DeepSeek Harness (DSH)**。
- **无缝交接（Handoff）：** 切换 Agent 时自动打包当前目标、Git Diff 与近期终端输出传递给新引擎；会话归属后端进程，切后台断线重连后自动回放事件流。
- **双轨认证：** 统一模型渠道页托管 API Key（支持云端 BYOK 与局域网 Ollama/LM Studio）注入兼容引擎，同时允许 CLI 保留原生账号/OAuth 登录态。

### 4.4 双隔离 WebView：可塑舞台 + 满血油猴浏览器
- **A. 可塑主舞台 WebView：** 挂载原生超级能力桥（调 PRoot、MCP、震动、陀螺仪、Edge-to-Edge 状态栏联动），承载自由创造的 2D/3D 游戏（Canvas / Three.js）、虚拟聊天室与变形界面。
- **B. 隔离内置浏览器 WebView：** 物理禁用 PRoot 与手机操控桥（防恶意网页反向注入）；支持 `evaluateJavascript` 提取 DOM/编号点击与人机登录接力；内置轻量 **油猴脚本引擎（`.user.js`）**（补齐 `GM_xmlhttpRequest`、`GM_getValue/setValue`、`GM_addStyle`、`GM_registerMenuCommand`）；本地打包注入 **Eruda / vConsole** 提供手机版 F12。

### 4.5 桌宠扇形悬浮窗、零后台语音秒唤与手机操控
- **桌宠扇形悬浮窗：** 默认在应用内原生置顶层渲染（零特殊权限），点击扇形展开 **聊两句 / 去小屋 / 别看屏幕（隐私视觉总闸） / 收到边上 / 隐藏一会**，长按呼出 **换脑（切换 Agent + Handoff）与物理急救/Git 回滚**。开启跨应用自动化时按需申请 `SYSTEM_ALERT_WINDOW` 兼任全局急停按钮。
- **三轨语音秒唤：** 注册系统 **默认数字助理（`VoiceInteractionService`）** 实现长按电源键零后台秒唤；暴露 DeepLink 供系统助手联动；可选 `Sherpa-ONNX` 离线唤醒词实验室开关。唤醒后 0.2 秒内先弹悬浮窗并录音（STT），与后台 PRoot 热身启动并行。
- **满血手机操控（可降级外挂）：** 无障碍读屏（节点树优先 + 游戏/自绘页面自动切截图视觉）+ Shizuku/无线自连 ADB（Android 14+ 虚拟屏不打扰模式）；遇支付、密码、验证码与系统安全设置强制交还人工；高权限 Shell 逐次原生弹窗确认并设硬超时。

---

## 5. 精简仓库结构与推进路线

```text
/android/
  ├── :core-runtime      # PRoot(16KB对齐)下载校验与启动、统一HTTP/WS鉴权、Git急救、双轨认证、数字助理唤醒
  ├── :core-automation   # 无障碍服务、Shizuku/ADB通道、敏感交还、Foreground Service、vivo OriginOS引导
  ├── :ui-browser        # 双隔离WebView(主舞台+浏览器)、轻量油猴引擎、Eruda注入
  └── :app               # Compose宿主、桌宠扇形悬浮窗、形态设置与零遥测诊断日志
/linux-kernel/           # 运行在 PRoot glibc 内的 TS 微内核（未来一键迁移 Windows）
  ├── plugin-host/       # 万物皆插件、Slot Tree 热挂载
  ├── agent-backends/    # 统一多 Agent 桥接（ACP + DSH/Claude/Codex + Handoff）
  └── mcp-hub/           # 本地 MCP Server 管理器与宿主工具桥
/plugins-builtin/        # 内置示例插件（出厂主舞台、2D/3D游戏模板、虚拟聊天室）
```

**推进顺序：**
- **阶段 0（跑通心脏与眼睛）：** 完成 `arm64-v8a` PRoot（`glibc` + 16KB 对齐 + 异常捕获）下载解压、统一 HTTP/WS + Auth Token 通信、Git 自动备份与原生一键急救；在 **vivo OriginOS** 真机跑通本地 Node 服务与 WebView 全屏热重载。
- **阶段 1（多 Agent 换脑 + 插件槽位 + 桌宠悬浮窗）：** 上线 `plugin-host`、`agent-backends`（ACP + 主流 CLI + Handoff）与桌宠扇形悬浮窗，实现纯手机端对话现场创造 2D/3D 游戏与自定义应用。
- **阶段 2（隔离油猴浏览器 + 开发者模式）：** 上线隔离浏览器 WebView、Eruda 本地 F12、轻量油猴引擎与 Agent 操控网页能力。
- **阶段 3（满血手机操控 + 零后台语音秒唤）：** 接入无障碍读屏、Shizuku/ADB、敏感交还与 vivo OriginOS 保活引导；接入系统默认数字助理零后台秒唤。
- **阶段 4（跨平台延伸）：** 复用完整 `/linux-kernel/`，接入 Windows 桌面端，实现手机一键切换电脑算力。

---

## 6. 封板说明

本版本（`v4.0-Final`）所有前期单向门决策已全部锁定，正式封板。后续仅允许在开发过程中因真机实测结果补充 ADR 或修订实现细节，随时可启动阶段 0 编码。