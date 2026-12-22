"""P-01: Idempotent demo data seeder & reset utility for StockBuddy-Next.

Only touches the designated demo / admin_demo accounts; never modifies other users
or legacy databases. All seeded reports, valuations, alerts and PDFs are explicitly
labeled as example data (【示例数据】).

Usage:
    python scripts/demo_seed.py reset
    python scripts/demo_seed.py seed
"""
from __future__ import annotations

import argparse
import hashlib
import html
import json
import os
import sys
import uuid
from datetime import date, datetime, timedelta
from pathlib import Path
from typing import Any

import httpx
import pymysql

ROOT = Path(__file__).resolve().parent.parent
ENV_FILE = ROOT / "deploy" / ".env"

DEMO_WATCHLIST = [
    {
        "name": "中国平安",
        "market": "A_SHARE",
        "secid": "1.601318",
        "group": "核心蓝筹",
        "buyLevelsCount": 4,
        "sellLevelsCount": 3,
        "buy": [55.0, 50.5, 46.0, 42.0, 38.0],
        "sell": [68.0, 74.0, 82.0, None, None],
    },
    {
        "name": "贵州茅台",
        "market": "A_SHARE",
        "secid": "1.600519",
        "group": "核心蓝筹",
        "buyLevelsCount": 4,
        "sellLevelsCount": 3,
        "buy": [1450.0, 1360.0, 1280.0, 1180.0, 1080.0],
        "sell": [1780.0, 1920.0, 2100.0, None, None],
    },
    {
        "name": "招商银行",
        "market": "A_SHARE",
        "secid": "1.600036",
        "group": "核心蓝筹",
        "buyLevelsCount": 4,
        "sellLevelsCount": 3,
        "buy": [36.0, 33.5, 31.0, 28.5, 26.0],
        "sell": [44.0, 48.0, 53.0, None, None],
    },
    {
        "name": "中国平安 (HK)",
        "market": "HK_STOCK",
        "secid": "116.02318",
        "group": "港股红利",
        "buyLevelsCount": 4,
        "sellLevelsCount": 3,
        "buy": [44.0, 40.5, 37.0, 34.0, 31.0],
        "sell": [56.0, 62.0, 68.0, None, None],
    },
    {
        "name": "腾讯控股",
        "market": "HK_STOCK",
        "secid": "116.00700",
        "group": "港股红利",
        "buyLevelsCount": 4,
        "sellLevelsCount": 3,
        "buy": [380.0, 355.0, 330.0, 300.0, 275.0],
        "sell": [470.0, 510.0, 560.0, None, None],
    },
    {
        "name": "中国海洋石油",
        "market": "HK_STOCK",
        "secid": "116.00883",
        "group": "港股红利",
        "buyLevelsCount": 4,
        "sellLevelsCount": 3,
        "buy": [17.5, 16.2, 15.0, 13.8, 12.6],
        "sell": [22.0, 24.5, 27.0, None, None],
    },
]


def load_env(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.exists():
        return values
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        values[k.strip()] = v.strip()
    return values


def mysql_conn(env: dict[str, str]) -> pymysql.Connection:
    host = env.get("MYSQL_HOST") or os.getenv("MYSQL_HOST", "127.0.0.1")
    port = int(env.get("MYSQL_PORT") or os.getenv("MYSQL_PORT", "3306"))
    database = env.get("MYSQL_DATABASE") or os.getenv("MYSQL_DATABASE", "stockbuddy_v2")
    user = env.get("MYSQL_USERNAME") or os.getenv("MYSQL_USERNAME", "root")
    password = env.get("MYSQL_PASSWORD") or env.get("MYSQL_ROOT_PASSWORD") or os.getenv("MYSQL_PASSWORD", "")
    return pymysql.connect(
        host=host,
        port=port,
        user=user,
        password=password,
        database=database,
        charset="utf8mb4",
        autocommit=False,
    )


def make_minimal_pdf(lines: list[str]) -> bytes:
    """Build a valid ASCII-only single-page PDF so pypdf/pdfplumber parses cleanly."""
    commands = ["BT", "/F1 11 Tf", "50 740 Td", "16 TL"]
    for idx, line in enumerate(lines):
        safe = line.replace("\\", "\\\\").replace("(", "[").replace(")", "]")
        commands.append(f"({safe}) Tj" if idx == 0 else f"T* ({safe}) Tj")
    commands.append("ET")
    stream = "\n".join(commands).encode("latin1")
    objs = [
        b"1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n",
        b"2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n",
        b"3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
        b"/Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >> endobj\n",
        f"4 0 obj << /Length {len(stream)} >> stream\n".encode("latin1")
        + stream
        + b"\nendstream endobj\n",
        b"5 0 obj << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> endobj\n",
    ]
    buf = bytearray(b"%PDF-1.4\n")
    offs = [0]
    for obj in objs:
        offs.append(len(buf))
        buf.extend(obj)
    xref = len(buf)
    buf.extend(f"xref\n0 {len(offs)}\n0000000000 65535 f \n".encode("latin1"))
    for off in offs[1:]:
        buf.extend(f"{off:010d} 00000 n \n".encode("latin1"))
    buf.extend(f"trailer << /Size {len(offs)} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode("latin1"))
    return bytes(buf)


def reset_demo_users(conn: pymysql.Connection, usernames: tuple[str, str]) -> None:
    with conn.cursor() as cur:
        cur.execute("SELECT id, username FROM users WHERE username IN (%s, %s)", usernames)
        rows = cur.fetchall()
        if not rows:
            print("[ok] no demo users to reset")
            return
        user_ids = [int(r[0]) for r in rows]
        placeholders = ",".join(["%s"] * len(user_ids))

        # 1. Dependent child tables referencing batch_id / job_id / report_id / stock_id / doc_uid
        cur.execute(
            f"DELETE FROM ai_outbox_events WHERE aggregate_id IN ("
            f"SELECT batch_id FROM ai_batches WHERE user_id IN ({placeholders})) "
            f"OR aggregate_id IN (SELECT job_id FROM ai_jobs WHERE user_id IN ({placeholders}))",
            tuple(user_ids + user_ids),
        )
        cur.execute(
            f"DELETE FROM ai_job_steps WHERE job_id IN (SELECT job_id FROM ai_jobs WHERE user_id IN ({placeholders}))",
            tuple(user_ids),
        )
        cur.execute(
            f"DELETE FROM research_messages WHERE conversation_id IN ("
            f"SELECT id FROM research_conversations WHERE user_id IN ({placeholders}))",
            tuple(user_ids),
        )
        cur.execute(
            f"DELETE FROM research_report_revisions WHERE report_id IN ("
            f"SELECT id FROM research_reports WHERE user_id IN ({placeholders}))",
            tuple(user_ids),
        )
        cur.execute(
            f"DELETE FROM research_report_links WHERE report_id IN ("
            f"SELECT id FROM research_reports WHERE user_id IN ({placeholders}))",
            tuple(user_ids),
        )
        cur.execute(
            f"DELETE FROM stock_group_members WHERE stock_id IN (SELECT id FROM stocks WHERE user_id IN ({placeholders})) "
            f"OR group_id IN (SELECT id FROM stock_groups WHERE user_id IN ({placeholders}))",
            tuple(user_ids + user_ids),
        )
        cur.execute(
            f"DELETE FROM stock_tag_assignments WHERE stock_id IN (SELECT id FROM stocks WHERE user_id IN ({placeholders})) "
            f"OR tag_id IN (SELECT id FROM stock_tags WHERE user_id IN ({placeholders}))",
            tuple(user_ids + user_ids),
        )
        cur.execute(
            f"DELETE FROM rag_chunks_meta WHERE doc_uid IN (SELECT doc_uid FROM rag_documents WHERE user_id IN ({placeholders}))",
            tuple(user_ids),
        )

        # 2. Direct user_id-scoped tables
        for table, col in [
            ("holding_transactions", "user_id"),
            ("holdings", "user_id"),
            ("portfolio_cash_accounts", "user_id"),
            ("holding_health_reports", "user_id"),
            ("alerts", "user_id"),
            ("stock_alert_states", "user_id"),
            ("user_alert_settings", "user_id"),
            ("research_conversations", "user_id"),
            ("research_reports", "user_id"),
            ("ai_valuations", "user_id"),
            ("ai_task_items", "user_id"),
            ("ai_batches", "user_id"),
            ("ai_jobs", "user_id"),
            ("stock_groups", "user_id"),
            ("stock_tags", "user_id"),
            ("stock_price_history", "user_id"),
            ("stocks", "user_id"),
            ("user_price_level_settings", "user_id"),
            ("user_trading_space_settings", "user_id"),
            ("user_price_ladder_auto_settings", "user_id"),
            ("user_settings", "user_id"),
            ("ai_profiles", "owner_user_id"),
            ("ai_point_ledger", "user_id"),
            ("ai_point_accounts", "user_id"),
            ("rag_documents", "user_id"),
        ]:
            cur.execute(f"DELETE FROM {table} WHERE {col} IN ({placeholders})", tuple(user_ids))

        cur.execute(f"DELETE FROM users WHERE id IN ({placeholders})", tuple(user_ids))
    conn.commit()
    print(f"[ok] reset demo users: {[r[1] for r in rows]}")


def register_or_login(client: httpx.Client, base_url: str, username: str, password: str) -> tuple[int, str]:
    reg = client.post(f"{base_url}/api/v2/auth/register", json={"username": username, "password": password})
    if reg.status_code == 200:
        data = reg.json()["data"]
        return int(data["user"]["id"]), str(data["token"])
    login = client.post(f"{base_url}/api/v2/auth/login", json={"username": username, "password": password})
    if login.status_code != 200:
        raise RuntimeError(f"auth failed for {username}: {login.status_code} {login.text}")
    data = login.json()["data"]
    return int(data["user"]["id"]), str(data["token"])


def _md_html(md_text: str) -> str:
    escaped = html.escape(md_text).replace("\n", "<br/>")
    return f"<div class='demo-report'><p>{escaped}</p></div>"


def seed_synthesized_records(conn: pymysql.Connection, demo_uid: int, pingan_stock_id: int | None,
                             tencent_stock_id: int | None) -> None:
    now = datetime.now().replace(microsecond=0)
    t_quick = now - timedelta(days=2)
    t_comp = now - timedelta(hours=4)
    t_fail = now - timedelta(hours=2)
    batch_quick = f"demo-val-q-{demo_uid}"
    batch_comp = f"demo-val-c-{demo_uid}"
    batch_fail = f"demo-val-fail-{demo_uid}"
    trace_comp = f"demo-trace-c-{demo_uid}"
    trace_fail = f"demo-trace-f-{demo_uid}"

    with conn.cursor() as cur:
        # Check idempotency: skip if demo-val-c already inserted for this user
        cur.execute("SELECT COUNT(*) FROM ai_batches WHERE batch_id = %s", (batch_comp,))
        already_seeded = cur.fetchone()[0] > 0

        if not already_seeded:
            # 1) Quick valuation batch + item + valuation
            cur.execute(
                "INSERT INTO ai_batches (batch_id, user_id, batch_type, status, ai_source, total_count, "
                "success_count, failed_count, points_charged, valuation_mode, trace_id, created_at, finished_at) "
                "VALUES (%s,%s,'VALUATION','DONE','SITE',1,1,0,1,'QUICK',%s,%s,%s)",
                (batch_quick, demo_uid, f"demo-trace-q-{demo_uid}", t_quick, t_quick),
            )
            quick_scenarios = [
                {"name": "bear", "value": 45.0, "probability": 25, "rationale": "【示例数据】新业务承压保守估值"},
                {"name": "base", "value": 54.0, "probability": 50, "rationale": "【示例数据】基准折现现值"},
                {"name": "bull", "value": 66.0, "probability": 25, "rationale": "【示例数据】资产质量改善乐观情境"},
            ]
            quick_citations = {
                "items": [
                    {
                        "chunk_uid": "demo-rag-2025a-1",
                        "note": "【示例数据】2025 年报营业收入口径",
                        "source_type": "RAG",
                        "trust_level": "TRUST_INTERNAL",
                        "title": "【示例数据】中国平安 2025 年度报告摘要",
                        "url": None,
                        "as_of": "2025-12-31",
                        "cited": True,
                    }
                ],
                "report": {
                    "total": 4,
                    "candidates": 6,
                    "counts": {"RAG": 2, "FUNDAMENTALS": 1, "ANNOUNCEMENT": 1},
                    "returnedCounts": {"RAG": 2, "FUNDAMENTALS": 1, "ANNOUNCEMENT": 1},
                    "errors": [],
                    "skipped": [],
                    "degraded": False,
                    "elapsedMs": 620,
                    "providers": {
                        "rag": {"items": 2, "elapsedMs": 140},
                        "fundamentals": {"items": 1, "elapsedMs": 220},
                        "announcement": {"items": 1, "elapsedMs": 260},
                    },
                },
            }
            quick_md = (
                "## 【示例数据】中国平安 (1.601318) 快速估值\n\n"
                "- 加权现值：**CNY 54.750**（仅用于演示版本对比与成果库查看，不构成投资建议）\n"
                "- 依据引用 `[demo-rag-2025a-1]`。"
            )
            cur.execute(
                "INSERT INTO ai_valuations (user_id, batch_id, watchlist_stock_id, market, secid, stock_name, "
                "currency, engine_version, data_as_of, weighted_value, uncertainty, quality_flags, "
                "scenarios_json, citations_json, full_report_md, sanitized_html, structure_status, valuation_mode, created_at) "
                "VALUES (%s,%s,%s,'A_SHARE','1.601318','中国平安','CNY','v2.0.0',%s,54.750,'MEDIUM',%s,%s,%s,%s,%s,'OK','QUICK',%s)",
                (
                    demo_uid, batch_quick, pingan_stock_id, date(2025, 12, 31),
                    json.dumps(["EXAMPLE_SEED"], ensure_ascii=False),
                    json.dumps(quick_scenarios, ensure_ascii=False),
                    json.dumps(quick_citations, ensure_ascii=False),
                    quick_md, _md_html(quick_md), t_quick,
                ),
            )
            q_val_id = cur.lastrowid
            cur.execute(
                "INSERT INTO ai_task_items (sub_task_id, batch_id, user_id, watchlist_stock_id, stock_name, market, secid, "
                "status, singleflight_role, cache_hit, degraded, model_used, repair_attempts, prompt_tokens, "
                "completion_tokens, latency_ms, result_id, unit_points, refunded, valuation_mode, dispatched_at, finished_at, created_at) "
                "VALUES (%s,%s,%s,%s,'中国平安','A_SHARE','1.601318','SUCCEEDED','LEADER',0,0,'demo-seed',0,640,280,820,%s,1,0,'QUICK',%s,%s,%s)",
                (f"demo-st-q-{demo_uid}", batch_quick, demo_uid, pingan_stock_id, q_val_id, t_quick, t_quick, t_quick),
            )

            # 2) Comprehensive valuation batch with Tool Loop trace (for O-01 / M-04 / M-05 comparison)
            cur.execute(
                "INSERT INTO ai_batches (batch_id, user_id, batch_type, status, ai_source, total_count, "
                "success_count, failed_count, points_charged, valuation_mode, trace_id, created_at, finished_at) "
                "VALUES (%s,%s,'VALUATION','DONE','SITE',1,1,0,1,'COMPREHENSIVE',%s,%s,%s)",
                (batch_comp, demo_uid, trace_comp, t_comp, t_comp),
            )
            comp_scenarios = [
                {"name": "bear", "value": 46.9, "probability": 25, "rationale": "【示例数据】利率下行叠加投资波动"},
                {"name": "base", "value": 57.5, "probability": 50, "rationale": "【示例数据】寿险 NBVM 修复 + 综合金融协同"},
                {"name": "bull", "value": 71.1, "probability": 25, "rationale": "【示例数据】权益弹性和分红率重估"},
            ]
            # Weighted = 46.9*0.25 + 57.5*0.5 + 71.1*0.25 = 11.725 + 28.75 + 17.775 = 58.250
            comp_citations = {
                "items": [
                    {
                        "chunk_uid": "demo-fund-2026h1",
                        "note": "【示例数据】2026 中报营收 420B / 净利 48B（注意跨期变化）",
                        "source_type": "FUNDAMENTALS",
                        "trust_level": "TRUST_FILED",
                        "title": "【示例数据】财务快照 2026H1",
                        "url": None,
                        "as_of": "2026-06-30",
                        "cited": True,
                    },
                    {
                        "chunk_uid": "demo-rag-2026h1-1",
                        "note": "【示例数据】RAG 召回重排命中（年报/中报对照）",
                        "source_type": "RAG",
                        "trust_level": "TRUST_FILED",
                        "title": "【示例数据】2026 中期报告摘录",
                        "url": None,
                        "as_of": "2026-06-30",
                        "cited": True,
                    },
                ],
                "report": {
                    "total": 8,
                    "candidates": 12,
                    "counts": {"FUNDAMENTALS": 2, "RAG": 3, "ANNOUNCEMENT": 2, "EXTERNAL_WEB": 1},
                    "returnedCounts": {"FUNDAMENTALS": 2, "RAG": 3, "ANNOUNCEMENT": 2, "EXTERNAL_WEB": 1},
                    "errors": [],
                    "skipped": [],
                    "degraded": False,
                    "elapsedMs": 1840,
                    "providers": {
                        "financial_snapshot": {"items": 2, "elapsedMs": 310},
                        "rag_search": {"items": 3, "elapsedMs": 190},
                        "web_search": {"items": 1, "elapsedMs": 890},
                    },
                    "toolTrace": {
                        "mode": "AGENT",
                        "rounds": 2,
                        "roundsLimit": 3,
                        "toolCalls": 3,
                        "toolCallsLimit": 8,
                        "tokensUsed": 2480,
                        "tokenBudget": 6000,
                        "stoppedBy": "no_tool_call",
                        "steps": [
                            {"round": 1, "tool": "financial_snapshot", "query": "1.601318 财报指标", "status": "OK", "items": 2, "elapsedMs": 310},
                            {"round": 1, "tool": "rag_search", "query": "中国平安 营业收入 毛利率", "status": "OK", "items": 3, "elapsedMs": 190},
                            {"round": 2, "tool": "web_search", "query": "中国平安 分红率 行业估值", "status": "OK", "items": 1, "elapsedMs": 890},
                        ],
                    },
                },
            }
            comp_md = (
                "## 【示例数据】中国平安 (1.601318) 全面估值\n\n"
                "### 1. 研究纪要\n"
                "- 基于财务快照 `[demo-fund-2026h1]` 与内部文档 `[demo-rag-2026h1-1]` 交叉取证（示例数据）。\n"
                "### 2. 三情景汇总\n"
                "- Bear: CNY 46.90 (25%) / Base: CNY 57.50 (50%) / Bull: CNY 71.10 (25%)\n"
                "- 服务端 `BigDecimal` 复算加权现值：**CNY 58.250**（模型只输出情景，参考分档由 `ReferenceLadderEngine` 只读推导）。"
            )
            cur.execute(
                "INSERT INTO ai_valuations (user_id, batch_id, watchlist_stock_id, market, secid, stock_name, "
                "currency, engine_version, data_as_of, weighted_value, uncertainty, quality_flags, "
                "scenarios_json, citations_json, full_report_md, sanitized_html, structure_status, valuation_mode, created_at) "
                "VALUES (%s,%s,%s,'A_SHARE','1.601318','中国平安','CNY','v2.0.0',%s,58.250,'MEDIUM',%s,%s,%s,%s,%s,'OK','COMPREHENSIVE',%s)",
                (
                    demo_uid, batch_comp, pingan_stock_id, date(2026, 6, 30),
                    json.dumps(["EXAMPLE_SEED"], ensure_ascii=False),
                    json.dumps(comp_scenarios, ensure_ascii=False),
                    json.dumps(comp_citations, ensure_ascii=False),
                    comp_md, _md_html(comp_md), t_comp,
                ),
            )
            c_val_id = cur.lastrowid
            cur.execute(
                "INSERT INTO ai_task_items (sub_task_id, batch_id, user_id, watchlist_stock_id, stock_name, market, secid, "
                "status, singleflight_role, cache_hit, degraded, model_used, repair_attempts, prompt_tokens, "
                "completion_tokens, latency_ms, result_id, unit_points, refunded, valuation_mode, evidence_report_json, "
                "dispatched_at, finished_at, created_at) "
                "VALUES (%s,%s,%s,%s,'中国平安','A_SHARE','1.601318','SUCCEEDED','LEADER',0,0,'demo-seed',0,1520,960,1840,%s,1,0,'COMPREHENSIVE',%s,%s,%s,%s)",
                (
                    f"demo-st-c-{demo_uid}", batch_comp, demo_uid, pingan_stock_id, c_val_id,
                    json.dumps(comp_citations["report"], ensure_ascii=False),
                    t_comp, t_comp, t_comp,
                ),
            )

            # 3) Failed (EVIDENCE_INSUFFICIENT) batch + item + evidence attribution + refund
            cur.execute(
                "INSERT INTO ai_batches (batch_id, user_id, batch_type, status, ai_source, total_count, "
                "success_count, failed_count, points_charged, valuation_mode, trace_id, created_at, finished_at) "
                "VALUES (%s,%s,'VALUATION','ERROR','SITE',1,0,1,1,'COMPREHENSIVE',%s,%s,%s)",
                (batch_fail, demo_uid, trace_fail, t_fail, t_fail),
            )
            refusal_report = {
                "total": 0,
                "candidates": 0,
                "counts": {},
                "returnedCounts": {"RAG": 0, "FUNDAMENTALS": 0, "ANNOUNCEMENT": 0, "EXTERNAL_WEB": 0},
                "errors": ["fundamentals: 演示拒答样本未配置财报证据", "web_search: 示例模式已跳过外网"],
                "skipped": ["tavily: DEMO_REFUSAL_SAMPLE"],
                "degraded": True,
                "elapsedMs": 410,
                "providers": {
                    "rag": {"items": 0, "elapsedMs": 85},
                    "fundamentals": {"items": 0, "elapsedMs": 195, "error": "演示拒答样本未命中有据财报"},
                    "announcement": {"items": 0, "elapsedMs": 130},
                    "tavily": {"items": 0, "elapsedMs": 0, "skipped": "DEMO_REFUSAL_SAMPLE"},
                },
            }
            cur.execute(
                "INSERT INTO ai_task_items (sub_task_id, batch_id, user_id, watchlist_stock_id, stock_name, market, secid, "
                "status, singleflight_role, cache_hit, degraded, model_used, repair_attempts, prompt_tokens, "
                "completion_tokens, latency_ms, error_code, error_message, unit_points, refunded, valuation_mode, "
                "evidence_report_json, dispatched_at, finished_at, created_at) "
                "VALUES (%s,%s,%s,%s,'招商银行','A_SHARE','1.600036','FAILED','LEADER',0,0,'demo-seed',0,210,45,410,"
                "'EVIDENCE_INSUFFICIENT','【示例数据】有效证据条数为 0，按契约拒答并自动退回积分',1,1,'COMPREHENSIVE',%s,%s,%s,%s)",
                (
                    f"demo-st-fail-{demo_uid}", batch_fail, demo_uid, None,
                    json.dumps(refusal_report, ensure_ascii=False),
                    t_fail, t_fail, t_fail,
                ),
            )
            fail_item_id = cur.lastrowid
            t_grant = t_comp - timedelta(hours=2)
            t_charge = t_fail - timedelta(minutes=1)
            today_str = now.date().isoformat()
            cur.execute("SELECT balance FROM ai_point_accounts WHERE user_id = %s", (demo_uid,))
            bal_row = cur.fetchone()
            if not bal_row:
                cur.execute(
                    "INSERT INTO ai_point_accounts (user_id, balance, period_start) VALUES (%s, 200, %s)",
                    (demo_uid, today_str),
                )
                curr_bal = 200
            else:
                curr_bal = int(bal_row[0])
            cur.execute(
                "SELECT COUNT(*) FROM ai_point_ledger WHERE user_id = %s AND action = 'WEEKLY_GRANT'",
                (demo_uid,),
            )
            if int(cur.fetchone()[0] or 0) == 0:
                cur.execute(
                    "INSERT INTO ai_point_ledger (user_id, change_points, balance_after, action, ref_id, idempotency_key, detail, created_at) "
                    "VALUES (%s,200,200,'WEEKLY_GRANT',NULL,%s,'首次开通 7 天积分周期',%s)",
                    (demo_uid, f"weekly:{demo_uid}:{today_str}", t_grant),
                )
            cur.execute(
                "INSERT INTO ai_point_ledger (user_id, change_points, balance_after, action, ref_id, idempotency_key, detail, created_at) "
                "VALUES (%s,-1,%s,'BATCH_CHARGE',%s,%s,'【示例数据】招商银行 AI 估值扣费 1 积分',%s)",
                (demo_uid, max(curr_bal - 1, 0), batch_fail, f"charge:demo:refusal:{demo_uid}", t_charge),
            )
            cur.execute(
                "INSERT INTO ai_point_ledger (user_id, change_points, balance_after, action, ref_id, idempotency_key, detail, created_at) "
                "VALUES (%s,1,%s,'ITEM_REFUND',%s,%s,'【示例数据】证据不足未生成回答，已退回 1 积分',%s)",
                (demo_uid, curr_bal, str(fail_item_id), f"refund:demo:refusal:{demo_uid}", t_fail),
            )

            # 4) Two research reports: 1 immutable-revision COMPANY_DEEP + 1 TEAM_MULTI_AGENT
            deep_md_v1 = "## 观察\n【示例数据】v1 初稿：腾讯控股现金流充沛，回购支撑 ROE [demo-tx-1]。\n\n## 来源\n- [demo-tx-1] 示例研报"
            deep_md_v2 = "## 观察\n【示例数据】v2 修订：新增视频号广告与游戏递延收入追踪 [demo-tx-1]。\n\n## 指标\n- 净现金：充裕\n\n## 来源\n- [demo-tx-1] 示例研报"
            cur.execute(
                "INSERT INTO research_reports (user_id, batch_id, method_type, market, secid, question_text, "
                "tool_steps_used, citations_json, grounding_score, numeric_mismatch, report_markdown, sanitized_html, "
                "source_type, title, summary, status, deleted, created_at) "
                "VALUES (%s,NULL,'COMPANY_DEEP','HK_STOCK','116.00700','【示例】分析腾讯现金流与回购',2,%s,100.00,0,%s,%s,"
                "'DEEP_RESEARCH','【示例数据】腾讯控股深度研究（含不可变版本 v1/v2）','含两版不可变修订历史的研报示例','ACTIVE',0,%s)",
                (
                    demo_uid,
                    json.dumps([{"chunk_uid": "demo-tx-1", "title": "【示例数据】腾讯控股年报摘要"}], ensure_ascii=False),
                    deep_md_v2, _md_html(deep_md_v2), t_quick,
                ),
            )
            rep1_id = cur.lastrowid
            cur.execute(
                "INSERT INTO research_report_revisions (report_id, revision_no, content_md, content_hash, citations_json, engine_version, model_name, created_at) "
                "VALUES (%s,1,%s,%s,%s,'v2.0.0','demo-seed',%s)",
                (rep1_id, deep_md_v1, hashlib.sha256(deep_md_v1.encode("utf-8")).hexdigest(), "[]", t_quick),
            )
            cur.execute(
                "INSERT INTO research_report_revisions (report_id, revision_no, content_md, content_hash, citations_json, engine_version, model_name, created_at) "
                "VALUES (%s,2,%s,%s,%s,'v2.0.0','demo-seed',%s)",
                (rep1_id, deep_md_v2, hashlib.sha256(deep_md_v2.encode("utf-8")).hexdigest(), "[]", t_comp),
            )
            rev2_id = cur.lastrowid
            cur.execute("UPDATE research_reports SET current_revision_id = %s WHERE id = %s", (rev2_id, rep1_id))

            ma_trace = {
                "mode": "MULTI_AGENT",
                "elapsedMs": 4280,
                "ledger": {
                    "total": 4,
                    "used": 3,
                    "conflicts": [
                        {
                            "metric": "营业收入",
                            "items": [
                                {"period": "2025A", "value": "800 亿元", "chunkUid": "demo-ma-1"},
                                {"period": "2026H1", "value": "420 亿元", "chunkUid": "demo-ma-2"},
                            ],
                        }
                    ],
                },
                "arbitration": {
                    "supportedRoles": ["financial", "risk", "valuation"],
                    "droppedRoles": [],
                    "invalidCitations": 0,
                },
                "roles": [
                    {
                        "role": "financial",
                        "title": "财务 Agent",
                        "status": "OK",
                        "rounds": 2,
                        "toolCalls": 2,
                        "promptTokens": 1240,
                        "completionTokens": 420,
                        "elapsedMs": 1410,
                        "citations": ["demo-ma-1", "demo-ma-2"],
                        "fallback": False,
                        "summary": "【示例数据】对比 2025 年报与 2026 中报营收与利润，并列跨期口径。",
                        "gaps": [],
                        "steps": [
                            {"tool": "financial_snapshot", "query": "1.601318", "status": "OK", "items": 2},
                            {"tool": "rag_search", "query": "营业收入 净利润", "status": "OK", "items": 2},
                        ],
                    },
                    {
                        "role": "risk",
                        "title": "风险 Agent",
                        "status": "OK",
                        "rounds": 1,
                        "toolCalls": 2,
                        "promptTokens": 980,
                        "completionTokens": 310,
                        "elapsedMs": 1120,
                        "citations": ["demo-ma-3"],
                        "fallback": False,
                        "summary": "【示例数据】关注利率波动与权益投资公允价值变动风险。",
                        "gaps": [],
                        "steps": [
                            {"tool": "rag_search", "query": "减值 风险", "status": "OK", "items": 1},
                            {"tool": "web_search", "query": "中国平安 风险提示", "status": "OK", "items": 1},
                        ],
                    },
                    {
                        "role": "valuation",
                        "title": "估值 Agent",
                        "status": "OK",
                        "rounds": 1,
                        "toolCalls": 2,
                        "promptTokens": 1050,
                        "completionTokens": 340,
                        "elapsedMs": 1180,
                        "citations": ["demo-ma-4"],
                        "fallback": False,
                        "summary": "【示例数据】汇总历史 P/EV 与股息率区间，不输出具体买卖价。",
                        "gaps": [],
                        "steps": [
                            {"tool": "rag_search", "query": "估值 分红", "status": "OK", "items": 1},
                        ],
                    },
                    {
                        "role": "moderator",
                        "title": "仲裁 Agent",
                        "status": "OK",
                        "rounds": 1,
                        "toolCalls": 0,
                        "promptTokens": 860,
                        "completionTokens": 490,
                        "elapsedMs": 570,
                        "citations": ["demo-ma-1", "demo-ma-2", "demo-ma-3", "demo-ma-4"],
                        "fallback": False,
                        "summary": "【示例数据】所有引用校验通过，已并列跨期指标形成综合结论。",
                        "gaps": [],
                        "steps": [],
                    },
                ],
            }
            ma_md = (
                "## 观察\n【示例数据】3 个独立 Worker 并行取证 + 仲裁 Agent 合成（禁止输出买卖价）。\n\n"
                "## 指标\n- 营业收入（2025A vs 2026H1 跨期并列展示）：800 亿元 [demo-ma-1] / 420 亿元 [demo-ma-2]\n\n"
                "## 趋势\n- 风险约束与分红支撑并存 [demo-ma-3] [demo-ma-4]\n\n"
                "## 来源\n- [demo-ma-1] 2025 年报示例 / [demo-ma-2] 2026 中报示例"
            )
            cur.execute(
                "INSERT INTO research_reports (user_id, batch_id, method_type, market, secid, question_text, "
                "tool_steps_used, citations_json, agent_trace_json, grounding_score, numeric_mismatch, "
                "report_markdown, sanitized_html, source_type, title, summary, status, deleted, created_at) "
                "VALUES (%s,NULL,'TEAM_MULTI_AGENT','A_SHARE','1.601318','【示例】多 Agent 团队研究中国平安',6,%s,%s,100.00,0,%s,%s,"
                "'DEEP_RESEARCH','【示例数据】中国平安多 Agent 团队研报（3+1 协作）','演示 3 Worker 并行取证与仲裁回放','ACTIVE',0,%s)",
                (
                    demo_uid,
                    json.dumps(
                        [
                            {"chunk_uid": "demo-ma-1", "title": "【示例数据】2025 年报营收段"},
                            {"chunk_uid": "demo-ma-2", "title": "【示例数据】2026 中报营收段"},
                        ],
                        ensure_ascii=False,
                    ),
                    json.dumps(ma_trace, ensure_ascii=False),
                    ma_md, _md_html(ma_md), t_comp,
                ),
            )
            rep2_id = cur.lastrowid
            cur.execute(
                "INSERT INTO research_report_revisions (report_id, revision_no, content_md, content_hash, citations_json, engine_version, model_name, created_at) "
                "VALUES (%s,1,%s,%s,%s,'v2.0.0','demo-multi-agent',%s)",
                (rep2_id, ma_md, hashlib.sha256(ma_md.encode("utf-8")).hexdigest(), "[]", t_comp),
            )
            ma_rev = cur.lastrowid
            cur.execute("UPDATE research_reports SET current_revision_id = %s WHERE id = %s", (ma_rev, rep2_id))

            # 5) Two example alerts (static walkthrough samples; is_demo=1, archived, never unread)
            cur.execute(
                "INSERT INTO alerts (user_id, stock_id, stock_name, market, secid, category, severity, event_key, "
                "title, summary, target_url, trigger_value, current_value, is_demo, read_at, created_at) "
                "VALUES (%s,%s,'中国平安','A_SHARE','1.601318','PRICE','WARNING',%s,%s,%s,%s,55.000,54.600,1,%s,%s)",
                (
                    demo_uid, pingan_stock_id,
                    f"demo:price:{demo_uid}:1.601318",
                    "【示例数据】中国平安触发买1档位 (CNY 55.00)",
                    "静态示例记录（不代表当前实时报价）：演示价格触及买1档位后的提醒样式。",
                    f"/watchlist?stockId={pingan_stock_id or ''}",
                    t_comp, t_comp,
                ),
            )
            cur.execute(
                "INSERT INTO alerts (user_id, stock_id, stock_name, market, secid, category, severity, event_key, "
                "title, summary, target_url, trigger_value, current_value, is_demo, read_at, created_at) "
                "VALUES (%s,%s,'腾讯控股','HK_STOCK','116.00700','NEAR_PRICE','INFO',%s,%s,%s,%s,380.000,388.200,1,%s,%s)",
                (
                    demo_uid, tencent_stock_id,
                    f"demo:near:{demo_uid}:116.00700",
                    "【示例数据】腾讯控股接近买1预警 (HKD 380.00)",
                    "历史示例记录（已读）：演示接近档位预警样式，实时触发请以自选列表为准。",
                    f"/watchlist?stockId={tencent_stock_id or ''}",
                    t_fail, t_fail,
                ),
            )
    conn.commit()
    repair_demo_seed_records(conn, demo_uid)
    print("[ok] seeded synthesized valuations, refusal attribution, multi-agent report, and demo alerts (is_demo=1, archived)")


def repair_demo_seed_records(conn: pymysql.Connection, demo_uid: int) -> None:
    """Idempotently repair legacy demo seed rows without touching real user data.

    * Example alerts are flagged ``is_demo = 1`` and archived so they never occupy unread.
    * Seed ledger text drops the engineering word ``幂等``.
    * The weekly grant timestamp is placed before every later seed ledger row, and the
      demo refund is placed after the demo charge, so the timeline reads monotonically.
    """
    with conn.cursor() as cur:
        cur.execute(
            "UPDATE alerts SET is_demo = 1, read_at = COALESCE(read_at, created_at) "
            "WHERE user_id = %s AND (event_key LIKE 'demo:%%' OR title LIKE '%%示例%%')",
            (demo_uid,),
        )
        cur.execute(
            "UPDATE ai_point_ledger SET detail = %s "
            "WHERE user_id = %s AND action = 'ITEM_REFUND' AND detail LIKE '%%示例数据%%' "
            "AND detail LIKE '%%证据不足%%'",
            ("【示例数据】证据不足未生成回答，已退回 1 积分", demo_uid),
        )
        cur.execute(
            "UPDATE ai_point_ledger SET detail = REPLACE(detail, '幂等', '') "
            "WHERE user_id = %s AND detail LIKE '%%示例数据%%' AND detail LIKE '%%幂等%%'",
            (demo_uid,),
        )

        cur.execute(
            "SELECT id, created_at FROM ai_point_ledger "
            "WHERE user_id = %s AND action = 'WEEKLY_GRANT' ORDER BY id ASC LIMIT 1",
            (demo_uid,),
        )
        grant = cur.fetchone()
        if grant:
            grant_id, grant_at = int(grant[0]), grant[1]
            cur.execute(
                "SELECT MIN(created_at) FROM ai_point_ledger WHERE user_id = %s AND id <> %s "
                "AND (detail LIKE '%%示例数据%%' OR idempotency_key LIKE '%%demo%%')",
                (demo_uid, grant_id),
            )
            earliest = cur.fetchone()[0]
            if earliest is not None and grant_at is not None and grant_at >= earliest:
                cur.execute(
                    "UPDATE ai_point_ledger SET created_at = %s WHERE id = %s",
                    (earliest - timedelta(minutes=10), grant_id),
                )

        cur.execute(
            "SELECT id, created_at FROM ai_point_ledger WHERE user_id = %s AND idempotency_key = %s",
            (demo_uid, f"charge:demo:refusal:{demo_uid}"),
        )
        charge = cur.fetchone()
        if not charge:
            cur.execute(
                "SELECT id, created_at FROM ai_point_ledger WHERE user_id = %s "
                "AND action = 'BATCH_CHARGE' AND detail LIKE '%%示例数据%%' ORDER BY id ASC LIMIT 1",
                (demo_uid,),
            )
            charge = cur.fetchone()
        cur.execute(
            "SELECT id, created_at FROM ai_point_ledger WHERE user_id = %s AND idempotency_key = %s",
            (demo_uid, f"refund:demo:refusal:{demo_uid}"),
        )
        refund = cur.fetchone()
        if not refund:
            cur.execute(
                "SELECT id, created_at FROM ai_point_ledger WHERE user_id = %s "
                "AND action = 'ITEM_REFUND' AND detail LIKE '%%示例数据%%' ORDER BY id ASC LIMIT 1",
                (demo_uid,),
            )
            refund = cur.fetchone()
        if charge and refund and refund[1] is not None and charge[1] is not None and refund[1] <= charge[1]:
            cur.execute(
                "UPDATE ai_point_ledger SET created_at = %s WHERE id = %s",
                (charge[1] + timedelta(minutes=1), int(refund[0])),
            )
    conn.commit()
    print("[ok] repaired legacy demo alerts & ledger timeline idempotently")


def seed_all(base_url: str, demo_user: str, demo_pass: str, admin_user: str, admin_pass: str) -> int:
    env = load_env(ENV_FILE)
    conn = mysql_conn(env)
    try:
        with httpx.Client(timeout=20.0) as client:
            # 1. Register / login demo & admin_demo
            demo_uid, demo_token = register_or_login(client, base_url, demo_user, demo_pass)
            admin_uid, _ = register_or_login(client, base_url, admin_user, admin_pass)
            with conn.cursor() as cur:
                cur.execute("UPDATE users SET role = 'ADMIN', vip_level = 2 WHERE id = %s", (admin_uid,))
                cur.execute("UPDATE users SET vip_level = 1 WHERE id = %s", (demo_uid,))
            conn.commit()
            print(f"[ok] accounts ready: {demo_user}(id={demo_uid}, VIP1), {admin_user}(id={admin_uid}, ADMIN)")

            headers = {"Authorization": f"Bearer {demo_token}"}

            # 2. Groups + 6 A/H stocks
            existing_groups = {
                g["name"]: g["id"]
                for g in client.get(f"{base_url}/api/v2/groups", headers=headers).json()["data"]
            }
            for idx, gname in enumerate(["核心蓝筹", "港股红利"], start=1):
                if gname not in existing_groups:
                    res = client.post(f"{base_url}/api/v2/groups", headers=headers,
                                      json={"name": gname, "sortOrder": idx})
                    if res.status_code == 200:
                        existing_groups[gname] = res.json()["data"]["id"]

            existing_stocks = {
                (s["market"], s["secid"]): s["id"]
                for s in client.get(f"{base_url}/api/v2/stocks", headers=headers).json()["data"]
            }
            group_members: dict[int, list[int]] = {}
            for item in DEMO_WATCHLIST:
                key = (item["market"], item["secid"])
                sid = existing_stocks.get(key)
                if sid is None:
                    payload = {
                        "name": item["name"],
                        "market": item["market"],
                        "secid": item["secid"],
                        "buyLevelsCount": item["buyLevelsCount"],
                        "sellLevelsCount": item["sellLevelsCount"],
                        "buyPrice1": item["buy"][0],
                        "buyPrice2": item["buy"][1],
                        "buyPrice3": item["buy"][2],
                        "buyPrice4": item["buy"][3],
                        "buyPrice5": item["buy"][4],
                        "sellPrice1": item["sell"][0],
                        "sellPrice2": item["sell"][1],
                        "sellPrice3": item["sell"][2],
                        "sellPrice4": item["sell"][3],
                        "sellPrice5": item["sell"][4],
                    }
                    created = client.post(f"{base_url}/api/v2/stocks", headers=headers, json=payload)
                    if created.status_code != 200:
                        raise RuntimeError(f"seed stock {key} failed: {created.status_code} {created.text}")
                    sid = int(created.json()["data"]["id"])
                    existing_stocks[key] = sid
                gid = existing_groups.get(item["group"])
                if gid is not None:
                    group_members.setdefault(gid, []).append(sid)

            for gid, sids in group_members.items():
                client.post(f"{base_url}/api/v2/groups/{gid}/members", headers=headers, json={"stockIds": sids})
            print(f"[ok] watchlist ready: {len(existing_stocks)} A/H stocks across {len(existing_groups)} groups")

            # 3. Cash + Holdings + Ledger transactions
            client.put(f"{base_url}/api/v2/holdings/cash", headers=headers,
                       json={"currency": "CNY", "availableCash": 500000})
            client.put(f"{base_url}/api/v2/holdings/cash", headers=headers,
                       json={"currency": "HKD", "availableCash": 200000})

            existing_holdings = {
                (h["market"], h["secid"]): h["id"]
                for h in client.get(f"{base_url}/api/v2/holdings", headers=headers).json()["data"]
            }
            existing_txs = client.get(f"{base_url}/api/v2/holdings/transactions", headers=headers).json()["data"]
            if not existing_txs:
                pa_hid = existing_holdings.get(("A_SHARE", "1.601318"))
                if pa_hid is None:
                    r_h = client.post(f"{base_url}/api/v2/holdings", headers=headers, json={
                        "stockId": existing_stocks[("A_SHARE", "1.601318")],
                        "stockName": "中国平安", "market": "A_SHARE", "secid": "1.601318",
                        "currency": "CNY", "quantity": 0, "averageCost": 0, "targetWeightPct": 25.0,
                    })
                    pa_hid = r_h.json()["data"]["id"]
                tx_hid = existing_holdings.get(("HK_STOCK", "116.00700"))
                if tx_hid is None:
                    r_h2 = client.post(f"{base_url}/api/v2/holdings", headers=headers, json={
                        "stockId": existing_stocks[("HK_STOCK", "116.00700")],
                        "stockName": "腾讯控股", "market": "HK_STOCK", "secid": "116.00700",
                        "currency": "HKD", "quantity": 0, "averageCost": 0, "targetWeightPct": 20.0,
                    })
                    tx_hid = r_h2.json()["data"]["id"]

                for tx in [
                    {"holdingId": pa_hid, "stockName": "中国平安", "market": "A_SHARE", "secid": "1.601318",
                     "txType": "OPENING", "tradeDate": "2026-01-15", "quantity": 1000, "price": 48.5, "fee": 15,
                     "note": "【示例数据】期初建仓"},
                    {"holdingId": pa_hid, "stockName": "中国平安", "market": "A_SHARE", "secid": "1.601318",
                     "txType": "BUY", "tradeDate": "2026-03-20", "quantity": 500, "price": 51.2, "fee": 10,
                     "note": "【示例数据】买2加仓"},
                    {"holdingId": pa_hid, "stockName": "中国平安", "market": "A_SHARE", "secid": "1.601318",
                     "txType": "DIVIDEND", "tradeDate": "2026-07-10", "quantity": 0, "price": 0, "fee": 0,
                     "cashAmount": 2250, "note": "【示例数据】现金分红"},
                    {"holdingId": tx_hid, "stockName": "腾讯控股", "market": "HK_STOCK", "secid": "116.00700",
                     "txType": "OPENING", "tradeDate": "2026-02-01", "quantity": 200, "price": 360.0, "fee": 45,
                     "note": "【示例数据】港股期初持仓"},
                ]:
                    res_tx = client.post(f"{base_url}/api/v2/holdings/transactions", headers=headers, json=tx)
                    if res_tx.status_code != 200:
                        raise RuntimeError(f"seed tx failed: {res_tx.status_code} {res_tx.text}")
                print("[ok] portfolio cash + holdings + ledger transactions seeded")

            # 4. Upload 2 example PDFs (for O-05 RAG rerank & cross-period conflict demo)
            existing_docs = {
                d["title"]
                for d in client.get(f"{base_url}/api/v2/rag/documents", headers=headers).json()["data"]
            }
            sample_pdfs = [
                (
                    "【示例数据】中国平安 2025 年度报告节选",
                    "ANNUAL_REPORT",
                    "2025A",
                    "pingan-2025a-demo.pdf",
                    [
                        "Example Data: PingAn A-Share (1.601318) 2025 Annual Report",
                        "Operating Revenue: 800.0 CNY billion",
                        "Net Profit: 90.0 CNY billion, Gross Margin: 30.5%",
                        "Dividend payout ratio remained disciplined under capital rules.",
                    ],
                ),
                (
                    "【示例数据】中国平安 2026 中期报告节选",
                    "INTERIM_REPORT",
                    "2026H1",
                    "pingan-2026h1-demo.pdf",
                    [
                        "Example Data: PingAn A-Share (1.601318) 2026 Interim Report",
                        "Operating Revenue: 420.0 CNY billion",
                        "Net Profit: 48.0 CNY billion, Gross Margin: 31.2%",
                        "Life NBV margin expanded steadily in 2026H1.",
                    ],
                ),
            ]
            for title, source_type, fiscal, fname, pdf_lines in sample_pdfs:
                if title in existing_docs:
                    continue
                pdf_bytes = make_minimal_pdf(pdf_lines)
                res_pdf = client.post(
                    f"{base_url}/api/v2/rag/documents",
                    headers=headers,
                    data={
                        "market": "A_SHARE",
                        "secid": "1.601318",
                        "stock_name": "中国平安",
                        "title": title,
                        "source_type": source_type,
                        "fiscal_period": fiscal,
                    },
                    files={"file": (fname, pdf_bytes, "application/pdf")},
                )
                if res_pdf.status_code == 200:
                    print(f"[ok] RAG PDF uploaded: {title}")
                else:
                    print(f"[warn] RAG PDF skipped ({res_pdf.status_code}, ai-engine may not be running): {title}")

            # 5. Seed valuations, refusal attribution, multi-agent report, alerts
            seed_synthesized_records(
                conn,
                demo_uid,
                existing_stocks.get(("A_SHARE", "1.601318")),
                existing_stocks.get(("HK_STOCK", "116.00700")),
            )

            # 6. Ensure at least one Eval baseline exists
            runs = client.get(f"{base_url}/api/v2/eval/runs", headers=headers).json()["data"]
            if not runs:
                ev = client.post(f"{base_url}/api/v2/eval/run", headers=headers)
                if ev.status_code == 200:
                    print(f"[ok] initial eval baseline generated (id={ev.json()['data'].get('id')})")
                else:
                    print(f"[warn] eval baseline skipped ({ev.status_code}, ai-engine may not be running)")
    finally:
        conn.close()
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="StockBuddy-Next demo seed & reset helper")
    parser.add_argument("action", choices=["seed", "reset"])
    parser.add_argument("--base-url", default="http://127.0.0.1:8081")
    parser.add_argument("--demo-user", default="demo")
    parser.add_argument("--demo-pass", default="Demo-2026")
    parser.add_argument("--admin-user", default="admin_demo")
    parser.add_argument("--admin-pass", default="Admin-2026")
    args = parser.parse_args()

    if args.action == "reset":
        conn = mysql_conn(load_env(ENV_FILE))
        try:
            reset_demo_users(conn, (args.demo_user, args.admin_user))
        finally:
            conn.close()
        return 0

    return seed_all(args.base_url.rstrip("/"), args.demo_user, args.demo_pass,
                    args.admin_user, args.admin_pass)


if __name__ == "__main__":
    sys.exit(main())
