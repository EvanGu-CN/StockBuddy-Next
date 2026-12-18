"""The bounded workspace must enforce the five-tool whitelist plus step/deadline budgets."""
import pytest

from agent.bounded_workspace import (
    BoundedWorkspace,
    DeadlineExceeded,
    StepBudgetExceeded,
    ToolNotAllowed,
    decimal_calculate,
)


def _tools():
    return {
        "research_plan": lambda **_: ["plan"],
        "rag_search": lambda **_: [],
        "fetch_disclosures": lambda **_: [],
        "read_quote_snapshot": lambda **_: {},
        "decimal_calculate": lambda expression: decimal_calculate(expression),
    }


@pytest.mark.asyncio
async def test_non_whitelisted_tool_is_blocked():
    workspace = BoundedWorkspace(tools={**_tools(), **{}}, max_tool_steps=8)

    with pytest.raises(ToolNotAllowed):
        await workspace.call("shell_exec", command="rm -rf /")
    assert workspace.steps_used == 0


def test_unregistered_or_unknown_tool_registration_is_rejected():
    with pytest.raises(ValueError):
        BoundedWorkspace(tools={"web_browse": lambda **_: None})


@pytest.mark.asyncio
async def test_step_budget_truncates_after_max_tool_steps():
    workspace = BoundedWorkspace(tools=_tools(), max_tool_steps=2)

    await workspace.call("research_plan", question="q", method_type="ASK_DYP")
    await workspace.call("read_quote_snapshot", market="A_SHARE", secid="1.600519")

    with pytest.raises(StepBudgetExceeded):
        await workspace.call("fetch_disclosures", market="A_SHARE", secid="1.600519")
    assert workspace.steps_used == 2
    assert workspace.remaining_steps == 0


@pytest.mark.asyncio
async def test_deadline_is_enforced_before_tool_execution():
    workspace = BoundedWorkspace(tools=_tools(), max_tool_steps=8,
                                 deadline_epoch_ms=1000, clock=lambda: 1000)

    with pytest.raises(DeadlineExceeded):
        await workspace.call("research_plan", question="q", method_type="COMPANY_DEEP")
    assert workspace.steps_used == 0


@pytest.mark.asyncio
async def test_failed_tool_call_is_recorded():
    async def broken(**_):
        raise RuntimeError("provider down")

    workspace = BoundedWorkspace(tools={**_tools(), "rag_search": broken}, max_tool_steps=3)

    with pytest.raises(RuntimeError):
        await workspace.call("rag_search", query="q", market="A_SHARE", secid="1.600519")
    assert workspace.calls[-1].ok is False


def test_decimal_calculate_never_uses_float():
    assert decimal_calculate("1000*25/100") == "250"
    assert decimal_calculate("(1000/4)+5") == "255"
    with pytest.raises(ValueError):
        decimal_calculate("0.1 + 0.2")
    with pytest.raises(ValueError):
        decimal_calculate("__import__('os').system('echo hi')")
    with pytest.raises(ValueError):
        decimal_calculate("1/0")
