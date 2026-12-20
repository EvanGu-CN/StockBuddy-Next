from decimal import Decimal

from providers.tencent_quotes import (
    TencentQuoteProvider,
    parse_quote_line,
    parse_response,
    quote_cache_key,
    to_tencent_symbol,
)


def _line(symbol: str, name: str, price: str, pe: str, pb: str, market_cap: str,
          change: str, change_pct: str) -> str:
    fields = [""] * 50
    fields[1] = name
    fields[2] = symbol
    fields[3] = price
    fields[4] = "100.00"
    fields[5] = "101.00"
    fields[30] = "20261203150000"
    fields[31] = change
    fields[32] = change_pct
    fields[33] = "110.00"
    fields[34] = "99.00"
    fields[38] = "2.23"
    fields[39] = pe
    fields[43] = "2.44"
    fields[44] = "572.22"
    fields[45] = market_cap
    fields[46] = pb
    return f'v_{symbol}="' + "~".join(fields) + '";'


def test_symbol_mapping_separates_a_and_hk():
    assert to_tencent_symbol("A_SHARE", "1.600519") == "sh600519"
    assert to_tencent_symbol("A_SHARE", "0.000001") == "sz000001"
    assert to_tencent_symbol("HK_STOCK", "116.00700") == "hk00700"
    assert quote_cache_key("A_SHARE", "1.600519") != quote_cache_key("HK_STOCK", "116.00700")


def test_parse_quote_line_extracts_core_fields():
    parsed = parse_quote_line(_line("sh600519", "贵州茅台", "1700.00", "20.5", "8.1", "21000", "10.0", "0.6"))
    assert parsed is not None
    assert parsed["name"] == "贵州茅台"
    assert parsed["price"] == Decimal("1700.00")
    assert parsed["pe"] == Decimal("20.5")
    assert parsed["pb"] == Decimal("8.1")
    assert parsed["change_pct"] == Decimal("0.6")
    assert parsed["prev_close"] == Decimal("100.00")


def test_market_cap_is_normalised_to_yuan_and_dividend_yield_is_absent():
    parsed = parse_quote_line(_line("sh600519", "贵州茅台", "1700.00", "20.5", "8.1", "21000", "10", "0.6"))
    assert parsed is not None
    # tencent reports 亿; the unified DTO is in units of the listing currency
    assert parsed["market_cap"] == Decimal("21000") * Decimal("100000000")
    assert parsed["float_market_cap"] == Decimal("572.22") * Decimal("100000000")
    # the snapshot endpoint has no dividend yield: null, never zero
    assert parsed["dividend_yield"] is None


def test_missing_numeric_fields_are_none_not_zero():
    line = _line("sh600519", "贵州茅台", "1700.00", "-", "-", "-", "", "")
    parsed = parse_quote_line(line)
    assert parsed is not None
    assert parsed["pe"] is None
    assert parsed["pb"] is None
    assert parsed["market_cap"] is None
    assert parsed["change_pct"] is None


def test_parse_response_handles_multiple_lines():
    text = _line("sh600519", "贵州茅台", "1700.00", "20.5", "8.1", "21000", "10", "0.6") + "\n" + \
           _line("hk00700", "腾讯控股", "400.00", "15.2", "3.4", "38000", "-2", "-0.5")
    parsed = parse_response(text)
    assert set(parsed) == {"sh600519", "hk00700"}


async def test_fetch_keeps_a_share_and_hk_entities_independent():
    text = _line("sh600519", "贵州茅台", "1700.00", "20.5", "8.1", "21000", "10", "0.6") + "\n" + \
           _line("hk00700", "腾讯控股", "400.00", "15.2", "3.4", "38000", "-2", "-0.5")
    provider = TencentQuoteProvider()

    async def fake_get(url: str) -> str:
        assert "sh600519" in url and "hk00700" in url
        return text

    provider.http_get = fake_get
    items = await provider.fetch([
        {"market": "A_SHARE", "secid": "1.600519"},
        {"market": "HK_STOCK", "secid": "116.00700"},
    ])

    assert len(items) == 2
    a_share, hk = items
    assert a_share["market"] == "A_SHARE" and a_share["currency"] == "CNY"
    assert a_share["price"] == Decimal("1700.00")
    assert hk["market"] == "HK_STOCK" and hk["currency"] == "HKD"
    assert hk["price"] == Decimal("400.00")


def test_parse_quote_line_extracts_dividend_yield_for_a_and_hk():
    a_fields = [""] * 70
    a_fields[1] = "中国平安"
    a_fields[3] = "53.69"
    a_fields[64] = "5.08"
    a_parsed = parse_quote_line('v_sh601318="' + "~".join(a_fields) + '";')
    assert a_parsed is not None
    assert a_parsed["dividend_yield"] == Decimal("5.08")

    hk_fields = [""] * 60
    hk_fields[1] = "中国平安"
    hk_fields[3] = "50.00"
    hk_fields[47] = "6.34"
    hk_parsed = parse_quote_line('v_hk02318="' + "~".join(hk_fields) + '";')
    assert hk_parsed is not None
    assert hk_parsed["dividend_yield"] == Decimal("6.34")
