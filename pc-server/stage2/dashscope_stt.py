"""DashScope Paraformer realtime STT processor for Pipecat."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Any, Callable

from loguru import logger
from pipecat.frames.frames import (
    CancelFrame,
    EndFrame,
    Frame,
    InputAudioRawFrame,
    InterimTranscriptionFrame,
    StartFrame,
    TranscriptionFrame,
    UserStartedSpeakingFrame,
    UserStoppedSpeakingFrame,
)
from pipecat.processors.frame_processor import FrameDirection, FrameProcessor
from pipecat.utils.time import time_now_iso8601

PCM_SAMPLE_RATE = 16_000
PCM_CHANNELS = 1
PCM_SAMPLE_WIDTH = 2
PACKET_DURATION_MS = 100
PACKET_BYTES = PCM_SAMPLE_RATE * PCM_CHANNELS * PCM_SAMPLE_WIDTH * PACKET_DURATION_MS // 1000


@dataclass(frozen=True)
class RecognitionEvent:
    text: str
    is_final: bool
    request_id: str | None = None


def parse_recognition_result(result: Any) -> RecognitionEvent | None:
    """Convert a DashScope RecognitionResult into a stable internal event."""
    sentence = result.get_sentence() or {}
    text = str(sentence.get("text", "")).strip()
    if not text:
        return None
    result_type = type(result)
    is_final = bool(result_type.is_sentence_end(sentence))
    request_id = result.get_request_id() if hasattr(result, "get_request_id") else None
    return RecognitionEvent(text=text, is_final=is_final, request_id=request_id)


class _RecognitionCallback:
    """Callback target whose public methods match DashScope's callback protocol."""

    def __init__(self, owner: "DashScopeParaformerSTT"):
        self._owner = owner

    def on_open(self) -> None:
        self._owner.enqueue_callback("open", None)

    def on_event(self, result: Any) -> None:
        try:
            event = parse_recognition_result(result)
        except Exception as exc:  # callback threads must never be allowed to die
            self._owner.enqueue_callback("error", f"无法解析 ASR 返回：{exc}")
            return
        if event:
            self._owner.enqueue_callback("result", event)

    def on_complete(self) -> None:
        self._owner.enqueue_callback("complete", None)

    def on_error(self, result: Any) -> None:
        message = getattr(result, "message", None) or str(result)
        self._owner.enqueue_callback("error", message)

    def on_close(self) -> None:
        self._owner.enqueue_callback("close", None)


class DashScopeParaformerSTT(FrameProcessor):
    """Streams 16 kHz mono PCM to Paraformer and emits Pipecat transcripts.

    DashScope's SDK is callback/thread based. This processor bridges callbacks
    safely into the Pipecat asyncio loop, batches WebRTC PCM into 100 ms packets,
    and sends silence while idle so heartbeat-enabled sessions remain connected.
    """

    def __init__(
        self,
        *,
        api_key: str,
        model: str = "paraformer-realtime-v2",
        websocket_url: str | None = None,
        max_sentence_silence_ms: int = 1200,
        recognition_factory: Callable[..., Any] | None = None,
        **kwargs,
    ):
        super().__init__(**kwargs)
        self._api_key = api_key
        self._model = model
        self._websocket_url = websocket_url
        self._max_sentence_silence_ms = max_sentence_silence_ms
        self._recognition_factory = recognition_factory
        self._recognition: Any | None = None
        self._audio_queue: asyncio.Queue[bytes | None] = asyncio.Queue(maxsize=100)
        self._callback_queue: asyncio.Queue[tuple[str, Any] | None] = asyncio.Queue()
        self._audio_buffer = bytearray()
        self._sender_task: asyncio.Task | None = None
        self._callback_task: asyncio.Task | None = None
        self._loop: asyncio.AbstractEventLoop | None = None
        self._speech_active = False
        self._last_interim = ""
        self._closed = True

    def enqueue_callback(self, kind: str, value: Any) -> None:
        if self._loop and not self._loop.is_closed():
            self._loop.call_soon_threadsafe(self._callback_queue.put_nowait, (kind, value))

    async def process_frame(self, frame: Frame, direction: FrameDirection):
        await super().process_frame(frame, direction)

        if isinstance(frame, StartFrame):
            await self.push_frame(frame, direction)
            await self._start_recognition(frame)
        elif isinstance(frame, InputAudioRawFrame):
            await self._queue_audio(frame)
        elif isinstance(frame, (EndFrame, CancelFrame)):
            await self._shutdown()
            await self.push_frame(frame, direction)
        else:
            await self.push_frame(frame, direction)

    async def cleanup(self):
        await self._shutdown()
        await super().cleanup()

    async def _start_recognition(self, frame: StartFrame) -> None:
        if frame.audio_in_sample_rate != PCM_SAMPLE_RATE:
            raise ValueError(
                f"ASR 需要 {PCM_SAMPLE_RATE} Hz PCM，当前管线是 {frame.audio_in_sample_rate} Hz"
            )
        self._loop = asyncio.get_running_loop()
        self._closed = False

        if self._recognition_factory is None:
            import dashscope
            from dashscope.audio.asr import Recognition

            dashscope.api_key = self._api_key
            if self._websocket_url:
                dashscope.base_websocket_api_url = self._websocket_url
            self._recognition_factory = Recognition

        self._recognition = self._recognition_factory(
            model=self._model,
            format="pcm",
            sample_rate=PCM_SAMPLE_RATE,
            language_hints=["zh", "en"],
            semantic_punctuation_enabled=False,
            max_sentence_silence=self._max_sentence_silence_ms,
            punctuation_prediction_enabled=True,
            inverse_text_normalization_enabled=True,
            heartbeat=True,
            callback=_RecognitionCallback(self),
        )
        self._callback_task = self.create_task(self._callback_pump(), "paraformer-callbacks")
        self._sender_task = self.create_task(self._audio_sender(), "paraformer-audio")
        await asyncio.to_thread(self._recognition.start)
        logger.info("DashScope ASR started: model={} packet={} bytes", self._model, PACKET_BYTES)

    async def _queue_audio(self, frame: InputAudioRawFrame) -> None:
        if frame.sample_rate != PCM_SAMPLE_RATE or frame.num_channels != PCM_CHANNELS:
            await self.push_error(
                f"忽略格式不符的音频：{frame.sample_rate} Hz/{frame.num_channels} 声道"
            )
            return
        self._audio_buffer.extend(frame.audio)
        while len(self._audio_buffer) >= PACKET_BYTES:
            packet = bytes(self._audio_buffer[:PACKET_BYTES])
            del self._audio_buffer[:PACKET_BYTES]
            await self._audio_queue.put(packet)

    async def _audio_sender(self) -> None:
        silence = bytes(PACKET_BYTES)
        while True:
            try:
                packet = await asyncio.wait_for(self._audio_queue.get(), timeout=1.0)
            except TimeoutError:
                packet = silence
            if packet is None:
                return
            try:
                await asyncio.to_thread(self._recognition.send_audio_frame, packet)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                await self.push_error(f"ASR 音频发送失败：{exc}", exception=exc)
                return

    async def _callback_pump(self) -> None:
        while True:
            item = await self._callback_queue.get()
            if item is None:
                return
            kind, value = item
            if kind == "result":
                await self._handle_result(value)
            elif kind == "open":
                logger.info("DashScope ASR WebSocket connected")
            elif kind == "complete":
                logger.info("DashScope ASR completed")
            elif kind == "close":
                logger.info("DashScope ASR WebSocket closed")
            elif kind == "error":
                await self.push_error(f"DashScope ASR 错误：{value}")

    async def _handle_result(self, event: RecognitionEvent) -> None:
        if not self._speech_active:
            self._speech_active = True
            await self.broadcast_interruption()
            await self.push_frame(UserStartedSpeakingFrame())

        if event.is_final:
            logger.info("ASR final [{}]: {}", event.request_id or "-", event.text)
            await self.push_frame(
                TranscriptionFrame(
                    event.text,
                    "phone",
                    time_now_iso8601(),
                    finalized=True,
                    result=event,
                )
            )
            await self.push_frame(UserStoppedSpeakingFrame())
            self._speech_active = False
            self._last_interim = ""
        elif event.text != self._last_interim:
            self._last_interim = event.text
            logger.debug("ASR interim: {}", event.text)
            await self.push_frame(
                InterimTranscriptionFrame(
                    event.text,
                    "phone",
                    time_now_iso8601(),
                    result=event,
                )
            )

    async def _shutdown(self) -> None:
        if self._closed:
            return
        self._closed = True
        if self._sender_task:
            await self.cancel_task(self._sender_task)
            self._sender_task = None
        if self._recognition:
            try:
                await asyncio.wait_for(asyncio.to_thread(self._recognition.stop), timeout=10)
            except Exception as exc:
                logger.warning("Error while stopping DashScope ASR: {}", exc)
            self._recognition = None
        if self._callback_task:
            await self.cancel_task(self._callback_task)
            self._callback_task = None
        self._audio_buffer.clear()
        self._speech_active = False
        logger.info("DashScope ASR resources released")
