# 产品需求文档（PRD）

状态：基线拆解　|　负责人：[负责人待定]　|　最近更新：2026-12-18

> 优先级 P0/P1/P2 是拆解建议，v4.0 未锁定功能优先级；各阶段启动时由负责人确认。

## 1. 产品定位

AI 可塑安卓个人操作系统：在应用里创造你想要的一切。产品是一台装在手机里的“随身满血个人 AI 操作系统”，具备极强执行力、万物皆插件、可切换多 Agent 大脑、满血手机与网页操控、鲜活陪伴与秒级唤醒。

目标用户：纯个人极客，先服务作者本人，顺手开源；主力设备为 vivo OriginOS arm64 安卓手机。

## 2. 核心用户场景

1. 在手机本地运行 Node/Bun、Python、Git、MCP 与 CLI Agent，不依赖电脑。
2. 用自然语言让 Agent 现场创造/修改 2D、3D 游戏或界面，插件热挂载后立即可用。
3. 在 DSH、Claude Code、Codex 与 ACP 引擎之间切换，并携带目标、Diff 和终端上下文交接。
4. 用内置浏览器访问网页、运行油猴脚本、调 DOM 或做人工登录接力。
5. 用无障碍/Shizuku/ADB 让 Agent 操控手机 App，敏感步骤交还人工并可随时急停。
6. 通过桌宠悬浮窗或长按电源键秒唤，进入对话、换脑、隐私总闸或急救。

## 3. 功能需求

### 3.1 运行时与分发

| ID | 需求 | 优先级 | 来源 |
|---|---|---|---|
| FR-RT-01 | 轻量空壳 APK，首次启动下载 rootfs，支持 SHA-256 校验、断点续传与镜像源 | P0 | §2 Q1 |
| FR-RT-02 | rootfs 为 arm64 glibc Ubuntu/Debian，内置 Node.js/Bun、Python、Git、ffmpeg 等运行环境 | P0 | §1.1、§2 |
| FR-RT-03 | 系统底座层可整体校验替换；用户安装层升级保留 | P0 | §2 Q1、§4.1 |
| FR-RT-04 | 目录分区：`rootfs-base`、Git 托管区 `/workspace/plugins/` 与 `/workspace/shell/`、持久化 `/data/`、用户层 `/home/user/` | P0 | §4.1 |
| FR-RT-05 | 并发后台 Agent 默认最多 4 个，闲置 30 分钟回收；检测幽灵进程杀手（Phantom Process Killer）并提供设置引导 | P1 | §4.1 |
| FR-RT-06 | 启动器捕获 SIGSYS 等信号异常并记录诊断日志 | P0 | §2 护栏 2 |

### 3.2 插件微内核

| ID | 需求 | 优先级 | 来源 |
|---|---|---|---|
| FR-PL-01 | 工具、游戏、UI、MCP、桌宠皮肤统一为插件包，可热加载、热禁用 | P0 | §4.2 |
| FR-PL-02 | 支持槽位级热替换；新部件失败时自动保持旧部件运行 | P0 | §4.2 |
| FR-PL-03 | 提供核心槽位：`shell.home`、`stage.fullscreen`、`chat.card`、`shell.drawer`、`companion.avatar`、`browser.userscript` | P0 | §4.2 |

### 3.3 多 Agent 桥接

| ID | 需求 | 优先级 | 来源 |
|---|---|---|---|
| FR-AG-01 | 统一 WebSocket/JSON 事件流；前端共用工具调用卡、Diff 卡、审批卡 | P0 | §4.3 |
| FR-AG-02 | 第一优先接入 ACP 通用层，并按需深度适配 Claude Code、Codex CLI、DeepSeek Harness (DSH) | P0 | §4.3 |
| FR-AG-03 | 切换 Agent 时自动打包目标、Git Diff、近期终端输出并 Handoff | P0 | §4.3 |
| FR-AG-04 | 会话归属后端进程；切后台断线重连后回放事件流 | P0 | §4.3 |
| FR-AG-05 | 双轨认证：统一渠道页托管 API Key（含云端 BYOK 与局域网 Ollama/LM Studio）注入兼容引擎；CLI 可保留原生 OAuth | P0 | §4.3、Q4 |

### 3.4 本地 MCP 生态

| ID | 需求 | 优先级 | 来源 |
|---|---|---|---|
| FR-MCP-01 | 支持本地 MCP Server 生态，可通过 `npx` / `uvx` 启动与管理 MCP 服务 | P0 | §3.1 |
| FR-MCP-02 | 提供 MCP 进程管理与宿主工具桥，工具能力按舞台授权 | P0 | §3.1、§5 |

### 3.5 双隔离 WebView

| ID | 需求 | 优先级 | 来源 |
|---|---|---|---|
| FR-WV-01 | 可塑主舞台 WebView 挂载原生超级能力桥（PRoot、MCP、震动、陀螺仪、通知、STT/TTS、Keystore 双轨认证代理、Edge-to-Edge 状态栏联动） | P0 | §3.1、§4.4 |
| FR-WV-02 | 主舞台承载 2D/3D 游戏（Canvas/Three.js）、虚拟聊天室与变形界面 | P0 | §4.4 |
| FR-WV-03 | 隔离浏览器 WebView 物理禁用 PRoot 与手机操控桥 | P0 | §4.4 |
| FR-WV-04 | 隔离浏览器支持 `evaluateJavascript` 提取 DOM/编号点击、人机登录接力 | P1 | §4.4 |
| FR-WV-05 | 轻量油猴引擎支持 `.user.js` 与 `GM_xmlhttpRequest`、`GM_getValue/setValue`、`GM_addStyle`、`GM_registerMenuCommand` | P1 | §4.4 |
| FR-WV-06 | 本地打包注入 Eruda/vConsole 提供手机版 F12 | P1 | §4.4 |

### 3.6 桌宠、语音与手机操控

| ID | 需求 | 优先级 | 来源 |
|---|---|---|---|
| FR-CP-01 | 桌宠默认在应用内原生置顶渲染（零特殊权限），点击扇形展开：聊两句/去小屋/别看屏幕/收到边上/隐藏一会 | P0 | §4.5 |
| FR-CP-02 | 长按桌宠呼出换脑（切换 Agent + Handoff）与物理急救/Git 回滚 | P0 | §4.5 |
| FR-CP-03 | 开启跨应用自动化时按需申请 `SYSTEM_ALERT_WINDOW`，并兼任全局急停按钮 | P1 | §4.5 |
| FR-VC-01 | 注册系统默认数字助理 `VoiceInteractionService`，长按电源键零后台秒唤 | P1 | §4.5 |
| FR-VC-02 | 暴露 DeepLink 供系统助手联动；可选 Sherpa-ONNX 离线唤醒词实验室开关 | P2 | §4.5 |
| FR-VC-03 | 唤醒后 0.2 秒内先弹悬浮窗并录音（STT），支持 TTS 语音输出，与后台 PRoot 热身并行 | P1 | §3.1、§4.5 |
| FR-PH-01 | 无障碍读屏：节点树优先，游戏/自绘页面自动切截图视觉 | P1 | §4.5 |
| FR-PH-02 | Shizuku/无线自连 ADB 通道；Android 14+ 虚拟屏不打扰模式 | P1 | §4.5 |
| FR-PH-03 | 遇支付、密码、验证码与系统安全设置强制交还人工 | P0 | §4.5 |
| FR-PH-04 | 高权限 Shell 逐次原生弹窗确认并设硬超时；常驻红色急停 | P0 | §1.2、§4.5 |
| FR-PH-05 | 手机操控故障不影响主舞台与 Agent 对话 | P0 | §2 护栏 4 |

### 3.7 通信、急救与诊断

| ID | 需求 | 优先级 | 来源 |
|---|---|---|---|
| FR-CM-01 | Kotlin 壳只认一个内核 URL 与令牌，统一 HTTP/WS + Auth Token | P0 | §2 Q3 |
| FR-CM-02 | 本地端口强制启动随机 Token 或受保护 Unix Domain Socket | P0 | §1.2 |
| FR-CM-03 | 内置 Git 托管代码/插件，Agent 大改前自动 `git commit`；一键 `git reset` 回滚 | P0 | §1.2、§4.1 |
| FR-CM-04 | 原生 Compose 壳与桌宠入口永远压在 WebView 之上，白屏时仍可急救重启、禁用崩溃插件、回滚及敏感交还确认 | P0 | §1.2、§3.1 |
| FR-CM-05 | 仅本地可导出诊断日志，零遥测 | P0 | §2 Q5 |
| FR-CM-06 | 保留扩展点：未来一键把内核 URL 改指家里 Windows 电脑算力 | P1 | §2 Q3、§4.3 |

## 4. 非功能需求

见 [非功能需求](02-非功能需求.md)。

## 5. 假设与依赖

- 目标机为 arm64-v8a、Android 8.0+（minSdk 26）。
- 依赖 PRoot、glibc rootfs、Node/Bun、Git、ffmpeg、Cordis/Tenon 范式、ACP/DSH/Claude Code/Codex 等外部组件；具体版本在阶段 0 锁定。
- 阶段 0 不要求手机操控与语音秒唤完整上线；它们是阶段 3 交付物。

## 6. 需求变更

本文件只拆解 v4.0 已锁定需求；新增或改变需求按 [治理与变更控制](../00-项目管理/04-治理与变更控制.md) 执行，并同步 [需求追踪矩阵](04-需求追踪矩阵.md)。
