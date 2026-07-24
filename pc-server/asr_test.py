"""Standalone Paraformer realtime ASR smoke test for a 16 kHz mono PCM WAV file."""

from __future__ import annotations

import argparse
import time
import wave

import dashscope
from dashscope.audio.asr import Recognition, RecognitionCallback, RecognitionResult
from dotenv import load_dotenv
from stage2.config import _read_env

PACKET_BYTES = 3200  # 100 ms of 16 kHz, mono, signed 16-bit PCM


class Callback(RecognitionCallback):
    def __init__(self):
        self.final_count = 0

    def on_open(self) -> None:
        print("[connected] DashScope WebSocket opened")

    def on_event(self, result: RecognitionResult) -> None:
        sentence = result.get_sentence() or {}
        text = sentence.get("text", "").strip()
        if not text:
            return
        if RecognitionResult.is_sentence_end(sentence):
            self.final_count += 1
            print(f"[final] {text}")
        else:
            print(f"[interim] {text}")

    def on_complete(self) -> None:
        print("[complete] recognition finished")

    def on_error(self, result: RecognitionResult) -> None:
        print(f"[error] request_id={result.request_id} message={result.message}")

    def on_close(self) -> None:
        print("[closed] DashScope WebSocket closed")


def main() -> None:
    load_dotenv()
    parser = argparse.ArgumentParser()
    parser.add_argument("wav", help="16 kHz mono PCM WAV file")
    parser.add_argument(
        "--idle-seconds",
        type=int,
        default=0,
        help="after the file, keep sending silence to verify heartbeat",
    )
    args = parser.parse_args()

    api_key = _read_env("DASHSCOPE_API_KEY")
    if not api_key:
        raise SystemExit("DASHSCOPE_API_KEY is missing")
    dashscope.api_key = api_key
    websocket_url = _read_env("DASHSCOPE_WEBSOCKET_URL")
    if websocket_url:
        dashscope.base_websocket_api_url = websocket_url

    with wave.open(args.wav, "rb") as source:
        actual = (source.getframerate(), source.getnchannels(), source.getsampwidth())
        if actual != (16_000, 1, 2):
            raise SystemExit(f"WAV must be 16000 Hz/mono/16-bit; got {actual}")
        audio = source.readframes(source.getnframes())

    callback = Callback()
    recognition = Recognition(
        model=_read_env("DASHSCOPE_MODEL", "paraformer-realtime-v2"),
        format="pcm",
        sample_rate=16_000,
        language_hints=["zh", "en"],
        semantic_punctuation_enabled=False,
        max_sentence_silence=400,
        heartbeat=True,
        callback=callback,
    )
    recognition.start()
    for offset in range(0, len(audio), PACKET_BYTES):
        recognition.send_audio_frame(audio[offset : offset + PACKET_BYTES])
        time.sleep(0.1)
    for _ in range(max(0, args.idle_seconds) * 10):
        recognition.send_audio_frame(bytes(PACKET_BYTES))
        time.sleep(0.1)
    recognition.stop()
    print(
        "[metrics] request_id={} first_ms={} last_ms={} finals={}".format(
            recognition.get_last_request_id(),
            recognition.get_first_package_delay(),
            recognition.get_last_package_delay(),
            callback.final_count,
        )
    )


if __name__ == "__main__":
    main()
