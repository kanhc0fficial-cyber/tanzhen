"""Compatibility adapter for MiniMax's current mainland HTTP TTS endpoint."""

from __future__ import annotations

import aiohttp
from pipecat.services.minimax.tts import MiniMaxHttpTTSService


class MiniMaxMainlandHttpTTSService(MiniMaxHttpTTSService):
    """Use the current Bearer-only endpoint without Pipecat's legacy GroupId.

    Pipecat 1.6 always appends ``?GroupId=...``. Current mainland MiniMax
    credentials do not require that query parameter and an empty GroupId can
    select the wrong billing context. This adapter preserves Pipecat's streaming
    implementation while restoring the exact configured endpoint URL.
    """

    def __init__(
        self,
        *,
        api_key: str,
        base_url: str,
        aiohttp_session: aiohttp.ClientSession,
        **kwargs,
    ):
        super().__init__(
            api_key=api_key,
            base_url=base_url,
            group_id="",
            aiohttp_session=aiohttp_session,
            **kwargs,
        )
        self._base_url = base_url
