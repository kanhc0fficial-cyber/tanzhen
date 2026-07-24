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


@dataclass(frozen=True)
class Stage2Config:
    dashscope_api_key: str
    minimax_api_key: str
    dashscope_model: str = "paraformer-realtime-v2"
    dashscope_websocket_url: str | None = None
    minimax_llm_model: str = "MiniMax-M3"
    minimax_llm_base_url: str = "https://api.minimaxi.com/v1"
    minimax_model: str = "speech-2.8-turbo"
    minimax_voice_id: str = "male-qn-qingse"
    minimax_base_url: str = "https://api.minimaxi.com/v1/t2a_v2"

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
            minimax_llm_model=_read_env("MINIMAX_LLM_MODEL", "MiniMax-M3"),
            minimax_llm_base_url=_read_env(
                "MINIMAX_LLM_BASE_URL", "https://api.minimaxi.com/v1"
            ),
            minimax_model=_read_env("MINIMAX_MODEL", "speech-2.8-turbo"),
            minimax_voice_id=_read_env("MINIMAX_VOICE_ID", "male-qn-qingse"),
            minimax_base_url=_read_env(
                "MINIMAX_BASE_URL", "https://api.minimaxi.com/v1/t2a_v2"
            ),
        )
