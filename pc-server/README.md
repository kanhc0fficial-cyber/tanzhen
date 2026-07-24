# 电脑端 AI 电话（阶段二）

当前电脑端已经从阶段一回声测试升级为以下管线：

```text
手机 16 kHz 单声道 PCM
→ DashScope paraformer-realtime-v2
→ ExistingAgentProcessor / MiniMax-M3 流式输出
→ 15～50 字中文文本分段
→ MiniMax HTTP 流式 TTS
→ SmallWebRTC
→ 手机播放
```

这里只实现阶段二，没有加入远程来电控制、Tailscale 控制通道、字幕或自定义 UI。

## 配置

需要 Python 3.11+。安装依赖：

```powershell
cd pc-server
py -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements.txt
```

支持直接读取 Windows 用户级环境变量，即使这些变量是在 Codex 启动后新增的：

```text
DASHSCOPE_API_KEY
MINIMAX_API_KEY
```

同一个 `MINIMAX_API_KEY` 同时用于 MiniMax-M3 文本模型和 MiniMax 语音合成。M3 显式关闭 thinking，避免思考内容进入电话朗读。可选配置见 `.env.example`。当前 MiniMax 中国大陆 HTTP API 不要求 Group ID；项目包含一个 Pipecat 1.6 兼容适配，避免旧 SDK 自动追加空的 `GroupId` 查询参数。

如果已获得阿里云百炼业务空间 ID，建议额外设置专属地址：

```text
DASHSCOPE_WEBSOCKET_URL=wss://业务空间ID.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference
```

未设置时使用 DashScope 公共地址。

## 先单测 ASR

准备一个 16 kHz、单声道、16-bit PCM WAV 文件：

```powershell
python asr_test.py .\test.wav
```

测试长静默保活（示例 10 分钟）：

```powershell
python asr_test.py .\test.wav --idle-seconds 600
```

日志应同时出现 `[interim]` 和 `[final]`，结束时出现 `[complete]` 和延迟指标。

## 启动 AI 电话

```powershell
python ai_call_bot.py --transport webrtc --host 0.0.0.0 --port 7860
```

Android 端地址保持：

```text
http://电脑局域网或Tailscale地址:7860/api/offer
```

阶段一回声程序 `echo_bot.py` 仍保留，仅用于定位 WebRTC 音频问题；正常 AI 通话请启动 `ai_call_bot.py`。

## Agent 接口

仓库里没有原电脑 Agent 的实现，因此默认桥直接调用 MiniMax-M3。真正的桌面 Agent 只需实现：

```python
async def stream_reply(user_text: str, call_id: str, cancel_event):
    yield "第一段文本"
    yield "第二段文本"
```

然后用 `CallableAgentBridge` 包装并替换 `ai_call_bot.py` 中的 `MiniMaxAgentBridge`。这样数据库、工具调用仍归原 Agent，Pipecat 只处理语音管线。

## 打断行为

Paraformer 返回本轮第一个临时识别结果时，管线会广播打断：

1. 设置 Agent 的取消事件并取消生成任务；
2. 清除文本分段器中尚未送入 TTS 的内容；
3. 取消未完成的 TTS 上下文；
4. 清空电脑端 WebRTC 待播放音频队列；
5. 最终识别结果到达后启动新回答。

手机 WebRTC 抖动缓冲区中已经进入的少量音频可能继续播放几十到几百毫秒。

## 本地验证

```powershell
python -m compileall -q ai_call_bot.py asr_test.py stage2 tests
python -m unittest discover -v
```

测试覆盖临时/最终 ASR 结果区分、中文顺序分段、MiniMax-M3 流式输出与 thinking 关闭参数、取消不写入历史、最终文本触发 Agent，以及打断取消运行中的 Agent。
