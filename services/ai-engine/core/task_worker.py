"""Strict aiokafka worker: manual commit only after event publication is confirmed.

The worker consumes two independent topics with identical strict settings:
``dispatch`` for fan-out valuation/research items and ``job.dispatch`` for single-instance
jobs (holding health, discovery, deep research). Each consumer keeps
``enable_auto_commit=False``, ``max_poll_records=1`` and ``max_poll_interval_ms=600000``
so a long job never triggers a rebalance storm.
"""
from __future__ import annotations

import asyncio
import inspect
import json
import logging
from typing import Any, Awaitable, Callable

from aiokafka import AIOKafkaConsumer, AIOKafkaProducer

from core.trace import bind_trace, with_trace

logger = logging.getLogger(__name__)

REQUIRED_FIELDS = ("subTaskId", "batchId", "userId", "market", "secid", "stockName")
JOB_REQUIRED_FIELDS = ("jobId", "jobType", "userId")


class TaskWorker:
    def __init__(self, runner, *, bootstrap_servers: str, group_id: str,
                 dispatch_topic: str, event_topic: str, dlq_topic: str,
                 cancel_check: Callable[[str], Awaitable[bool]],
                 job_dispatch_topic: str | None = None,
                 job_event_topic: str | None = None,
                 job_runner: Any | None = None,
                 job_cancel_check: Callable[[str], Awaitable[bool]] | None = None,
                 consumer: Any | None = None, producer: Any | None = None,
                 job_consumer: Any | None = None) -> None:
        self._runner = runner
        self._job_runner = job_runner
        self._bootstrap = bootstrap_servers
        self._group_id = group_id
        self._dispatch_topic = dispatch_topic
        self._event_topic = event_topic
        self._job_dispatch_topic = job_dispatch_topic
        self._job_event_topic = job_event_topic or event_topic
        self._dlq_topic = dlq_topic
        self._cancel_check = cancel_check
        self._job_cancel_check = job_cancel_check or cancel_check
        self._consumer = consumer
        self._job_consumer = job_consumer
        self._producer = producer
        self._tasks: list[asyncio.Task] = []

    def consumer_config(self) -> dict[str, Any]:
        return {
            "bootstrap_servers": self._bootstrap,
            "group_id": self._group_id,
            "enable_auto_commit": False,
            "max_poll_records": 1,
            "max_poll_interval_ms": 600000,
            "auto_offset_reset": "earliest",
        }

    def job_consumer_config(self) -> dict[str, Any]:
        config = self.consumer_config()
        config["group_id"] = f"{self._group_id}-jobs"
        return config

    def producer_config(self) -> dict[str, Any]:
        return {
            "bootstrap_servers": self._bootstrap,
            "acks": "all",
            "enable_idempotence": True,
        }

    async def start(self) -> None:
        if self._consumer is None:
            self._consumer = AIOKafkaConsumer(self._dispatch_topic, **self.consumer_config())
        if self._producer is None:
            self._producer = AIOKafkaProducer(**self.producer_config())
        await self._consumer.start()
        if self._job_dispatch_topic and self._job_runner is not None:
            if self._job_consumer is None:
                self._job_consumer = AIOKafkaConsumer(
                    self._job_dispatch_topic, **self.job_consumer_config()
                )
            await self._job_consumer.start()
        await self._producer.start()
        self._tasks.append(asyncio.create_task(self._loop(self._consumer, is_job=False)))
        if self._job_consumer is not None:
            self._tasks.append(asyncio.create_task(self._loop(self._job_consumer, is_job=True)))

    async def stop(self) -> None:
        for task in self._tasks:
            task.cancel()
        for task in self._tasks:
            try:
                await task
            except asyncio.CancelledError:
                pass
        self._tasks.clear()
        if self._consumer is not None:
            await self._consumer.stop()
        if self._job_consumer is not None:
            await self._job_consumer.stop()
        if self._producer is not None:
            await self._producer.stop()

    async def _loop(self, consumer: Any, *, is_job: bool) -> None:
        while True:
            try:
                async for message in consumer:
                    await self.handle_message(message, consumer=consumer, is_job=is_job)
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # keep consuming after transient broker errors
                logger.warning("kafka worker loop error: %s", exc)
                await asyncio.sleep(1)

    async def handle_message(self, message: Any, consumer: Any | None = None,
                             is_job: bool = False) -> None:
        target_consumer = consumer or (self._job_consumer if is_job else self._consumer)
        raw: bytes = message.value
        try:
            task = json.loads(raw.decode("utf-8"))
            if not isinstance(task, dict):
                raise ValueError("payload must be a json object")
        except Exception as exc:
            await self._publish_dlq(raw, "MALFORMED_JSON", str(exc))
            await target_consumer.commit()
            return

        if is_job or task.get("jobId"):
            await self._handle_job(task, raw, target_consumer)
            return

        missing = [field for field in REQUIRED_FIELDS if not task.get(field)]
        if missing:
            await self._publish_dlq(raw, "MISSING_FIELDS", ",".join(missing))
            await target_consumer.commit()
            return

        batch_id = str(task["batchId"])
        # O-04：Java 派发消息带 traceId，Python 日志与回传事件继续使用同一个值
        bind_trace(task.get("traceId"))
        logger.info("task start subTask=%s market=%s secid=%s mode=%s/%s",
                    task.get("subTaskId"), task.get("market"), task.get("secid"),
                    task.get("valuationMode"), task.get("evidenceMode"))
        try:
            if await self._cancel_check(batch_id):
                event = self._cancelled_event(task)
            else:
                run_sig = inspect.signature(self._runner.run)
                if "cancel_check" in run_sig.parameters:
                    event = await self._runner.run(task, cancel_check=self._cancel_check)
                else:
                    event = await self._runner.run(task)
        except Exception as exc:
            event = {
                **{key: task.get(key) for key in REQUIRED_FIELDS},
                "status": "FAILED",
                "errorCode": "WORKER_ERROR",
                "errorMessage": str(exc),
            }

        # publish first; commit only after the broker acknowledges
        await self._publish_event(event)
        logger.info("task done subTask=%s status=%s", task.get("subTaskId"), event.get("status"))
        await target_consumer.commit()

    async def _handle_job(self, task: dict[str, Any], raw: bytes, consumer: Any) -> None:
        missing = [field for field in JOB_REQUIRED_FIELDS if not task.get(field)]
        if missing:
            await self._publish_dlq(raw, "MISSING_FIELDS", ",".join(missing))
            await consumer.commit()
            return
        job_id = str(task["jobId"])
        bind_trace(task.get("traceId"))
        logger.info("job start jobId=%s jobType=%s", job_id, task.get("jobType"))
        try:
            if await self._job_cancel_check(job_id):
                event = self._cancelled_job_event(task)
            elif self._job_runner is None:
                raise RuntimeError("job runner is not configured")
            else:
                event = await self._job_runner.run(task, emit=self._job_emitter(task))
            event = {"schemaVersion": 1, "jobId": job_id,
                     "jobType": task.get("jobType"), "userId": task.get("userId"), **event}
        except Exception as exc:
            event = {
                "schemaVersion": 1,
                "jobId": job_id,
                "jobType": task.get("jobType"),
                "userId": task.get("userId"),
                "status": "ERROR",
                "error": {"code": "WORKER_ERROR", "message": str(exc)},
            }
        await self._publish_job_event(event)
        await consumer.commit()

    def _job_emitter(self, task: dict[str, Any]) -> Callable[[dict[str, Any]], Awaitable[None]]:
        async def emit(partial: dict[str, Any]) -> None:
            payload = {
                "schemaVersion": 1,
                "jobId": str(task.get("jobId")),
                "jobType": task.get("jobType"),
                "userId": task.get("userId"),
                **partial,
            }
            await self._publish_job_event(payload)

        return emit

    async def _publish_event(self, event: dict[str, Any]) -> None:
        event = with_trace(event)
        key = str(event.get("batchId", "")).encode("utf-8")
        value = json.dumps(event, ensure_ascii=False, default=str).encode("utf-8")
        await self._producer.send_and_wait(self._event_topic, key=key, value=value)

    async def _publish_job_event(self, event: dict[str, Any]) -> None:
        event = with_trace(event)
        key = str(event.get("jobId", "")).encode("utf-8")
        value = json.dumps(event, ensure_ascii=False, default=str).encode("utf-8")
        await self._producer.send_and_wait(self._job_event_topic, key=key, value=value)

    async def _publish_dlq(self, raw: bytes, reason: str, detail: str) -> None:
        payload = json.dumps(with_trace({
            "reason": reason,
            "detail": detail,
            "raw": raw.decode("utf-8", errors="ignore"),
        }), ensure_ascii=False).encode("utf-8")
        await self._producer.send_and_wait(self._dlq_topic, value=payload)

    def _cancelled_event(self, task: dict[str, Any]) -> dict[str, Any]:
        return {
            **{key: task.get(key) for key in REQUIRED_FIELDS},
            "status": "CANCELLED",
            "errorCode": "TASK_CANCELLED",
            "errorMessage": "用户取消批次",
        }

    def _cancelled_job_event(self, task: dict[str, Any]) -> dict[str, Any]:
        return {
            "jobId": task.get("jobId"),
            "jobType": task.get("jobType"),
            "userId": task.get("userId"),
            "status": "CANCELLED",
            "progress": {"current": 0, "total": 0, "text": "已取消"},
            "error": {"code": "JOB_CANCELLED", "message": "用户取消任务"},
        }
