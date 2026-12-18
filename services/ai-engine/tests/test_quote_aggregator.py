"""Failover chain and unified quote DTO contract (E-01)."""
from decimal import Decimal

from providers.eastmoney import EastmoneyQuoteProvider
from providers.quote_aggregator import (
    HEALTH_DEGRADED,
    HEALTH_DOWN,
    HEALTH_OK,
    SOURCE_EASTMONEY,
    SOURCE_TENCENT,
    QuoteAggregator,
)
from providers.tencent_quotes import TencentQuoteProvider


class _StubProvider:
    def __init__(self, items=None, error: Exception | None = None):
        self.items = items or []
        self.error = error
        self.calls: list[list[dict[str, str]]] = []

    async def fetch(self, items):
        self.calls.append(list(items))
        if self.error is not None:
            raise self.error
        wanted = {(i["market"], i["secid"]) for i in items}
        return [i for i in self.items if (i["market"], i["secid"]) in wanted]


def _raw(market: str, secid: str, price: str, currency: str) -> dict:
    return {
        "market": market,
        "secid": secid,
        "currency": currency,
        "name": "标的",
        "price": Decimal(price),
        "prev_close": Decimal("100.00"),
        "change": Decimal("1.00"),
        "change_pct": Decimal("0.99"),
        "pe": Decimal("10.5"),
        "pb": Decimal("1.2"),
        "market_cap": Decimal("1000000000"),
        "dividend_yield": None,
    }


A_TARGET = {"market": "A_SHARE", "secid": "1.601318"}
H_TARGET = {"market": "HK_STOCK", "secid": "116.00700"}


async def test_primary_success_is_not_backfilled_by_backup():
    primary = _StubProvider([_raw("A_SHARE", "1.601318", "55.03", "CNY")])
    backup = _StubProvider([_raw("A_SHARE", "1.601318", "99.99", "CNY")])
    aggregator = QuoteAggregator(primary=primary, backup=backup)

    result = await aggregator.fetch([A_TARGET])

    assert result["sourceHealth"] == HEALTH_OK
    item = result["items"][0]
    assert item["source"] == SOURCE_TENCENT
    assert item["last"] == "55.03"
    assert item["dividendYield"] is None
    assert backup.calls == []


async def test_backup_takes_over_only_unresolved_entities():
    primary = _StubProvider([
        _raw("A_SHARE", "1.601318", "55.03", "CNY"),
        {"market": "HK_STOCK", "secid": "116.00700", "error": "quote_not_found"},
    ])
    backup = _StubProvider([_raw("HK_STOCK", "116.00700", "339.60", "HKD")])
    aggregator = QuoteAggregator(primary=primary, backup=backup)

    result = await aggregator.fetch([A_TARGET, H_TARGET])

    assert result["sourceHealth"] == HEALTH_DEGRADED
    a_share, hk = result["items"]
    assert a_share["source"] == SOURCE_TENCENT and a_share["last"] == "55.03"
    assert hk["source"] == SOURCE_EASTMONEY and hk["last"] == "339.60"
    assert backup.calls == [[H_TARGET]]


async def test_primary_exception_degrades_to_backup_without_raising():
    primary = _StubProvider(error=RuntimeError("tencent down"))
    backup = _StubProvider([_raw("HK_STOCK", "116.00700", "339.60", "HKD")])
    aggregator = QuoteAggregator(primary=primary, backup=backup)

    result = await aggregator.fetch([H_TARGET])

    assert result["sourceHealth"] == HEALTH_DEGRADED
    assert result["items"][0]["last"] == "339.60"
    assert result["items"][0]["stale"] is False


async def test_all_sources_down_returns_nulls_never_zero():
    aggregator = QuoteAggregator(
        primary=_StubProvider(error=RuntimeError("tencent down")),
        backup=_StubProvider(error=RuntimeError("eastmoney down")),
    )

    result = await aggregator.fetch([A_TARGET, H_TARGET])

    assert result["sourceHealth"] == HEALTH_DOWN
    for item in result["items"]:
        assert item["last"] is None
        assert item["pe"] is None and item["pb"] is None
        assert item["marketCap"] is None
        assert item["source"] is None
        assert item["error"] == "quote_unavailable"


async def test_invalid_target_is_reported_not_fatal():
    aggregator = QuoteAggregator(primary=_StubProvider(), backup=_StubProvider())

    result = await aggregator.fetch([{"market": "A_SHARE", "secid": "00700"}])

    assert result["items"][0]["error"] == "invalid_target"
    assert result["items"][0]["last"] is None
    assert result["sourceHealth"] == HEALTH_DOWN


async def test_a_and_h_stay_independent_through_the_chain():
    primary = _StubProvider([
        _raw("A_SHARE", "1.601318", "55.03", "CNY"),
        _raw("HK_STOCK", "116.00700", "339.60", "HKD"),
    ])
    aggregator = QuoteAggregator(primary=primary)

    result = await aggregator.fetch([
        {"market": "HK_STOCK", "secid": "116.00700"},
        {"market": "A_SHARE", "secid": "1.601318"},
    ])

    by_key = {(i["market"], i["secid"]): i for i in result["items"]}
    assert by_key[("A_SHARE", "1.601318")]["currency"] == "CNY"
    assert by_key[("A_SHARE", "1.601318")]["last"] == "55.03"
    assert by_key[("HK_STOCK", "116.00700")]["currency"] == "HKD"
    assert by_key[("HK_STOCK", "116.00700")]["last"] == "339.60"


async def test_real_providers_switch_after_tencent_failure():
    tencent = TencentQuoteProvider()

    async def failing_get(url: str) -> str:
        raise RuntimeError("tencent unreachable")

    tencent.http_get = failing_get

    eastmoney = EastmoneyQuoteProvider()

    async def eastmoney_get(url: str) -> str:
        return ('{"data": {"diff": [{"f12": "601318", "f13": 1, "f14": "中国平安",'
                ' "f2": 55.03, "f3": 1.23, "f9": 9.8, "f23": 1.05, "f40": "-"}]}}')

    eastmoney.http_get = eastmoney_get

    aggregator = QuoteAggregator(primary=tencent, backup=eastmoney)
    result = await aggregator.fetch([A_TARGET])

    item = result["items"][0]
    assert item["source"] == SOURCE_EASTMONEY
    assert item["last"] == "55.03"
    assert item["dividendYield"] is None
    assert item["asOf"].endswith("+08:00")
