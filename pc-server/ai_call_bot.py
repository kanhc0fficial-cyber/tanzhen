"""Stage 2 AI phone bot: Paraformer -> Agent -> MiniMax -> WebRTC."""

from __future__ import annotations

import asyncio
import os
import uuid
from pathlib import Path

# Pipecat's RTVI observer imports NLTK sentence tokenization during startup.
# Keep the required tokenizer metadata local so phone calls never depend on a
# first-run network download (which is commonly blocked by network proxies).
os.environ.setdefault("NLTK_DATA", str(Path(__file__).parent / "nltk_data"))

import aiohttp
from dotenv import load_dotenv
from loguru import logger
from pipecat.frames.frames import TTSSpeakFrame
from pipecat.pipeline.pipeline import Pipeline
from pipecat.pipeline.worker import PipelineParams, PipelineWorker
from pipecat.processors.aggregators.llm_text_processor import LLMTextProcessor
from pipecat.processors.frameworks.rtvi import RTVIObserverParams
from pipecat.runner.types import RunnerArguments
from pipecat.transports.base_transport import TransportParams
from pipecat.transports.smallwebrtc.connection import SmallWebRTCConnection
from pipecat.transports.smallwebrtc.transport import SmallWebRTCTransport
from pipecat.workers.runner import WorkerRunner

from stage2.config import Stage2Config
from stage2.dashscope_stt import DashScopeParaformerSTT
from stage2.existing_agent_bridge import ExistingAgentProcessor, MiniMaxAgentBridge
from stage2.minimax_tts import MiniMaxMainlandHttpTTSService
from stage2.text_chunker import ChineseTTSChunker

load_dotenv()


async def bot(runner_args: RunnerArguments):
    config = Stage2Config.from_env()
    request_body = runner_args.body if isinstance(runner_args.body, dict) else {}
    call_id = str(request_body.get("callId") or request_body.get("call_id") or uuid.uuid4())
    agent_session_id = str(request_body.get("agentSessionId") or call_id)
    connection: SmallWebRTCConnection = runner_args.webrtc_connection
    transport = SmallWebRTCTransport(
        webrtc_connection=connection,
        params=TransportParams(
            audio_in_enabled=True,
            audio_in_sample_rate=16_000,
            audio_in_channels=1,
            audio_out_enabled=True,
            audio_out_sample_rate=24_000,
            audio_out_channels=1,
        ),
    )

    async with aiohttp.ClientSession() as http_session:
        stt = DashScopeParaformerSTT(
            api_key=config.dashscope_api_key,
            model=config.dashscope_model,
            websocket_url=config.dashscope_websocket_url,
            max_sentence_silence_ms=config.dashscope_max_sentence_silence_ms,
        )
        agent = ExistingAgentProcessor(
            call_id=agent_session_id,
            bridge=MiniMaxAgentBridge(
                api_key=config.minimax_api_key,
                model=config.minimax_llm_model,
                base_url=config.minimax_llm_base_url,
                thinking_type=config.minimax_thinking_type,
            ),
        )
        text_chunker = LLMTextProcessor(
            text_aggregator=ChineseTTSChunker(min_chars=15, max_chars=50)
        )
        tts = MiniMaxMainlandHttpTTSService(
            api_key=config.minimax_api_key,
            base_url=config.minimax_base_url,
            aiohttp_session=http_session,
            sample_rate=24_000,
            stream=True,
            settings=MiniMaxMainlandHttpTTSService.Settings(
                model=config.minimax_model,
                voice=config.minimax_voice_id,
                speed=config.minimax_speed,
                volume=config.minimax_volume,
                pitch=0,
                emotion=config.minimax_emotion,
                language_boost="Chinese",
            ),
        )

        worker = PipelineWorker(
            Pipeline(
                [
                    transport.input(),
                    stt,
                    agent,
                    text_chunker,
                    tts,
                    transport.output(),
                ]
            ),
            params=PipelineParams(
                audio_in_sample_rate=16_000,
                audio_out_sample_rate=24_000,
                enable_metrics=True,
                enable_usage_metrics=True,
            ),
            idle_timeout_secs=runner_args.pipeline_idle_timeout_secs,
            # Stage 2 intentionally has no Android LLM subtitles. Disabling
            # this legacy RTVI message also avoids unnecessary NLTK sentence
            # tokenization; spoken TTS output and user transcripts remain on.
            rtvi_observer_params=RTVIObserverParams(bot_llm_enabled=False),
        )
        greeting_task: asyncio.Task[None] | None = None

        async def queue_connection_greeting() -> None:
            await asyncio.sleep(config.ai_call_greeting_delay_seconds)
            await worker.queue_frame(
                TTSSpeakFrame(config.ai_call_greeting, append_to_context=False)
            )
            logger.info(
                "AI call greeting queued: call_id={} delay_seconds={}",
                call_id,
                config.ai_call_greeting_delay_seconds,
            )

        @transport.event_handler("on_client_connected")
        async def on_client_connected(_transport, _client):
            nonlocal greeting_task
            logger.info("AI call connected: call_id={} agent_session_id={}", call_id, agent_session_id)
            if config.ai_call_greeting:
                greeting_task = asyncio.create_task(queue_connection_greeting())

        @transport.event_handler("on_client_disconnected")
        async def on_client_disconnected(_transport, _client):
            logger.info("AI call disconnected; cancelling all work: call_id={}", call_id)
            if greeting_task and not greeting_task.done():
                greeting_task.cancel()
            await worker.cancel()

        @worker.event_handler("on_pipeline_error")
        async def on_pipeline_error(_worker, frame):
            # Fatal ASR/Agent/TTS failures must close the WebRTC session so Android
            # leaves Telecom's "connecting/active" UI and releases AudioRecord.
            logger.error("AI call pipeline failed: call_id={} error={}", call_id, frame)
            await worker.cancel()

        runner = WorkerRunner(handle_sigint=runner_args.handle_sigint)
        await runner.add_workers(worker)
        await runner.run()


if __name__ == "__main__":
    from pipecat.runner.run import main

    main()
