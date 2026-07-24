"""Thin, cancellation-aware adapter between final ASR text and an existing agent."""

from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Callable
from typing import Protocol

from loguru import logger
from openai import AsyncOpenAI
from pipecat.frames.frames import (
    CancelFrame,
    EndFrame,
    Frame,
    InterruptionFrame,
    LLMFullResponseEndFrame,
    LLMFullResponseStartFrame,
    LLMTextFrame,
    TranscriptionFrame,
)
from pipecat.processors.frame_processor import FrameDirection, FrameProcessor


class AgentBridge(Protocol):
    async def stream_reply(
        self,
        user_text: str,
        call_id: str,
        cancel_event: asyncio.Event,
    ) -> AsyncIterator[str]: ...


class MiniMaxAgentBridge:
    """Default bridge using MiniMax's OpenAI-compatible streaming endpoint.

    Replace this object with the existing desktop agent's implementation of the
    same ``stream_reply`` contract to retain its database and tool execution.
    """

    def __init__(
        self,
        *,
        api_key: str,
        model: str = "MiniMax-M3",
        base_url: str = "https://api.minimaxi.com/v1",
        system_prompt: str | None = None,
        thinking_type: str = "adaptive",
        client: AsyncOpenAI | None = None,
    ):
        self._client = client or AsyncOpenAI(api_key=api_key, base_url=base_url)
        self._model = model
        self._thinking_type = thinking_type
        self._system_prompt = system_prompt or (
            "你是电话中的 AI 助手。回答自然、简洁、准确。"
            "你的回答会被直接朗读，因此不要使用 Markdown、项目符号、表格、链接或表情。"
        )
        self._history: list[dict[str, str]] = []

    async def stream_reply(
        self,
        user_text: str,
        call_id: str,
        cancel_event: asyncio.Event,
    ) -> AsyncIterator[str]:
        messages = [
            {"role": "system", "content": self._system_prompt},
            *self._history,
            {"role": "user", "content": user_text},
        ]
        stream = await self._client.chat.completions.create(
            model=self._model,
            messages=messages,
            stream=True,
            # MiniMax-M3 exposes adaptive thinking in the normal content stream,
            # including its <think> section. The phone intentionally speaks the
            # complete public model output when adaptive mode is configured.
            extra_body={"thinking": {"type": self._thinking_type}},
        )
        complete: list[str] = []
        try:
            async for chunk in stream:
                if cancel_event.is_set():
                    raise asyncio.CancelledError
                text = chunk.choices[0].delta.content if chunk.choices else None
                if text:
                    complete.append(text)
                    yield text
        finally:
            close = getattr(stream, "close", None)
            if close:
                result = close()
                if asyncio.iscoroutine(result):
                    await result

        if not cancel_event.is_set():
            self._history.extend(
                [
                    {"role": "user", "content": user_text},
                    {"role": "assistant", "content": "".join(complete)},
                ]
            )
            logger.info("Agent reply complete: call_id={} chars={}", call_id, len("".join(complete)))


class CallableAgentBridge:
    """Adapts an existing agent function without coupling it to Pipecat."""

    def __init__(
        self,
        stream_function: Callable[[str, str, asyncio.Event], AsyncIterator[str]],
    ):
        self._stream_function = stream_function

    async def stream_reply(
        self,
        user_text: str,
        call_id: str,
        cancel_event: asyncio.Event,
    ) -> AsyncIterator[str]:
        async for text in self._stream_function(user_text, call_id, cancel_event):
            yield text


class ExistingAgentProcessor(FrameProcessor):
    """Runs one cancellable agent response for every final transcription."""

    def __init__(self, *, bridge: AgentBridge, call_id: str, **kwargs):
        super().__init__(**kwargs)
        self._bridge = bridge
        self._call_id = call_id
        self._reply_task: asyncio.Task | None = None
        self._cancel_event: asyncio.Event | None = None

    async def process_frame(self, frame: Frame, direction: FrameDirection):
        await super().process_frame(frame, direction)

        if isinstance(frame, InterruptionFrame):
            await self._cancel_reply()
            await self.push_frame(frame, direction)
        elif isinstance(frame, TranscriptionFrame):
            if frame.text.strip():
                await self._start_reply(frame.text.strip())
        elif isinstance(frame, (EndFrame, CancelFrame)):
            await self._cancel_reply()
            await self.push_frame(frame, direction)
        else:
            await self.push_frame(frame, direction)

    async def cleanup(self):
        await self._cancel_reply()
        await super().cleanup()

    async def _start_reply(self, user_text: str) -> None:
        await self._cancel_reply()
        self._cancel_event = asyncio.Event()
        self._reply_task = self.create_task(
            self._run_reply(user_text, self._cancel_event),
            f"agent-reply-{self._call_id}",
        )

    async def _run_reply(self, user_text: str, cancel_event: asyncio.Event) -> None:
        logger.info("Agent input: call_id={} text={}", self._call_id, user_text)
        started = False
        try:
            await self.push_frame(LLMFullResponseStartFrame())
            started = True
            async for text in self._bridge.stream_reply(user_text, self._call_id, cancel_event):
                if cancel_event.is_set():
                    raise asyncio.CancelledError
                if text:
                    await self.push_frame(LLMTextFrame(text))
            if not cancel_event.is_set():
                await self.push_frame(LLMFullResponseEndFrame())
        except asyncio.CancelledError:
            logger.info("Agent reply cancelled: call_id={}", self._call_id)
            raise
        except Exception as exc:
            if started:
                await self.push_frame(LLMFullResponseEndFrame())
            await self.push_error(f"Agent 请求失败：{exc}", exception=exc)
        finally:
            if self._reply_task is asyncio.current_task():
                self._reply_task = None

    async def _cancel_reply(self) -> None:
        if self._cancel_event:
            self._cancel_event.set()
        if self._reply_task and self._reply_task is not asyncio.current_task():
            await self.cancel_task(self._reply_task)
        self._reply_task = None
        self._cancel_event = None
