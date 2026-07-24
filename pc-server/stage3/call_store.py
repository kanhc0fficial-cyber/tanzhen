from __future__ import annotations

import time
import uuid
from dataclasses import asdict, dataclass
from typing import Literal


CallStatus = Literal["created", "ringing", "answered", "connected", "ended", "failed"]


@dataclass
class CallRecord:
    callId: str
    callerName: str
    createdAt: int
    expiresAt: int
    status: CallStatus
    agentSessionId: str
    failureReason: str | None = None

    def as_dict(self) -> dict:
        return asdict(self)


class CallStore:
    """In-memory stage-three call state. One process is the source of truth."""

    def __init__(self) -> None:
        self._calls: dict[str, CallRecord] = {}

    def create(
        self,
        caller_name: str,
        ttl_seconds: int,
        *,
        call_id: str | None = None,
        agent_session_id: str | None = None,
        now: int | None = None,
    ) -> CallRecord:
        timestamp = int(time.time()) if now is None else now
        record = CallRecord(
            callId=call_id or str(uuid.uuid4()),
            callerName=caller_name,
            createdAt=timestamp,
            expiresAt=timestamp + ttl_seconds,
            status="created",
            agentSessionId=agent_session_id or str(uuid.uuid4()),
        )
        if record.callId in self._calls:
            raise ValueError("callId already exists")
        self._calls[record.callId] = record
        return record

    def get(self, call_id: str) -> CallRecord | None:
        return self._calls.get(call_id)

    def transition(self, call_id: str, status: CallStatus, reason: str | None = None) -> CallRecord:
        record = self._calls.get(call_id)
        if record is None:
            raise KeyError(call_id)
        if record.status in ("ended", "failed"):
            return record
        record.status = status
        record.failureReason = reason
        return record

    def ringing(self, now: int | None = None) -> list[CallRecord]:
        timestamp = int(time.time()) if now is None else now
        return [
            record
            for record in self._calls.values()
            if record.status == "ringing" and record.expiresAt > timestamp
        ]

    def expire(self, now: int | None = None) -> list[CallRecord]:
        timestamp = int(time.time()) if now is None else now
        expired = [
            record
            for record in self._calls.values()
            if record.status in ("created", "ringing") and record.expiresAt <= timestamp
        ]
        for record in expired:
            record.status = "ended"
            record.failureReason = "expired"
        return expired

