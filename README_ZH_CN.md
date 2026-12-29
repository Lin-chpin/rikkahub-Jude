<div align="center">
  <img src="docs/icon.png" alt="RikkaHub Jude 图标" width="100" />
  <h1>RikkaHub Jude</h1>
  <p>基于 RikkaHub 的二改分支，以 <strong>RP（角色扮演）</strong> 和 <strong>本体恋</strong> 为主要特色，专注沉浸式陪伴与低延迟交互体验的原生 Android AI 客户端</p>

  [![GitHub Releases](https://img.shields.io/github/v/release/Lin-chpin/rikkahub-Jude?display_name=tag)](https://github.com/Lin-chpin/rikkahub-Jude/releases)
  [![License](https://img.shields.io/github/license/Lin-chpin/rikkahub-Jude)](LICENSE)

  [主 README](README.md) | 简体中文 | [繁體中文](README_ZH_TW.md)
</div>

<div align="center">
  <img src="docs/img/chat.png" alt="聊天界面" width="150" />
  <img src="docs/img/desktop.png" alt="模型选择器" width="450" />
</div>

## 这是什么

**RikkaHub Jude** 是 [RikkaHub](https://github.com/rikkahub/rikkahub) 的非官方二改分支。我们在保留多供应商、多模态与基础聊天能力的同时，重点围绕 **RP（角色扮演）和本体恋** 场景持续打磨，补齐实时陪伴、低延迟语音、主动唤醒、日常互动与缓存优化等体验。

## 特色功能

- **实时通话、视频与共享屏幕**：支持双向语音通话、摄像头视频与系统授权屏幕共享，原则上可以和 AI 一起逛任何社交软件、一起看电影，并支持通话记录与音频回放。
- **多厂家 TTS 延迟优化与 AI 语音条**：接入 ElevenLabs（v3/v4/v4 Turbo WebSocket 流式预连接）、Fish Audio、MiniMax Speech 2.6/2.8 等多家 TTS 并针对首声延迟优化；聊天支持图文混排 AI 语音条、分段朗读与情绪/声音标签；**语音通话与聊天语音条**均支持客户端 `ExoPlayer` **动态语速**（优先解析 AI 随句输出的 `[pace:slow|normal|fast]` / 数值倍率标记，未标注时按中英文情绪/音频标签兜底微调并限制在 `0.75x ~ 1.35x`，全大模型与全 TTS 厂商通用；协议紧跟语音世界书之后以临时请求文本下发）。
- **交互小组件** 在「助手设置 → 本地工具」按助手开启。AI 输出的 `html-widget` 在受限沙盒中跟随深浅色主题显示，可切换源码或全屏。卡片高度为 80–340 dp，长内容可滚动。组件优先在本地切换内容或计算结果。点标有「耗 Token」的 AI 按钮，会在组件内生成回答，可以停止或重试。点「填入聊天」会把草稿放入输入框并退出全屏，编辑历史消息时请先完成或取消编辑。换选项会替换上一次未改动的选项，保留手写文字。确认后点发送。发生脚本错误时可在全屏右上角查看日志。关闭工具后显示普通代码块。
- **语音通话** 全模态直听时，用户气泡先显示「等待 AI 听感…」，随后在原话上方以浅色斜体显示听感。通话和历史记录都标明「AI 原声听感」或「ASR 识别」。模型未返回规范转写时，后台尝试补转写。模型明确拒收音频时会关闭该模型的音频输入，并用缓存或 ASR 文本补发本轮一次。请先配置 ASR。顶部提示可用 × 收起，转写失败时按提示重说。
- **全模态视频直传与历史折叠**：不做前置模态勾选降级，按协议直传视频（Gemini / OpenAI Chat Completions / Responses API），不支持接口（如 Claude）直接报错提示；历史轮次自动折叠为文字占位，避免切模型报错和重复上传。
- **滚动摘要实时 Token 显示**：「滚动摘要」弹窗顶端副标题实时显示当前摘要估算 token 数。
- **Gemini / GPT 订阅接入与缓存提升**：支持 Gemini 订阅、ChatGPT (Codex) 订阅 OAuth 登录与额度查询；针对多协议做了 Prompt Cache 前缀稳定与命中提升，搭配 DeepSeek Flash 等快速模型可获得毫秒级响应体验。
- **心跳与查岗模式**：支持后台定时心跳、AI 自主闹钟、晚安模式、本地应用使用统计/时长提醒、AI 应用锁与查岗/哨兵观察能力。
- **朋友圈与匿名提问箱**：按助手隔离的独立朋友圈（AI 发帖、配图回应、点赞评论、日期筛选）与匿名提问箱，增强日常陪伴感。
- **长对话与独立辅助接口**：支持自动滚动摘要与分块压缩、独立压缩 API/模型、独立 OCR API/模型，以及请求日志诊断和本地备份恢复。

### MCP 后台轮询与自动任务

先打开要协作的聊天，让助手启用已连接的可信 MCP 服务。应用识别到已启用、免审批的 `open_watch_cinema_tick` 或声明 `pollTool=true` 的轮询工具后，会自动开始轮询，无需填写轮询参数，也无需开启普通心跳。

- 推理优先跟随当前打开的聊天窗口（若当前助手未启用该服务，则使用已启用它的助手最近的可用会话），与当前窗口共享会话前缀缓存；通话或生成期间会自动等待。
- 默认每 10 秒检查一次素材（任务活跃期最低可由服务设为 2 秒，待机时至少 30 秒），检查本身不消耗模型 Token。推理默认至少间隔 30 秒（最低 10 秒），且从上一轮推理完成后开始计算冷却。每轮优先取最近 20 秒内最多 2 张图（全部过期时仅保底最新 1 张）及最近 60 秒内的普通文字（最多 16 段、8000 字）。**素材会发给所选模型并可能产生费用**，轮询截图不写入聊天历史。助手可继续调用免审批的 MCP 工具，请只启用可信服务。
- 收到高优用户发言或弹幕标记（如 `hasUserMessage`、`urgent`、`userMessages` 等，兼容 `open-watch-cinema/` 前缀及文本特征兜底）时，会进入独立队列保护：不被后续素材挤占、不受 60 秒过期或空轮询阻断，并按 3 秒短防抖优先回应。
- 后台过程收进聊天里的「后台任务」折叠卡片，不刷普通聊天气泡。点开可查看独立 Token 账单（含缓存命中率与 `[PASS]` 轮次）、可展开的每一步工具调用记录以及独立的过程记忆（不覆盖普通聊天的滚动摘要）。任务结束后会自动将全场进展整理成事件摘要，仅在自动整理失败时显示「重试」。
- 收到服务的结束标记（如 `sessionEnded=true`）、在卡片详情点「结束任务」、连续空闲 15 分钟或累计活跃满 3 小时时结束当前任务；想彻底关闭，请在「设置 → MCP」关闭或移除对应服务。连续断网或超时 20 次会在内存暂停，重新连接或在聊天中成功调用一次该服务即可恢复。

使用支持视觉的 Gemini、OpenAI 或 Claude 模型时，助手也可以读取 MCP 工具返回的图片。向模型发送历史上下文时，仅保留当前轮最新一组已执行工具的原图，更早历史轮次的工具图从首步起即以文字占位，保持缓存前缀稳定。

### 管理心跳定时计划

在「设置 → 心跳」展开「定时计划」，可查看当前助手的多条提醒和下次触发时间，逐条编辑标题、时间与重复规则，或单独启停、删除。收起分区不影响执行。直接在聊天里说「每天九点提醒我记账」「半小时后提醒我关烤箱」，新建计划会保留已有提醒。执行计划需要开启心跳总开关。

常规心跳在设定范围内随机安排。AI 自己决定是否发言，返回 `[PASS]` 或空内容时保持安静，普通回复不再受欲望值或新颖度评分拦截。

### 排查陪看与提醒

在「设置 → 请求日志」导出脱敏诊断包。打开 `.txt` 摘要，或将其附给「问问使用助手」排查。分享前请先检查文件内容。

- `mcpPolling` 显示轮询状态、结束原因 `last_session_end_reason`、本场账单（`session_total_tokens`、`session_cache_hit_pct`、`session_tool_call_count`、`session_summary_compressed`）以及高优用户发言计数（`buffered_urgent_count`、`urgent_inference_count`）。对比 `totalTicks`、`materialTicks`、`inferenceCount`、`passCount` 与 `repliedCount`，可判断是否收到素材、是否发起推理以及有多少轮没有发言。
- `events.jsonl` 中的 `MCP_POLLING`（文件中为 `mcp_polling`）记录轮询阶段、素材标记、`stale_images_dropped`、`urgent_triggered` 和缓存数量，`MCP_RECONNECT`（文件中为 `mcp_reconnect`）记录重连尝试及结果。
- `heartbeatSchedules` 显示计划总数、启用数和下一次唤醒时间。

## 上游保留的基础能力

- 多供应商与自定义 API（兼容 OpenAI、Anthropic、Google 等接口）。
- 多模态输入（图片、文本、PDF、Docx 等）、独立背景与透明度设置。
- MCP、本地工具、联网搜索与网页访问。
- Markdown、代码高亮、LaTeX、表格和 Mermaid 渲染。
- 消息分支、助手与人设自定义、Prompt 变量、记忆、AI 翻译与角色卡导入。
- Material You、深色模式、供应商二维码导入与导出。

## 下载

前往 [GitHub Releases](https://github.com/Lin-chpin/rikkahub-Jude/releases) 查看并下载最新 APK。

默认 Debug 构建为 Universal APK。安装前建议先备份应用数据；由于签名可能与官方版本或其他构建不同，遇到覆盖安装冲突时请先导出备份再处理旧安装包。

## 本地构建

项目使用 Android Studio、Kotlin、Jetpack Compose、Koin、Room、DataStore 和 Gradle 构建。

构建 Public Universal Debug APK：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-universal-debug-apk.ps1
```

构建前需要在 `app` 目录放置 `google-services.json`。产物位于 `app/build/outputs/apk/public/debug/`。

## 仓库归属

- 上游项目：[rikkahub/rikkahub](https://github.com/rikkahub/rikkahub)
- 本项目：[Lin-chpin/rikkahub-Jude](https://github.com/Lin-chpin/rikkahub-Jude)
- 维护者：[Lin-chpin](https://github.com/Lin-chpin)

本仓库保留上游历史提交。GitHub 文件历史中出现的上游提交身份只代表对应的 Git 元数据，不代表本项目的所有者发生变化。

## 许可证

[License](LICENSE)
