from __future__ import annotations

import asyncio
import os
import subprocess
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

# Prevent Pipecat's import-time NLTK downloader from reaching the network in tests.
os.environ.setdefault("NLTK_DATA", str(Path(__file__).parents[1] / "nltk_data"))

import aiohttp
from pipecat.frames.frames import (
    InputAudioRawFrame,
    InterimTranscriptionFrame,
    InterruptionFrame,
    LLMFullResponseEndFrame,
    LLMFullResponseStartFrame,
    LLMTextFrame,
    TranscriptionFrame,
    UserStartedSpeakingFrame,
    UserStoppedSpeakingFrame,
)
from pipecat.tests.utils import SleepFrame, run_test
from pipecat.utils.time import time_now_iso8601

from stage2.config import Stage2Config
from stage2.dashscope_stt import DashScopeParaformerSTT, PACKET_BYTES, parse_recognition_result
from stage2.existing_agent_bridge import ExistingAgentProcessor, MiniMaxAgentBridge
from stage2.minimax_tts import MiniMaxMainlandHttpTTSService
from stage2.text_chunker import ChineseTTSChunker


async def collect(aggregator: ChineseTTSChunker, tokens: list[str]) -> list[str]:
    result: list[str] = []
    for token in tokens:
        async for item in aggregator.aggregate(token):
            result.append(item.text)
    remaining = await aggregator.flush()
    if remaining:
        result.append(remaining.text)
    return result


class FakeRecognitionResult:
    def __init__(self, text: str, final: bool):
        self._sentence = {"text": text, "final": final}

    def get_sentence(self):
        return self._sentence

    def get_request_id(self):
        return "request-1"

    @staticmethod
    def is_sentence_end(sentence):
        return sentence["final"]


class FakeRecognition:
    def __init__(self, **kwargs):
        self.kwargs = kwargs
        self.callback = kwargs["callback"]
        self.sent: list[bytes] = []
        self.stopped = False

    def start(self):
        self.callback.on_open()

    def send_audio_frame(self, packet: bytes):
        self.sent.append(packet)
        if len(self.sent) == 1:
            self.callback.on_event(FakeRecognitionResult("你好", False))
            self.callback.on_event(FakeRecognitionResult("你好。", True))

    def stop(self):
        self.stopped = True
        self.callback.on_complete()
        self.callback.on_close()


class FakeChunk:
    def __init__(self, text: str):
        self.choices = [type("Choice", (), {"delta": type("Delta", (), {"content": text})()})()]


class FakeStream:
    def __init__(self, texts: list[str]):
        self._texts = iter(texts)
        self.closed = False

    def __aiter__(self):
        return self

    async def __anext__(self):
        try:
            return FakeChunk(next(self._texts))
        except StopIteration:
            raise StopAsyncIteration

    async def close(self):
        self.closed = True


class FakeCompletions:
    def __init__(self, stream: FakeStream):
        self.stream = stream
        self.last_request = None

    async def create(self, **kwargs):
        self.last_request = kwargs
        return self.stream


class FakeClient:
    def __init__(self, stream: FakeStream):
        self.chat = type("Chat", (), {"completions": FakeCompletions(stream)})()


class StaticAgentBridge:
    async def stream_reply(self, _user_text, _call_id, cancel_event):
        for text in ["第一段", "第二段。"]:
            if cancel_event.is_set():
                raise asyncio.CancelledError
            yield text


class BlockingAgentBridge:
    def __init__(self):
        self.cancelled = False

    async def stream_reply(self, _user_text, _call_id, cancel_event):
        yield "旧回答"
        try:
            await asyncio.sleep(10)
        finally:
            self.cancelled = cancel_event.is_set()


class Stage2Tests(unittest.IsolatedAsyncioTestCase):
    def test_ai_call_bot_uses_bundled_nltk_data(self):
        env = os.environ.copy()
        env.pop("NLTK_DATA", None)
        result = subprocess.run(
            [
                sys.executable,
                "-c",
                "import ai_call_bot",
            ],
            cwd=Path(__file__).parents[1],
            env=env,
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("Error loading punkt_tab", result.stderr)

    async def test_minimax_tts_adapter_does_not_append_legacy_group_id(self):
        async with aiohttp.ClientSession() as session:
            service = MiniMaxMainlandHttpTTSService(
                api_key="test",
                base_url="https://api.minimaxi.com/v1/t2a_v2",
                aiohttp_session=session,
            )
            self.assertEqual(service._base_url, "https://api.minimaxi.com/v1/t2a_v2")
            await service.cleanup()

    async def test_asr_processor_batches_pcm_and_emits_turn_frames(self):
        instances: list[FakeRecognition] = []

        def factory(**kwargs):
            instance = FakeRecognition(**kwargs)
            instances.append(instance)
            return instance

        processor = DashScopeParaformerSTT(api_key="test", recognition_factory=factory)
        down, up = await run_test(
            processor,
            frames_to_send=[
                InputAudioRawFrame(bytes(PACKET_BYTES), sample_rate=16_000, num_channels=1),
                SleepFrame(0.15),
            ],
        )
        frame_types = [type(frame) for frame in down]
        self.assertEqual(
            frame_types,
            [
                InterruptionFrame,
                UserStartedSpeakingFrame,
                InterimTranscriptionFrame,
                TranscriptionFrame,
                UserStoppedSpeakingFrame,
            ],
        )
        self.assertTrue(any(isinstance(frame, InterruptionFrame) for frame in up))
        self.assertEqual(len(instances[0].sent), 1)
        self.assertTrue(instances[0].stopped)
        self.assertEqual(1200, instances[0].kwargs["max_sentence_silence"])

    async def test_existing_agent_processor_streams_only_final_transcript(self):
        processor = ExistingAgentProcessor(bridge=StaticAgentBridge(), call_id="call-test")
        down, _ = await run_test(
            processor,
            frames_to_send=[
                TranscriptionFrame("你好", "phone", time_now_iso8601(), finalized=True),
                SleepFrame(0.1),
            ],
        )
        self.assertEqual(
            [type(frame) for frame in down],
            [LLMFullResponseStartFrame, LLMTextFrame, LLMTextFrame, LLMFullResponseEndFrame],
        )
        self.assertEqual([frame.text for frame in down if isinstance(frame, LLMTextFrame)], ["第一段", "第二段。"])

    async def test_interruption_cancels_running_agent(self):
        bridge = BlockingAgentBridge()
        processor = ExistingAgentProcessor(bridge=bridge, call_id="call-interrupt")
        down, _ = await run_test(
            processor,
            frames_to_send=[
                TranscriptionFrame("旧问题", "phone", time_now_iso8601(), finalized=True),
                SleepFrame(0.05),
                InterruptionFrame(),
                SleepFrame(0.05),
            ],
        )
        self.assertTrue(bridge.cancelled)
        self.assertIsInstance(down[-1], InterruptionFrame)

    async def test_chunker_prefers_long_comma_phrase_and_keeps_order(self):
        chunker = ChineseTTSChunker(min_chars=15, max_chars=50)
        text = "这是一个足够长的中文短语用来触发逗号切分，后面是一句短话。最后剩余"
        chunks = await collect(chunker, list(text))
        self.assertEqual("".join(chunks), text)
        self.assertEqual(chunks[0][-1], "，")
        self.assertTrue(all(len(chunk) <= 50 for chunk in chunks))

    async def test_chunker_discards_pending_text_on_interruption(self):
        chunker = ChineseTTSChunker()
        async for _ in chunker.aggregate("这段尚未完成"):
            pass
        await chunker.handle_interruption()
        self.assertIsNone(await chunker.flush())

    async def test_minimax_bridge_streams_commits_history_and_enables_adaptive_thinking(self):
        stream = FakeStream(["你好", "。"])
        client = FakeClient(stream)
        bridge = MiniMaxAgentBridge(api_key="test", client=client)
        output = [part async for part in bridge.stream_reply("在吗", "call-1", asyncio.Event())]
        self.assertEqual(output, ["你好", "。"])
        self.assertTrue(stream.closed)
        self.assertEqual(bridge._history[-1]["content"], "你好。")
        self.assertEqual(client.chat.completions.last_request["model"], "MiniMax-M3")
        self.assertEqual(
            client.chat.completions.last_request["extra_body"],
            {"thinking": {"type": "adaptive"}},
        )

    async def test_minimax_bridge_honors_cancellation_without_history(self):
        stream = FakeStream(["不应输出"])
        bridge = MiniMaxAgentBridge(api_key="test", client=FakeClient(stream))
        cancelled = asyncio.Event()
        cancelled.set()
        with self.assertRaises(asyncio.CancelledError):
            _ = [part async for part in bridge.stream_reply("打断", "call-2", cancelled)]
        self.assertEqual(bridge._history, [])
        self.assertTrue(stream.closed)

    def test_asr_result_distinguishes_interim_and_final(self):
        interim = parse_recognition_result(FakeRecognitionResult("临时", False))
        final = parse_recognition_result(FakeRecognitionResult("最终", True))
        self.assertEqual(interim.text, "临时")
        self.assertFalse(interim.is_final)
        self.assertTrue(final.is_final)
        self.assertEqual(PACKET_BYTES, 3200)

    def test_config_reports_every_missing_secret(self):
        names = [
            "DASHSCOPE_API_KEY",
            "MINIMAX_API_KEY",
        ]
        # Explicit empty process variables take precedence over the Windows registry fallback.
        with patch.dict(os.environ, {name: "" for name in names}, clear=False):
            with self.assertRaisesRegex(RuntimeError, "DASHSCOPE_API_KEY.*MINIMAX_API_KEY"):
                Stage2Config.from_env()

    def test_config_reads_tts_speed_and_volume(self):
        values = {
            "DASHSCOPE_API_KEY": "dash-test",
            "MINIMAX_API_KEY": "minimax-test",
            "DASHSCOPE_MAX_SENTENCE_SILENCE_MS": "1500",
            "MINIMAX_SPEED": "1.35",
            "MINIMAX_VOLUME": "7.5",
            "MINIMAX_EMOTION": "calm",
            "MINIMAX_THINKING_TYPE": "disabled",
            "AI_CALL_GREETING": "连接成功，请讲话。",
            "AI_CALL_GREETING_DELAY_SECONDS": "1.25",
        }
        with patch.dict(os.environ, values, clear=False):
            config = Stage2Config.from_env()
        self.assertEqual(1.35, config.minimax_speed)
        self.assertEqual(1500, config.dashscope_max_sentence_silence_ms)
        self.assertEqual(7.5, config.minimax_volume)
        self.assertEqual("calm", config.minimax_emotion)
        self.assertEqual("disabled", config.minimax_thinking_type)
        self.assertEqual("连接成功，请讲话。", config.ai_call_greeting)
        self.assertEqual(1.25, config.ai_call_greeting_delay_seconds)

    def test_config_rejects_out_of_range_tts_values(self):
        values = {
            "DASHSCOPE_API_KEY": "dash-test",
            "MINIMAX_API_KEY": "minimax-test",
            "MINIMAX_SPEED": "2.1",
            "MINIMAX_VOLUME": "5.0",
        }
        with patch.dict(os.environ, values, clear=False):
            with self.assertRaisesRegex(RuntimeError, "MINIMAX_SPEED"):
                Stage2Config.from_env()


if __name__ == "__main__":
    unittest.main()
