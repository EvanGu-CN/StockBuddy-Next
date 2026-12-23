"""HKEX (披露易) filing adapter for HK disclosures.

HKEX does not publish a stable public REST contract; this adapter performs a
best-effort search and degrades to an empty list rather than failing the batch.
A-share and HK filings stay strictly separated by market.
"""
from __future__ import annotations

import json
import logging
from typing import Any

import httpx

logger = logging.getLogger(__name__)

HKEX_BASE_URL = "https://www1.hkexnews.hk"
HKEX_SEARCH_URL = f"{HKEX_BASE_URL}/search/titleSearchServlet.do"
_HEADERS = {
    "User-Agent": "Mozilla/5.0 StockBuddy-Next",
    "Referer": "https://www1.hkexnews.hk/",
}


class HkexFilings:
    def __init__(self, timeout_seconds: float = 10.0) -> None:
        self._timeout = timeout_seconds

    @staticmethod
    def to_hkex_code(secid: str) -> str:
        try:
            exchange, code = secid.split(".", 1)
        except ValueError as exc:
            raise ValueError(f"invalid HK secid: {secid}") from exc
        if exchange != "116":
            raise ValueError(f"HK secid must start with 116., got {secid}")
        return code

    async def fetch(self, secid: str, limit: int = 20) -> list[dict[str, Any]]:
        code = self.to_hkex_code(secid)
        params = {
            "sortDir": "0",
            "sortByOptions": "DateTime",
            "category": "0",
            "market": "SEHK",
            "stockId": "-1",
            "documentType": "-1",
            "fromDate": "",
            "toDate": "",
            "title": code,
            "searchType": "1",
            "t1code": "40000",
            "t2Gcode": "-2",
            "t2code": "40100",
            "rowRange": str(limit),
            "lang": "EN",
        }
        try:
            async with httpx.AsyncClient(timeout=self._timeout) as client:
                response = await client.get(HKEX_SEARCH_URL, params=params, headers=_HEADERS)
                response.raise_for_status()
                payload = response.json()
        except Exception as exc:
            logger.warning("hkex fetch failed for %s: %s", secid, exc)
            return []
        return self.parse(payload, secid)

    @staticmethod
    def parse(payload: Any, secid: str) -> list[dict[str, Any]]:
        if isinstance(payload, str):
            try:
                payload = json.loads(payload)
            except json.JSONDecodeError:
                return []
        if not isinstance(payload, dict):
            return []
        items = payload.get("result") or payload.get("data") or []
        if isinstance(items, str):
            try:
                items = json.loads(items)
            except json.JSONDecodeError:
                return []
        if not isinstance(items, list):
            return []
        results: list[dict[str, Any]] = []
        for item in items:
            if not isinstance(item, dict):
                continue
            file_link = str(item.get("fileLink") or item.get("FILE_LINK") or "").strip()
            if file_link.startswith("/"):
                file_link = f"{HKEX_BASE_URL}{file_link}"
            results.append({
                "market": "HK_STOCK",
                "secid": secid,
                "title": item.get("title") or item.get("TITLE") or "",
                "url": file_link,
                "published_at": item.get("dateTime") or item.get("DATE_TIME"),
                "source_type": "ANNUAL_REPORT",
            })
        return results
