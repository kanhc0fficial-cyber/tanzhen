"""Environment-backed configuration for the stage 2 phone bot."""

from __future__ import annotations

import os
from dataclasses import dataclass


def _read_env(name: str, default: str = "") -> str:
    """Read process env, then the Windows user env registry for newly-added keys."""
    value = os.getenv(name)
    if value is not None:
        return value.strip()
    if os.name == "nt":
        try:
            import winreg

            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment") as key:
                value, _ = winreg.QueryValueEx(key, name)
                return str(value).strip()
        except (FileNotFoundError, OSError):
            pass
    return default.strip()


def _read_float(name: str, default: float, minimum: float, maximum: float) -> float:
    raw = _read_env(name, str(default))
    try:
        value = float(raw)
    except ValueError as exc:
        raise RuntimeError(f"{name} 必须是数字，当前值为 {raw!r}") from exc
    if not minimum <= value <= maximum:
        raise RuntimeError(f"{name} 必须在 {minimum} 到 {maximum} 之间，当前值为 {value}")
    return value


def _read_int(name: str, default: int, minimum: int, maximum: int) -> int:
    raw = _read_env(name, str(default))
    try:
        value = int(raw)
    except ValueError as exc:
        raise RuntimeError(f"{name} 必须是整数，当前值为 {raw!r}") from exc
    if not minimum <= value <= maximum:
        raise RuntimeError(f"{name} 必须在 {minimum} 到 {maximum} 之间，当前值为 {value}")
    return value


def _read_choice(name: str, default: str, choices: set[str]) -> str:
    value = _read_env(name, default).lower()
    if value not in choices:
        allowed = ", ".join(sorted(choices))
        raise RuntimeError(f"{name} 必须是以下值之一：{allowed}；当前值为 {value!r}")
    return value


@dataclass(frozen=True)
class Stage2Config:
    dashscope_api_key: str
    minimax_api_key: str
    dashscope_model: str = "paraformer-realtime-v2"
    dashscope_websocket_url: str | None = None
    dashscope_max_sentence_silence_ms: int = 1200
    minimax_llm_model: str = "MiniMax-M3"
    minimax_llm_base_url: str = "https://api.minimaxi.com/v1"
    minimax_model: str = "speech-2.8-turbo"
    minimax_voice_id: str = "male-qn-qingse"
    minimax_base_url: str = "https://api.minimaxi.com/v1/t2a_v2"
    minimax_speed: float = 1.1
    minimax_volume: float = 8.0
    minimax_emotion: str = "fluent"
    minimax_thinking_type: str = "adaptive"
    ai_call_greeting: str = "您好，我是 AI 助手，请讲。"
    ai_call_greeting_delay_seconds: float = 0.8

    @classmethod
    def from_env(cls) -> "Stage2Config":
        required = {
            "DASHSCOPE_API_KEY": _read_env("DASHSCOPE_API_KEY"),
            "MINIMAX_API_KEY": _read_env("MINIMAX_API_KEY"),
        }
        missing = [name for name, value in required.items() if not value]
        if missing:
            raise RuntimeError("缺少阶段二环境变量：" + ", ".join(missing))
        return cls(
            dashscope_api_key=required["DASHSCOPE_API_KEY"],
            minimax_api_key=required["MINIMAX_API_KEY"],
            dashscope_model=_read_env("DASHSCOPE_MODEL", "paraformer-realtime-v2"),
            dashscope_websocket_url=_read_env("DASHSCOPE_WEBSOCKET_URL") or None,
            dashscope_max_sentence_silence_ms=_read_int(
                "DASHSCOPE_MAX_SENTENCE_SILENCE_MS", 1200, 200, 6000
            ),
            minimax_llm_model=_read_env("MINIMAX_LLM_MODEL", "MiniMax-M3"),
            minimax_llm_base_url=_read_env(
                "MINIMAX_LLM_BASE_URL", "https://api.minimaxi.com/v1"
            ),
            minimax_model=_read_env("MINIMAX_MODEL", "speech-2.8-turbo"),
            minimax_voice_id=_read_env("MINIMAX_VOICE_ID", "male-qn-qingse"),
            minimax_base_url=_read_env(
                "MINIMAX_BASE_URL", "https://api.minimaxi.com/v1/t2a_v2"
            ),
            minimax_speed=_read_float("MINIMAX_SPEED", 1.1, 0.5, 2.0),
            minimax_volume=_read_float("MINIMAX_VOLUME", 8.0, 0.0, 10.0),
            minimax_emotion=_read_choice(
                "MINIMAX_EMOTION",
                "fluent",
                {"happy", "sad", "angry", "fearful", "disgusted", "surprised", "calm", "neutral", "fluent"},
            ),
            minimax_thinking_type=_read_choice(
                "MINIMAX_THINKING_TYPE", "adaptive", {"adaptive", "disabled"}
            ),
            ai_call_greeting=_read_env(
                "AI_CALL_GREETING", "您好，我是 AI 助手，请讲。"
            ),
            ai_call_greeting_delay_seconds=_read_float(
                "AI_CALL_GREETING_DELAY_SECONDS", 0.8, 0.0, 5.0
            ),
        )
