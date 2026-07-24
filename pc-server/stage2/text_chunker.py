"""Chinese-first streaming text aggregation for low-latency TTS."""

from __future__ import annotations

from collections.abc import AsyncIterator

from pipecat.utils.text.base_text_aggregator import Aggregation, AggregationType, BaseTextAggregator


class ChineseTTSChunker(BaseTextAggregator):
    """Emits ordered 15–50 character chunks at natural punctuation boundaries."""

    HARD_BOUNDARIES = frozenset("。！？!?；;\n")
    SOFT_BOUNDARIES = frozenset("，,、：:")

    def __init__(self, *, min_chars: int = 15, max_chars: int = 50):
        super().__init__(aggregation_type=AggregationType.SENTENCE)
        if min_chars < 1 or max_chars < min_chars:
            raise ValueError("TTS 分段范围无效")
        self._min_chars = min_chars
        self._max_chars = max_chars
        self._buffer = ""

    @property
    def text(self) -> Aggregation:
        return Aggregation(self._buffer.strip(), AggregationType.SENTENCE)

    async def aggregate(self, text: str) -> AsyncIterator[Aggregation]:
        for char in text:
            self._buffer += char
            length = self._visible_length(self._buffer)
            should_emit = (
                char in self.HARD_BOUNDARIES
                or (char in self.SOFT_BOUNDARIES and length >= self._min_chars)
                or length >= self._max_chars
            )
            if should_emit:
                result = self._take_buffer()
                if result:
                    yield Aggregation(result, AggregationType.SENTENCE)

    async def flush(self) -> Aggregation | None:
        result = self._take_buffer()
        return Aggregation(result, AggregationType.SENTENCE) if result else None

    async def handle_interruption(self):
        await self.reset()

    async def reset(self):
        self._buffer = ""

    def _take_buffer(self) -> str:
        result = self._buffer.strip()
        self._buffer = ""
        return result

    @staticmethod
    def _visible_length(text: str) -> int:
        return sum(not char.isspace() for char in text)
