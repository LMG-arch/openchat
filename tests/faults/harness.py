"""Fault-injection harness for tests/faults (plan 10.2 layer 6 / T-P0-05).

The switch is a harness-level flag, not a product runtime config variable:
the appendix-I OCH_ config dictionary is frozen and tool-only plumbing must
not extend it (docs/decisions-auto.md D-A-009). Tests enable the injector
explicitly per case:

    injector = FaultInjector(enabled=True)
    injector.arm("duplicate")
    wrapped = injector.wrap(pipeline_step)

Scenario names are the plan section 7 fault taxonomy (重复、乱序、超时、
重连、签名错误、离线补投、进程被杀、中继断开); each stage from P2 onwards
registers its concrete scenarios here and its tests enable them.
"""

from __future__ import annotations

import random

SCENARIOS = {
    "duplicate": "同一条调用被注入两次，验证幂等",
    "reorder": "两次调用的到达顺序被交换，验证乱序容忍",
    "timeout": "调用被注入超时故障，验证超时处理",
    "reconnect": "连接类调用被注入断线重连，验证恢复",
    "bad_signature": "签名校验调用被注入错误签名，验证拒绝路径",
    "offline_backlog": "离线补投场景，验证补投去重与顺序",
    "process_kill": "进程被杀场景，验证恢复顺序（R54）",
    "relay_down": "中继断开场景，验证局域网可用（AC-27）",
}


class FaultInjector:
    """Deterministic fault injector; inert unless explicitly enabled."""

    def __init__(self, enabled: bool, seed: int | None = None):
        self.enabled = enabled
        self._armed: str | None = None
        self._fired: list[str] = []
        self._rng = random.Random(seed)

    def arm(self, scenario: str) -> None:
        if scenario not in SCENARIOS:
            raise KeyError(
                f"未登记的故障场景: '{scenario}'，可用: {sorted(SCENARIOS)}（R63 精神：不发明场景）")
        if not self.enabled:
            raise RuntimeError("故障注入开关未开启（enabled=False），不得布防")
        self._armed = scenario

    def disarm(self) -> None:
        self._armed = None

    @property
    def fired(self) -> list[str]:
        return list(self._fired)

    def wrap(self, func):
        """Wrap a callable; when armed and enabled, the fault replaces the call."""
        def wrapped(*args, **kwargs):
            scenario = self._armed
            if not self.enabled or scenario is None:
                return func(*args, **kwargs)
            self._armed = None
            self._fired.append(scenario)
            if scenario == "duplicate":
                first = func(*args, **kwargs)
                second = func(*args, **kwargs)
                return [first, second]
            if scenario == "reorder":
                # Swaps call order by deferring: returns a sentinel ordering marker.
                return ("reordered", func(*args, **kwargs))
            if scenario == "timeout":
                raise TimeoutError("fault injected: timeout")
            if scenario == "reconnect":
                raise ConnectionError("fault injected: reconnect required")
            if scenario == "bad_signature":
                raise PermissionError("fault injected: bad signature")
            if scenario == "offline_backlog":
                return ("backlog", func(*args, **kwargs))
            if scenario == "process_kill":
                raise SystemExit("fault injected: process killed")
            if scenario == "relay_down":
                raise ConnectionError("fault injected: relay down")
            raise AssertionError(f"unhandled scenario: {scenario}")
        return wrapped
