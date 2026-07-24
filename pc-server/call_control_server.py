"""Stage 3 remote-call control API and Android WebSocket channel."""

from __future__ import annotations

import asyncio
import os
from contextlib import asynccontextmanager, suppress

from dotenv import load_dotenv
from fastapi import Depends, FastAPI, Header, HTTPException, WebSocket, WebSocketDisconnect, status
from pydantic import BaseModel, Field

from stage3.call_store import CallRecord, CallStore

load_dotenv()

CONTROL_TOKEN = os.getenv("CALL_CONTROL_TOKEN", "").strip()
store = CallStore()
clients: set[WebSocket] = set()


class CreateCallRequest(BaseModel):
    callerName: str = Field(default="AI 助手", min_length=1, max_length=80)
    ttlSeconds: int = Field(default=45, ge=10, le=300)
    agentSessionId: str | None = Field(default=None, min_length=1, max_length=128)


def require_token(authorization: str | None = Header(default=None)) -> None:
    if CONTROL_TOKEN and authorization != f"Bearer {CONTROL_TOKEN}":
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="invalid control token")


def incoming_message(record: CallRecord) -> dict:
    return {
        "type": "incoming_call",
        "callId": record.callId,
        "callerName": record.callerName,
        "expiresAt": record.expiresAt,
        "agentSessionId": record.agentSessionId,
    }


async def broadcast(message: dict) -> None:
    dead: list[WebSocket] = []
    for client in tuple(clients):
        try:
            await client.send_json(message)
        except Exception:
            dead.append(client)
    for client in dead:
        clients.discard(client)


async def expiry_loop() -> None:
    while True:
        await asyncio.sleep(1)
        for record in store.expire():
            await broadcast({"type": "call_cancelled", "callId": record.callId, "reason": "expired"})


@asynccontextmanager
async def lifespan(_app: FastAPI):
    task = asyncio.create_task(expiry_loop())
    yield
    task.cancel()
    with suppress(asyncio.CancelledError):
        await task


app = FastAPI(title="AI Phone Call Control", version="3.0", lifespan=lifespan)


@app.get("/health")
async def health() -> dict:
    return {"ok": True, "androidClients": len(clients)}


@app.post("/calls", dependencies=[Depends(require_token)])
async def create_call(request: CreateCallRequest) -> dict:
    record = store.create(request.callerName, request.ttlSeconds, agent_session_id=request.agentSessionId)
    store.transition(record.callId, "ringing")
    await broadcast(incoming_message(record))
    return record.as_dict()


def require_call(call_id: str) -> CallRecord:
    record = store.get(call_id)
    if record is None:
        raise HTTPException(status_code=404, detail="call not found")
    return record


@app.get("/calls/{call_id}", dependencies=[Depends(require_token)])
async def get_call(call_id: str) -> dict:
    return require_call(call_id).as_dict()


@app.post("/calls/{call_id}/cancel", dependencies=[Depends(require_token)])
async def cancel_call(call_id: str) -> dict:
    record = require_call(call_id)
    if record.status not in ("created", "ringing"):
        raise HTTPException(status_code=409, detail=f"cannot cancel a {record.status} call")
    store.transition(call_id, "ended", "cancelled_by_computer")
    await broadcast({"type": "call_cancelled", "callId": call_id, "reason": "cancelled_by_computer"})
    return record.as_dict()


@app.post("/calls/{call_id}/answer", dependencies=[Depends(require_token)])
async def answer_call(call_id: str) -> dict:
    record = require_call(call_id)
    if record.status not in ("ringing", "answered"):
        raise HTTPException(status_code=409, detail=f"cannot answer a {record.status} call")
    store.transition(call_id, "answered")
    return record.as_dict()


@app.post("/calls/{call_id}/hangup", dependencies=[Depends(require_token)])
async def hangup_call(call_id: str) -> dict:
    record = require_call(call_id)
    store.transition(call_id, "ended", "hangup")
    await broadcast({"type": "call_ended", "callId": call_id, "reason": "hangup"})
    return record.as_dict()


async def handle_phone_event(message: dict) -> None:
    event_type = message.get("type")
    if event_type == "hello":
        active_call_ids = message.get("activeCallIds", [])
        if isinstance(active_call_ids, list):
            for active_call_id in active_call_ids:
                if isinstance(active_call_id, str) and store.get(active_call_id) is None:
                    await broadcast(
                        {"type": "call_ended", "callId": active_call_id, "reason": "control_server_restarted"}
                    )
        return
    call_id = message.get("callId")
    if not isinstance(call_id, str):
        return
    record = store.get(call_id)
    if record is None:
        return
    if event_type == "answer" and record.status == "ringing":
        store.transition(call_id, "answered")
    elif event_type == "connected" and record.status in ("ringing", "answered"):
        store.transition(call_id, "connected")
    elif event_type in ("reject", "hangup"):
        store.transition(call_id, "ended", event_type)
        await broadcast({"type": "call_ended", "callId": call_id, "reason": event_type})
    elif event_type == "failed":
        store.transition(call_id, "failed", str(message.get("reason") or "phone_reported_failure"))
        await broadcast(
            {"type": "call_ended", "callId": call_id, "reason": record.failureReason or "failed"}
        )


@app.websocket("/ws/android")
async def android_control(websocket: WebSocket) -> None:
    if CONTROL_TOKEN and websocket.headers.get("x-control-token") != CONTROL_TOKEN:
        await websocket.close(code=1008, reason="invalid control token")
        return
    await websocket.accept()
    clients.add(websocket)
    try:
        for record in store.ringing():
            await websocket.send_json(incoming_message(record))
        while True:
            message = await websocket.receive_json()
            if message.get("type") == "ping":
                await websocket.send_json({"type": "pong"})
            else:
                await handle_phone_event(message)
    except WebSocketDisconnect:
        pass
    finally:
        clients.discard(websocket)


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="0.0.0.0", port=int(os.getenv("CALL_CONTROL_PORT", "7861")))
