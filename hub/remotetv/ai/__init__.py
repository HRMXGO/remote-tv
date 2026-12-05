"""AI layer (lane: ai): Tier 2 planner, providers, validator, risk policy, evals.

    from remotetv.ai import build_planner, PlanningError
    planner = build_planner(config["ai"])          # implements interfaces.Planner
    calls = await planner.plan(text, state, apps)  # may raise PlanningError
"""
from .config import build_planner, build_provider, build_waker
from .planner import FAIL_MESSAGE, LLMPlanner, PlanningError, PlanResult
from .validate import PathInfo, PlanContext, ValidationError, validate_plan
from .wake import AIWaker

__all__ = ["AIWaker", "FAIL_MESSAGE", "LLMPlanner", "PathInfo", "PlanContext", "PlanResult", "PlanningError",
           "ValidationError", "build_planner", "build_provider", "build_waker", "validate_plan"]
