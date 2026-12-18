import json
from dataclasses import dataclass

from core.task_worker import TaskWorker

TASK = {
    "subTaskId": "st-1",
    "batchId": "batch-1",
    "userId": 1,
    "market": "A_SHARE",
    "secid": "1.600519",
    "stockName": "贵州茅台",
}


@dataclass
class Message:
    value: bytes


class FakeConsumer:
    def __init__(self, log):
        self.log = log

    async def commit(self):
        self.log.append("commit")


class FakeProducer:
    def __init__(self, log):
        self.log = log
        self.sends = []

    async def send_and_wait(self, topic, value=None, key=None):
        self.log.append("produce")
        self.sends.append({"topic": topic, "value": value, "key": key})


class FakeRunner:
    def __init__(self, log, event):
        self.log = log
        self.event = event
        self.calls = []

    async def run(self, task):
        self.log.append("run")
        self.calls.append(task)
        return self.event


class FakeJobRunner:
    def __init__(self, log, event, steps=None):
        self.log = log
        self.event = event
        self.steps = steps or []
        self.calls = []

    async def run(self, task, emit=None):
        self.log.append("job-run")
        self.calls.append(task)
        for step in self.steps:
            if emit is not None:
                await emit(step)
        return self.event


def build_worker(log, event, cancel=False):
    runner = FakeRunner(log, event)

    async def cancel_check(_batch_id):
        return cancel

    consumer = FakeConsumer(log)
    producer = FakeProducer(log)
    worker = TaskWorker(
        runner,
        bootstrap_servers="localhost:9092",
        group_id="group",
        dispatch_topic="dispatch",
        event_topic="event",
        dlq_topic="dlq",
        cancel_check=cancel_check,
        consumer=consumer,
        producer=producer,
    )
    return worker, runner, consumer, producer


def build_job_worker(log, event, steps=None, cancel=False):
    runner = FakeRunner(log, {})
    job_runner = FakeJobRunner(log, event, steps)

    async def cancel_check(_task_id):
        return cancel

    consumer = FakeConsumer(log)
    job_consumer = FakeConsumer(log)
    producer = FakeProducer(log)
    worker = TaskWorker(
        runner,
        bootstrap_servers="localhost:9092",
        group_id="group",
        dispatch_topic="dispatch",
        event_topic="event",
        dlq_topic="dlq",
        cancel_check=cancel_check,
        job_dispatch_topic="job-dispatch",
        job_event_topic="job-event",
        job_runner=job_runner,
        job_cancel_check=cancel_check,
        consumer=consumer,
        producer=producer,
        job_consumer=job_consumer,
    )
    return worker, job_runner, job_consumer, producer


JOB = {
    "schemaVersion": 1,
    "jobId": "job-1",
    "jobType": "HOLDING_HEALTH",
    "userId": 1,
    "input": {"snapshot": {"currencies": []}},
}


def test_consumer_config_is_strict():
    worker, _, _, _ = build_worker([], {})
    config = worker.consumer_config()
    assert config["enable_auto_commit"] is False
    assert config["max_poll_records"] == 1
    assert config["max_poll_interval_ms"] == 600000
    assert config["auto_offset_reset"] == "earliest"


async def test_event_is_published_before_offset_commit():
    log = []
    event = {"batchId": "batch-1", "status": "SUCCEEDED"}
    worker, runner, consumer, producer = build_worker(log, event)

    await worker.handle_message(Message(json.dumps(TASK).encode("utf-8")))

    assert log == ["run", "produce", "commit"]
    assert producer.sends[0]["topic"] == "event"
    assert producer.sends[0]["key"] == b"batch-1"
    assert runner.calls[0]["subTaskId"] == "st-1"


async def test_malformed_message_goes_to_dlq_and_commits():
    log = []
    worker, runner, consumer, producer = build_worker(log, {})

    await worker.handle_message(Message(b"{not-json"))

    assert runner.calls == []
    assert producer.sends[0]["topic"] == "dlq"
    assert log == ["produce", "commit"]
    assert b"MALFORMED_JSON" in producer.sends[0]["value"]


async def test_missing_fields_go_to_dlq():
    log = []
    worker, runner, _, producer = build_worker(log, {})

    await worker.handle_message(Message(json.dumps({"batchId": "b"}).encode("utf-8")))

    assert runner.calls == []
    assert producer.sends[0]["topic"] == "dlq"
    assert b"MISSING_FIELDS" in producer.sends[0]["value"]


async def test_cancelled_batch_skips_runner_and_publishes_cancel_event():
    log = []
    worker, runner, _, producer = build_worker(log, {}, cancel=True)

    await worker.handle_message(Message(json.dumps(TASK).encode("utf-8")))

    assert runner.calls == []
    assert producer.sends[0]["topic"] == "event"
    payload = json.loads(producer.sends[0]["value"].decode("utf-8"))
    assert payload["status"] == "CANCELLED"
    assert log == ["produce", "commit"]


async def test_trace_id_is_echoed_on_task_and_job_events():
    """O-04：Java 派发的 traceId 必须原样回传到结果事件，供消费端 MDC 与前端任务详情使用。"""
    log = []
    worker, _, consumer, producer = build_worker(log, {"batchId": "batch-1", "status": "SUCCEEDED"})
    await worker.handle_message(
        Message(json.dumps({**TASK, "traceId": "trace-o04"}).encode("utf-8")), consumer)
    payload = json.loads(producer.sends[0]["value"].decode("utf-8"))
    assert payload["traceId"] == "trace-o04"

    job_log = []
    job_worker, _, job_consumer, job_producer = build_job_worker(
        job_log, {"status": "DONE", "progress": {"current": 1, "total": 1}})
    await job_worker.handle_message(
        Message(json.dumps({**JOB, "traceId": "trace-job-o04"}).encode("utf-8")),
        job_consumer, is_job=True)
    job_payload = json.loads(job_producer.sends[-1]["value"].decode("utf-8"))
    assert job_payload["traceId"] == "trace-job-o04"


def test_job_consumer_uses_the_same_strict_config():
    worker, _, _, _ = build_job_worker([], {})
    config = worker.job_consumer_config()
    assert config["enable_auto_commit"] is False
    assert config["max_poll_records"] == 1
    assert config["max_poll_interval_ms"] == 600000
    assert config["group_id"].endswith("-jobs")


async def test_job_steps_are_published_before_the_final_event_and_commit():
    log = []
    steps = [{"status": "RUNNING", "step": {"stepNo": 1, "stepKey": "concentration",
                                            "status": "DONE", "output": {"top1": 100}}}]
    final = {"status": "DONE", "progress": {"current": 6, "total": 6},
             "result": {"reportMarkdown": "# 体检"}}
    worker, job_runner, job_consumer, producer = build_job_worker(log, final, steps)

    await worker.handle_message(Message(json.dumps(JOB).encode("utf-8")),
                                consumer=job_consumer, is_job=True)

    assert job_runner.calls[0]["jobId"] == "job-1"
    assert [send["topic"] for send in producer.sends] == ["job-event", "job-event"]
    assert producer.sends[0]["key"] == b"job-1"
    step_event = json.loads(producer.sends[0]["value"].decode("utf-8"))
    assert step_event["step"]["stepKey"] == "concentration"
    final_event = json.loads(producer.sends[1]["value"].decode("utf-8"))
    assert final_event["status"] == "DONE"
    assert final_event["schemaVersion"] == 1
    assert log == ["job-run", "produce", "produce", "commit"]


async def test_cancelled_job_skips_runner_and_publishes_cancel():
    log = []
    worker, job_runner, job_consumer, producer = build_job_worker(log, {}, cancel=True)

    await worker.handle_message(Message(json.dumps(JOB).encode("utf-8")),
                                consumer=job_consumer, is_job=True)

    assert job_runner.calls == []
    payload = json.loads(producer.sends[0]["value"].decode("utf-8"))
    assert payload["status"] == "CANCELLED"
    assert payload["error"]["code"] == "JOB_CANCELLED"
    assert log == ["produce", "commit"]


async def test_job_missing_fields_go_to_dlq():
    log = []
    worker, job_runner, job_consumer, producer = build_job_worker(log, {})

    await worker.handle_message(Message(json.dumps({"jobId": "job-1"}).encode("utf-8")),
                                consumer=job_consumer, is_job=True)

    assert job_runner.calls == []
    assert producer.sends[0]["topic"] == "dlq"
    assert b"MISSING_FIELDS" in producer.sends[0]["value"]
    assert log == ["produce", "commit"]
