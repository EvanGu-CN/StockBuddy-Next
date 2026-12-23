"""FastAPI entrypoint: signed internal HTTP API (Kafka worker is added in B-03)."""
from __future__ import annotations

import asyncio
import base64
import json
import logging
import os
from contextlib import asynccontextmanager

import redis.asyncio as redis
from fastapi import APIRouter, Depends, FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse, PlainTextResponse, Response, StreamingResponse
from pydantic import BaseModel, Field

from core import security_crypto
from core.config import settings
from core.internal_auth import require_internal_auth
from providers.company_financial_details import (
    EastmoneySegmentProvider,
    EastmoneyStatementDetailsProvider,
)
from providers.company_fundamentals import EastmoneyFundamentalProvider
from providers.company_valuation import EastmoneyValuationHistoryProvider, SinaFxProvider
from providers.eastmoney import EastmoneyKlineProvider, EastmoneyQuoteProvider, EastmoneyResolveProvider
from providers.tencent_kline import KlineAggregator, TencentKlineProvider
from providers.index_valuation import CsIndexValuationProvider
from providers.market_breadth import EastmoneyBreadthProvider, MarketBreadthAggregator, TencentBreadthProvider
from providers.market_indices import EastmoneyIndexProvider, MarketIndexAggregator, TencentIndexProvider
from providers.market_sectors import EastmoneySectorProvider, MarketSectorAggregator, SinaSectorProvider
from providers.quote_aggregator import QuoteAggregator
from providers.tencent_quotes import TencentQuoteProvider
from providers.watchlist_news import WatchlistNewsProvider
from rag.embedder import build_embedder
from rag.hybrid_retriever import HybridRetriever
from rag.filing_sync import FilingSyncService
from rag.ingestor import Ingestor, MySqlMetadataStore, make_mysql_connection_factory
from rag.qdrant_schema import ensure_collection, resolve_collection
from core.trace import bind_trace, install_trace_filter
from evidence.security_drill import run_prompt_injection_drill

# O-04：日志统一带 traceId；Kafka worker 与内部 HTTP 都会把上游 trace 绑定进来
logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [%(trace_id)s] %(name)s - %(message)s",
)
install_trace_filter()
logger = logging.getLogger("ai_engine")


class QuoteItem(BaseModel):
    market: str
    secid: str


class QuotesRequest(BaseModel):
    items: list[QuoteItem] = Field(default_factory=list)


class KlineRequest(BaseModel):
    market: str
    secid: str
    range: str = "1y"


class ResolveRequest(BaseModel):
    query: str
    limit: int = 10


class FundamentalsRequest(BaseModel):
    market: str
    secid: str
    limit: int = 8


class ValuationHistoryRequest(BaseModel):
    market: str
    secid: str
    years: int = 5


class FxRequest(BaseModel):
    base: str = "HKD"
    quote: str = "CNY"


class MarketIndicesRequest(BaseModel):
    """Index codes only — an index is never a ``(market, secid)`` stock entity."""

    codes: list[str] = Field(default_factory=list)


class IndexValuationRequest(BaseModel):
    index_code: str
    years: int = 5


class MarketBreadthRequest(BaseModel):
    trade_date: str | None = None


class MarketSectorsRequest(BaseModel):
    top: int = 10


class WatchlistNewsItem(BaseModel):
    market: str
    secid: str
    stockName: str = ""


class WatchlistNewsRequest(BaseModel):
    items: list[WatchlistNewsItem] = Field(default_factory=list)
    perItem: int = 6


class SealKeyRequest(BaseModel):
    api_key: str
    provider: str | None = None


class RagIngestRequest(BaseModel):
    market: str
    secid: str
    stock_name: str
    title: str
    source_type: str = "OTHER"
    fiscal_period: str | None = None
    file_name: str | None = None
    source_url: str | None = None
    doc_uid: str | None = None
    user_id: int | None = None
    content_base64: str


class RagSyncFilingsRequest(BaseModel):
    market: str
    secid: str
    stock_name: str
    max_docs: int = Field(default=3, ge=1, le=5)
    max_pages: int = Field(default=40, ge=5, le=80)


class RagSearchRequest(BaseModel):
    query: str
    market: str
    secid: str
    top_k: int = 8
    user_id: int | None = None


class EvalRunRequest(BaseModel):
    """O-03/P0-3：默认 DRY_RUN，可显式传 mode='LIVE' / strategy / limit。"""

    persist: bool = True
    mode: str = "DRY_RUN"
    strategy: str = "two_stage"
    limit: int | None = None

class TestLlmProfileRequest(BaseModel):
    api_base: str
    model_name: str
    api_key_ciphertext: str


class TestSearchProfileRequest(BaseModel):
    provider_type: str
    api_base: str
    search_topic: str | None = None
    api_key_ciphertext: str


class AskStreamRequest(BaseModel):
    """One interactive Ask-DYP round (SSE passthrough, never Kafka)."""

    user_id: int | None = None
    conversation_id: str | None = None
    market: str | None = None
    secid: str | None = None
    stock_name: str | None = None
    question: str
    history: list[dict] = Field(default_factory=list)
    top_k: int = 6
    quote_snapshot: dict | None = None
    deadline_epoch_ms: int | None = None
    ai_source: str = "SITE"


@asynccontextmanager
async def lifespan(app: FastAPI):
    app.state.redis = None
    if os.getenv("AI_ENGINE_DISABLE_REDIS", "0") != "1":
        try:
            client = redis.from_url(
                f"redis://{settings.redis_host}:{settings.redis_port}",
                password=settings.redis_password or None,
                decode_responses=True,
                socket_connect_timeout=1.0,
                socket_timeout=1.0,
            )
            await client.ping()
            app.state.redis = client
        except Exception as exc:  # cache is optional; degrade to memory
            logger.warning("redis unavailable, using memory cache: %s", exc)
    app.state.quote_provider = TencentQuoteProvider(redis_client=app.state.redis)
    app.state.quote_aggregator = QuoteAggregator(
        primary=app.state.quote_provider,
        backup=EastmoneyQuoteProvider(),
    )
    app.state.kline_provider = KlineAggregator(
        primary=TencentKlineProvider(),
        backup=EastmoneyKlineProvider(),
    )
    app.state.stock_resolver = EastmoneyResolveProvider()
    app.state.fundamental_provider = EastmoneyFundamentalProvider()
    app.state.financial_details_provider = EastmoneyStatementDetailsProvider()
    app.state.segment_provider = EastmoneySegmentProvider()
    app.state.valuation_history_provider = EastmoneyValuationHistoryProvider()
    app.state.fx_provider = SinaFxProvider()
    app.state.index_provider = MarketIndexAggregator(primary=TencentIndexProvider(), backup=EastmoneyIndexProvider())
    app.state.index_valuation_provider = CsIndexValuationProvider()
    app.state.breadth_provider = MarketBreadthAggregator(primary=TencentBreadthProvider(), backup=EastmoneyBreadthProvider())
    app.state.sector_provider = MarketSectorAggregator(primary=SinaSectorProvider(), backup=EastmoneySectorProvider())
    app.state.watchlist_news_provider = WatchlistNewsProvider()
    embedder = build_embedder(settings)
    collection = resolve_collection(embedder.dim, settings.qdrant_collection)
    qdrant_client = None
    if os.getenv("AI_ENGINE_DISABLE_QDRANT", "0") != "1":
        try:
            from qdrant_client import QdrantClient

            qdrant_client = QdrantClient(host=settings.qdrant_host, port=settings.qdrant_port, timeout=1.0)
            ensure_collection(qdrant_client, collection=collection, dim=embedder.dim)
        except Exception as exc:  # vector store is optional; in-memory mirror still serves
            logger.warning("qdrant unavailable, using in-memory retrieval: %s", exc)
            qdrant_client = None

    mysql_store = None
    if os.getenv("AI_ENGINE_DISABLE_MYSQL", "0") != "1":
        try:
            conn_factory = make_mysql_connection_factory(settings)
            with conn_factory() as conn:
                conn.ping(reconnect=False)
            mysql_store = MySqlMetadataStore(conn_factory)
        except Exception as exc:
            logger.warning("mysql unavailable for RAG store, using in-memory metadata: %s", exc)
            mysql_store = None

    app.state.rag_retriever = HybridRetriever(
        qdrant_client=qdrant_client,
        collection=collection,
        embedding_dim=embedder.dim,
        embedder=embedder,
        sparse_store=mysql_store,
    )
    app.state.rag_ingestor = Ingestor(app.state.rag_retriever, metadata_store=mysql_store)
    app.state.filing_sync_service = FilingSyncService(app.state.rag_ingestor)

    from mcp.client import ControlledMcpClient, McpToolAdapter
    from mcp.server import ReadOnlyMcpServer

    app.state.mcp_server = ReadOnlyMcpServer(
        retriever=app.state.rag_retriever,
        fundamental_provider=app.state.fundamental_provider,
        quote_provider=app.state.quote_aggregator,
    )
    app.state.mcp_adapter = None
    if settings.mcp_client_url and settings.mcp_client_allowed_tools:
        mcp_adapter = McpToolAdapter(
            ControlledMcpClient(
                settings.mcp_client_url,
                token=settings.mcp_client_token,
                timeout_seconds=settings.mcp_client_timeout_seconds,
            ),
            allowed_tools=settings.mcp_client_allowed_tools,
            max_chars=settings.mcp_client_max_chars,
        )
        try:
            await mcp_adapter.refresh_tools()
            app.state.mcp_adapter = mcp_adapter
            logger.info("MCP adapter initialized with %d whitelisted tools", len(mcp_adapter.tool_specs()))
        except Exception as exc:  # external MCP is optional; startup must stay resilient
            logger.warning("MCP adapter unavailable at startup: %s", exc)

    # Interactive Ask-DYP + Kafka runners share one tiered LLMProviderChain with retry,
    # circuit breaker, fallback, and Prometheus metrics.
    from core.llm_router import ProviderMetrics, build_default_llm_chain

    llm_metrics = ProviderMetrics()
    llm_chain = build_default_llm_chain(settings, metrics=llm_metrics)
    app.state.llm_metrics = llm_metrics
    app.state.llm_chain = llm_chain

    async def ask_quote_snapshot(market: str, secid: str) -> dict[str, object]:
        result = await app.state.quote_aggregator.fetch([{"market": market, "secid": secid}])
        items = result.get("items") or []
        return items[0] if items else {}

    from agent.ask_dyp import AskDypRunner

    app.state.ask_dyp_runner = AskDypRunner(app.state.rag_retriever, llm_chain,
                                            ask_quote_snapshot,
                                            fundamental_provider=app.state.fundamental_provider,
                                            max_tokens=settings.llm_ask_max_tokens)
    app.state.kafka_worker = None
    if os.getenv("AI_ENGINE_ENABLE_KAFKA", "1") != "0":
        try:
            from agent.holding_health import HoldingHealthRunner
            from agent.research_runner import ResearchRunner
            from core.task_worker import TaskWorker
            from evidence.pipeline import EvidencePipeline
            from evidence.providers import (AnnouncementEvidenceProvider,
                                            DividendEvidenceProvider,
                                            FinancialDetailsEvidenceProvider,
                                            FundamentalEvidenceProvider,
                                            FxEvidenceProvider,
                                            QuoteEvidenceProvider,
                                            RagEvidenceProvider,
                                            SegmentBreakdownEvidenceProvider,
                                            TavilySearchProvider,
                                            ValuationHistoryEvidenceProvider)
            from evidence.tool_loop import EvidenceToolLoop
            from evidence.tools import EvidenceToolbox
            from valuation.runner import TwoStageValuationRunner

            llm_client = llm_chain
            from core.search_provider import make_search_resolver
            search_resolver = make_search_resolver(settings.tavily_api_key, settings.tavily_topic)
            tavily_provider = TavilySearchProvider(
                settings.tavily_api_key,
                topic=settings.tavily_topic,
                query_timeout_seconds=12.0,
                timeout_seconds=18.0,
                config_resolver=search_resolver,
            )
            evidence_pipeline = EvidencePipeline([
                RagEvidenceProvider(app.state.rag_retriever),
                FundamentalEvidenceProvider(app.state.fundamental_provider, limit=8),
                FinancialDetailsEvidenceProvider(app.state.financial_details_provider, limit=4),
                SegmentBreakdownEvidenceProvider(app.state.segment_provider, max_periods=3),
                QuoteEvidenceProvider(app.state.quote_aggregator),
                ValuationHistoryEvidenceProvider(app.state.valuation_history_provider, years=5),
                DividendEvidenceProvider(limit=8),
                FxEvidenceProvider(app.state.fx_provider),
                AnnouncementEvidenceProvider(),
                tavily_provider,
            ])
            # O-01：同一批 provider 同时暴露为模型可调用的工具；批次显式选择 AGENT 时才走 tool loop
            evidence_toolbox = EvidenceToolbox(
                app.state.rag_retriever,
                app.state.fundamental_provider,
                tavily_provider=tavily_provider,
                fetch_domains=settings.evidence_fetch_domains,
                fetch_max_chars=settings.evidence_fetch_max_chars,
                quote_provider=app.state.quote_aggregator,
                valuation_history_provider=app.state.valuation_history_provider,
                announcement_provider=AnnouncementEvidenceProvider(limit=10),
                dividend_provider=DividendEvidenceProvider(limit=8),
                fx_provider=app.state.fx_provider,
                financial_details_provider=app.state.financial_details_provider,
                segment_provider=app.state.segment_provider,
                mcp_adapter=app.state.mcp_adapter,
            )
            evidence_tool_loop = EvidenceToolLoop(
                evidence_toolbox,
                max_rounds=settings.evidence_tool_max_rounds,
                max_tool_calls=settings.evidence_tool_max_calls,
                token_budget=settings.evidence_tool_token_budget,
                max_tokens_per_round=settings.llm_worker_max_tokens,
                per_tool_timeout_seconds=settings.evidence_tool_per_timeout,
                overall_timeout_seconds=settings.evidence_tool_total_timeout,
            )
            valuation_runner = TwoStageValuationRunner(
                llm_client, evidence_provider=evidence_pipeline.gather,
                tool_loop=evidence_tool_loop.gather,
                engine_version=settings.engine_version,
                stage1_max_tokens=settings.llm_valuation_stage1_max_tokens,
                stage2_max_tokens=settings.llm_valuation_stage2_max_tokens,
                stage1_thinking=settings.llm_valuation_stage1_thinking)
            app.state.evidence_pipeline = evidence_pipeline
            app.state.evidence_tool_loop = evidence_tool_loop
            announcement_provider = AnnouncementEvidenceProvider()

            async def research_disclosures(market: str, secid: str) -> list[dict[str, object]]:
                outcome = await announcement_provider.gather({"market": market, "secid": secid})
                return [{"title": item.title, "url": item.url, "asOf": item.as_of}
                        for item in outcome.items[:5]]

            async def research_quote(market: str, secid: str) -> dict[str, object]:
                snap = await ask_quote_snapshot(market, secid)
                return {k: v for k, v in snap.items()
                        if k in {"last", "changePct", "currency", "asOf", "source"} and v is not None}

            research_runner = ResearchRunner(app.state.rag_retriever,
                                             engine_version=settings.engine_version,
                                             disclosure_provider=research_disclosures,
                                             quote_provider=research_quote,
                                             evidence_provider=evidence_pipeline.gather,
                                             llm=llm_client,
                                             evidence_toolbox=evidence_toolbox,
                                             report_max_tokens=settings.llm_report_max_tokens,
                                             worker_max_tokens=settings.llm_worker_max_tokens,
                                             worker_token_budget=settings.multi_agent_worker_token_budget,
                                             multi_agent_max_rounds=settings.multi_agent_max_rounds,
                                             multi_agent_max_tool_calls=settings.multi_agent_max_tool_calls,
                                             multi_agent_tool_timeout_seconds=settings.multi_agent_tool_timeout_seconds,
                                             multi_agent_timeout_seconds=settings.multi_agent_overall_timeout_seconds,
                                             filing_sync=app.state.filing_sync_service)
            holding_health_runner = HoldingHealthRunner(
                llm_client, max_tokens=settings.llm_holding_health_max_tokens)

            class _RoutingRunner:
                """Routes each dispatch message to the valuation or research runner."""

                async def run(self, task: dict, cancel_check=None) -> dict:
                    if str(task.get("batchType", "VALUATION")).upper() == "RESEARCH":
                        return await research_runner.run(task, cancel_check=cancel_check)
                    return await valuation_runner.run(task, cancel_check=cancel_check)

            runner = _RoutingRunner()

            async def cancel_check(batch_id: str) -> bool:
                if app.state.redis is None:
                    return False
                try:
                    return bool(await app.state.redis.exists(f"sb2:cancel:{batch_id}"))
                except Exception:
                    return False

            async def job_cancel_check(job_id: str) -> bool:
                if app.state.redis is None:
                    return False
                try:
                    return bool(await app.state.redis.exists(f"sb2:job:cancel:{job_id}"))
                except Exception:
                    return False

            worker = TaskWorker(
                runner,
                bootstrap_servers=settings.kafka_bootstrap,
                group_id=settings.kafka_group_id,
                dispatch_topic=settings.dispatch_topic,
                event_topic=settings.event_topic,
                dlq_topic=settings.dlq_topic,
                cancel_check=cancel_check,
                job_dispatch_topic=settings.job_dispatch_topic,
                job_event_topic=settings.job_event_topic,
                job_runner=holding_health_runner,
                job_cancel_check=job_cancel_check,
            )
            await worker.start()
            app.state.kafka_worker = worker
            logger.info("Kafka task worker started")
        except Exception as exc:  # broker may start later; HTTP API stays available
            logger.warning("Kafka worker not started: %s", exc)
    yield
    if app.state.kafka_worker is not None:
        await app.state.kafka_worker.stop()
    if app.state.redis is not None:
        await app.state.redis.aclose()


router = APIRouter(prefix="/internal/v1", dependencies=[Depends(require_internal_auth)])


@router.get("/health")
async def health() -> dict[str, object]:
    return {"status": "ok", "service": "ai-engine", "engine_version": settings.engine_version}


@router.get("/llm/status")
async def llm_status(request: Request) -> dict[str, object]:
    """Return provider routing topology, circuit states, and metrics (no API keys)."""
    chain = getattr(request.app.state, "llm_chain", None)
    if chain is None:
        return {"routes": {}, "providers": [], "metrics": {}}
    return chain.status_snapshot()


@router.post("/quotes/batch")
async def quotes_batch(payload: QuotesRequest, request: Request) -> dict[str, object]:
    """Unified batch quote contract consumed by the Java QuoteService.

    The aggregator owns the Tencent -> Eastmoney failover and never raises for
    an upstream outage: unresolved entities come back with ``last=null`` plus an
    ``error`` code so the caller can degrade instead of guessing values.
    """
    return await request.app.state.quote_aggregator.fetch(
        [{"market": item.market, "secid": item.secid} for item in payload.items]
    )


@router.post("/quotes/kline")
async def quotes_kline(payload: KlineRequest, request: Request) -> dict[str, object]:
    """Daily OHLCV series for one ``(market, secid)`` entity.

    ``range`` is limited to ``1y`` / ``3y`` / ``5y``. Invalid targets and ranges are
    caller errors (400); a series the provider cannot fill comes back with an empty
    ``points`` list plus ``error`` so Java degrades instead of inventing bars.
    """
    try:
        return await request.app.state.kline_provider.fetch(
            payload.market, payload.secid, payload.range.lower()
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/stocks/resolve")
async def stocks_resolve(payload: ResolveRequest, request: Request) -> dict[str, object]:
    """Keyword -> A-share / HK stock candidates (ETF, funds, bonds and US are dropped)."""
    query = (payload.query or "").strip()
    if not query:
        raise HTTPException(status_code=400, detail="query 不能为空")
    items = await request.app.state.stock_resolver.search(query, payload.limit)
    return {"query": query, "items": items}


@router.post("/company/fundamentals")
async def company_fundamentals(payload: FundamentalsRequest, request: Request) -> dict[str, object]:
    """Report-period key metrics for one entity (newest first).

    Missing metrics stay ``None`` and an unfillable series returns an empty ``items``
    list with ``error="fundamentals_unavailable"`` — the Java side then shows the
    snapshot as missing instead of propagating zeros.
    """
    try:
        return await request.app.state.fundamental_provider.fetch(
            payload.market, payload.secid, payload.limit
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/company/valuation-history")
async def company_valuation_history(payload: ValuationHistoryRequest, request: Request) -> dict[str, object]:
    """Daily PE/PB series (newest first). HK entities are explicitly unavailable."""
    try:
        return await request.app.state.valuation_history_provider.fetch(
            payload.market, payload.secid, payload.years
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/market/fx")
async def market_fx(payload: FxRequest, request: Request) -> dict[str, object]:
    """Spot FX rate (e.g. 1 HKD in CNY). A missing quote returns ``rate=None``."""
    try:
        return await request.app.state.fx_provider.fetch(payload.base, payload.quote)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/market/indices")
async def market_indices(payload: MarketIndicesRequest, request: Request) -> dict[str, object]:
    """Index snapshots (A-share indices plus HK / US indices).

    Codes outside the fixed whitelist are caller errors (400); an upstream
    outage comes back as ``error`` with empty items so Java can degrade.
    """
    try:
        return await request.app.state.index_provider.fetch(payload.codes or None)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/market/index-valuation")
async def market_index_valuation(payload: IndexValuationRequest, request: Request) -> dict[str, object]:
    """Daily ``peg`` / close series for one index; percentiles are computed in Java."""
    try:
        return await request.app.state.index_valuation_provider.fetch(
            payload.index_code, payload.years
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/market/breadth")
async def market_breadth(payload: MarketBreadthRequest, request: Request) -> dict[str, object]:
    """Limit-up / limit-down counts plus advance / decline counts for one trading day."""
    try:
        return await request.app.state.breadth_provider.fetch(payload.trade_date)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/market/sectors")
async def market_sectors(payload: MarketSectorsRequest, request: Request) -> dict[str, object]:
    """Industry boards: top gainers, top losers and top main-capital inflow."""
    return await request.app.state.sector_provider.fetch(payload.top)


@router.post("/research/watchlist-news")
async def research_watchlist_news(payload: WatchlistNewsRequest,
                                  request: Request) -> dict[str, object]:
    """自选公告/新闻流：只取回、分类、排序，不做摘要生成或推测。"""
    return await request.app.state.watchlist_news_provider.fetch(
        [item.model_dump() for item in payload.items], payload.perItem
    )


@router.post("/eval/run")
async def eval_run(payload: EvalRunRequest) -> dict[str, object]:
    """O-03：跑一次固定 30 股离线评测。

    使用脚本化 LLM 与内存 RAG：不调用外部模型、不消耗积分、不写自选/档位、
    不污染 Qdrant。并发运行由 harness 内部锁拒绝（409）。
    """
    from eval.run_eval import EvalBusyError, run_eval

    try:
        return await run_eval(
            persist=payload.persist,
            mode=payload.mode,
            strategy=payload.strategy,
            limit=payload.limit,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except EvalBusyError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc


def _redact_secret(text: str, secret: str) -> str:
    cleaned = str(text or "")
    if secret:
        cleaned = cleaned.replace(secret, "***")
    return cleaned[:240]


def _friendly_upstream_error(text: str) -> str:
    """把上游原始报错映射为中文人话（P1-11），不把英文 JSON 直接抛给用户。"""
    import re

    cleaned = str(text or "").strip()
    status = re.search(r"status\s+(\d{3})", cleaned, re.IGNORECASE)
    if status:
        code = status.group(1)
        if code in ("401", "403"):
            return f"API Key 无效或已过期（{code}），请重新填写密钥"
        if code == "404":
            return f"接口地址或模型名称不存在（{code}），请检查接口地址与模型名"
        if code == "429":
            return f"请求过于频繁或额度不足（{code}），请稍后重试"
        if code.startswith("5"):
            return f"服务商暂时不可用（{code}），请稍后重试"
        return f"服务商返回异常（{code}），请检查接口地址、模型与密钥"
    lowered = cleaned.lower()
    if "http error" in lowered or "connect" in lowered or "timed out" in lowered:
        return "无法访问接口地址，请检查网络或接口地址是否正确"
    if "no choices" in lowered or "not json" in lowered:
        return "服务商返回内容无法解析，请确认接口地址指向兼容 OpenAI 的服务"
    if "api key is not configured" in lowered:
        return "尚未填写 API Key"
    return cleaned or "请检查服务商、接口地址与密钥"


@router.post("/profiles/test-llm")
async def test_llm_profile(payload: TestLlmProfileRequest) -> dict[str, object]:
    import time
    from urllib.parse import urlparse
    from core.llm_client import LLMClient, LLMError

    api_base = payload.api_base.strip()
    parsed = urlparse(api_base)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise HTTPException(status_code=400, detail="api_base must be a valid http/https URL")
    try:
        api_key = security_crypto.open_secret(payload.api_key_ciphertext)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail="无法解密密钥密文") from exc

    started = time.perf_counter()
    client = LLMClient(api_base=api_base, api_key=api_key, model=payload.model_name.strip(),
                       timeout_seconds=10.0)
    try:
        response = await asyncio.wait_for(
            client.chat(
                [{"role": "user", "content": "Reply with OK"}],
                streaming=False,
                web_search=False,
                thinking=False,
                disable_thinking=True,
                max_tokens=8,
            ),
            timeout=10.0,
        )
        latency_ms = int((time.perf_counter() - started) * 1000)
        return {
            "ok": True,
            "latencyMs": latency_ms,
            "model": response.model or payload.model_name.strip(),
            "message": "连接成功",
        }
    except asyncio.TimeoutError:
        latency_ms = int((time.perf_counter() - started) * 1000)
        return {"ok": False, "latencyMs": latency_ms, "model": payload.model_name.strip(), "message": "连接超时（>10s）"}
    except (LLMError, Exception) as exc:  # noqa: BLE001
        latency_ms = int((time.perf_counter() - started) * 1000)
        redacted = _redact_secret(str(exc), api_key)
        return {
            "ok": False,
            "latencyMs": latency_ms,
            "model": payload.model_name.strip(),
            "message": _friendly_upstream_error(redacted) or type(exc).__name__,
        }


@router.post("/profiles/test-search")
async def test_search_profile(payload: TestSearchProfileRequest) -> dict[str, object]:
    import time
    from urllib.parse import urlparse
    from evidence.providers import ResolvedSearchConfig, TavilySearchProvider

    api_base = payload.api_base.strip()
    parsed = urlparse(api_base)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise HTTPException(status_code=400, detail="api_base must be a valid http/https URL")
    try:
        api_key = security_crypto.open_secret(payload.api_key_ciphertext)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail="无法解密密钥密文") from exc

    provider = TavilySearchProvider("", max_results=2, timeout_seconds=10.0)
    config = ResolvedSearchConfig(
        provider_type=payload.provider_type.strip().upper(),
        provider_name="connectivity-test",
        api_base=api_base,
        api_key=api_key,
        search_topic=(payload.search_topic or "").strip(),
        source="USER",
    )
    started = time.perf_counter()
    try:
        items, _downgraded = await asyncio.wait_for(
            provider._search_with_config("贵州茅台 财报", "A_SHARE", "1.600519", config),
            timeout=10.0,
        )
        latency_ms = int((time.perf_counter() - started) * 1000)
        return {
            "ok": True,
            "latencyMs": latency_ms,
            "hits": len(items),
            "message": f"连接成功，返回 {len(items)} 条结果",
        }
    except asyncio.TimeoutError:
        latency_ms = int((time.perf_counter() - started) * 1000)
        return {"ok": False, "latencyMs": latency_ms, "hits": 0, "message": "连接超时（>10s）"}
    except Exception as exc:  # noqa: BLE001
        latency_ms = int((time.perf_counter() - started) * 1000)
        redacted = _redact_secret(str(exc), api_key)
        return {
            "ok": False,
            "latencyMs": latency_ms,
            "hits": 0,
            "message": _friendly_upstream_error(redacted) or type(exc).__name__,
        }


@router.post("/crypto/seal-key")
async def seal_key(payload: SealKeyRequest) -> dict[str, object]:
    try:
        ciphertext = security_crypto.seal(payload.api_key)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    # never log or echo the plaintext key
    return {
        "ciphertext": ciphertext,
        "key_hint": security_crypto.key_hint(payload.api_key),
        "provider": payload.provider,
    }


@router.post("/security/prompt-injection")
async def security_prompt_injection() -> dict[str, object]:
    """O-06：固定样本的注入隔离演练，不调用模型、不读取用户数据。"""
    return run_prompt_injection_drill()


@router.post("/security/hmac-echo")
async def security_hmac_echo(request: Request) -> dict[str, object]:
    """只回显「已通过 HMAC 校验」这一事实；防重放由 require_internal_auth 负责。"""
    return {"ok": True, "traceId": getattr(request.state, "trace_id", None)}


@router.post("/rag/ingest")
async def rag_ingest(payload: RagIngestRequest, request: Request) -> dict[str, object]:
    try:
        content = base64.b64decode(payload.content_base64, validate=True)
    except Exception as exc:
        raise HTTPException(status_code=400, detail="content_base64 非法") from exc
    try:
        result = await asyncio.to_thread(
            request.app.state.rag_ingestor.ingest,
            content,
            market=payload.market,
            secid=payload.secid,
            user_id=payload.user_id,
            stock_name=payload.stock_name,
            title=payload.title,
            source_type=payload.source_type,
            fiscal_period=payload.fiscal_period,
            file_name=payload.file_name,
            source_url=payload.source_url,
            doc_uid=payload.doc_uid,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    return {
        "docUid": result.doc_uid,
        "pageCount": result.page_count,
        "chunks": result.chunk_count,
        "chunkUids": result.chunk_uids,
    }


@router.post("/research/ask/stream")
async def research_ask_stream(payload: AskStreamRequest, request: Request):
    """Token-level SSE for the Ask-DYP channel: delta / citation / done / error.

    Java charges points before forwarding this stream and only persists the assistant
    message after the ``done`` event; an ``error`` event makes the round refundable.
    """
    runner = request.app.state.ask_dyp_runner

    async def event_stream():
        try:
            async for item in runner.stream(payload.model_dump()):
                name = item.get("event", "message")
                data = json.dumps(item.get("data", {}), ensure_ascii=False, default=str)
                yield f"event: {name}\ndata: {data}\n\n"
        except Exception as exc:  # the client must always see a terminal event
            data = json.dumps({"code": "STREAM_FAILED", "message": str(exc)}, ensure_ascii=False)
            yield f"event: error\ndata: {data}\n\n"

    return StreamingResponse(event_stream(), media_type="text/event-stream")


@router.post("/rag/sync-filings")
async def rag_sync_filings(payload: RagSyncFilingsRequest, request: Request) -> dict[str, object]:
    try:
        return await request.app.state.filing_sync_service.sync(
            market=payload.market,
            secid=payload.secid,
            stock_name=payload.stock_name,
            max_docs=payload.max_docs,
            max_pages=payload.max_pages,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/rag/search")
async def rag_search(payload: RagSearchRequest, request: Request) -> dict[str, object]:
    try:
        result = request.app.state.rag_retriever.search_with_meta(
            payload.query, payload.market, payload.secid,
            top_k=payload.top_k, user_id=payload.user_id,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    return {"items": result["items"], "retrieval": result["retrieval"]}


def create_app() -> FastAPI:
    application = FastAPI(title="StockBuddy-Next AI Engine", version="2.0.0", lifespan=lifespan)

    @application.middleware("http")
    async def trace_middleware(request: Request, call_next):
        # Java 的 HMAC 调用会带 X-Trace-Id；绑定后本请求内的日志与下游调用共享同一 trace
        bind_trace(request.headers.get("X-Trace-Id"))
        return await call_next(request)

    application.include_router(router)

    @application.get("/metrics", include_in_schema=False)
    async def prometheus_metrics(request: Request) -> PlainTextResponse:
        metrics = getattr(request.app.state, "llm_metrics", None)
        body = metrics.render_prometheus() if metrics is not None else ""
        return PlainTextResponse(content=body, media_type="text/plain; version=0.0.4; charset=utf-8")

    @application.post("/mcp", include_in_schema=False)
    async def mcp_post(request: Request):
        from mcp.protocol import PARSE_ERROR, jsonrpc_error
        from mcp.server import McpAuthError, ReadOnlyMcpServer

        server = getattr(request.app.state, "mcp_server", None) or ReadOnlyMcpServer()
        try:
            server.verify_bearer(request.headers.get("Authorization"))
        except McpAuthError as exc:
            return JSONResponse(status_code=exc.status_code, content={"error": str(exc)})
        try:
            payload = await request.json()
        except Exception:
            return JSONResponse(
                status_code=400,
                content=jsonrpc_error(None, PARSE_ERROR, "invalid JSON payload"),
            )
        status_code, body, headers = await server.handle_jsonrpc(
            payload,
            session_id=request.headers.get("Mcp-Session-Id"),
        )
        if body is None:
            return Response(status_code=status_code, headers=headers)
        return JSONResponse(status_code=status_code, content=body, headers=headers)

    @application.delete("/mcp", include_in_schema=False)
    async def mcp_delete(request: Request):
        from mcp.server import McpAuthError, ReadOnlyMcpServer

        server = getattr(request.app.state, "mcp_server", None) or ReadOnlyMcpServer()
        try:
            server.verify_bearer(request.headers.get("Authorization"))
        except McpAuthError as exc:
            return JSONResponse(status_code=exc.status_code, content={"error": str(exc)})
        server.terminate_session(request.headers.get("Mcp-Session-Id"))
        return Response(status_code=204)

    @application.get("/mcp", include_in_schema=False)
    async def mcp_get(request: Request):
        from mcp.server import McpAuthError, ReadOnlyMcpServer

        server = getattr(request.app.state, "mcp_server", None) or ReadOnlyMcpServer()
        try:
            server.verify_bearer(request.headers.get("Authorization"))
        except McpAuthError as exc:
            return JSONResponse(status_code=exc.status_code, content={"error": str(exc)})
        return JSONResponse(
            status_code=405,
            headers={"Allow": "POST, DELETE"},
            content={"error": "Method Not Allowed"},
        )

    return application


app = create_app()
