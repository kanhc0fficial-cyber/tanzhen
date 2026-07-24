"""Stage 2 AI phone bot: Paraformer -> Agent -> MiniMax -> WebRTC."""

from __future__ import annotations

import uuid

import aiohttp
from dotenv import load_dotenv
from loguru import logger
from pipecat.pipeline.pipeline import Pipeline
from pipecat.pipeline.worker import PipelineParams, PipelineWorker
from pipecat.processors.aggregators.llm_text_processor import LLMTextProcessor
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
    call_id = str(uuid.uuid4())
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
        )
        agent = ExistingAgentProcessor(
            call_id=call_id,
            bridge=MiniMaxAgentBridge(
                api_key=config.minimax_api_key,
                model=config.minimax_llm_model,
                base_url=config.minimax_llm_base_url,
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
                speed=1.0,
                volume=1.0,
                pitch=0,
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
        )

        @transport.event_handler("on_client_connected")
        async def on_client_connected(_transport, _client):
            logger.info("AI call connected: call_id={}", call_id)

        @transport.event_handler("on_client_disconnected")
        async def on_client_disconnected(_transport, _client):
            logger.info("AI call disconnected; cancelling all work: call_id={}", call_id)
            await worker.cancel()

        runner = WorkerRunner(handle_sigint=runner_args.handle_sigint)
        await runner.add_workers(worker)
        await runner.run()


if __name__ == "__main__":
    from pipecat.runner.run import main

    main()
