"""Guard tests for the fault-injection harness (T-P0-05, plan 10.2 layer 6)."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from harness import FaultInjector, SCENARIOS  # noqa: E402


class FaultHarnessTest(unittest.TestCase):
    def test_switch_off_is_inert_even_when_armed(self):
        injector = FaultInjector(enabled=False)
        injector._armed = "timeout"  # direct probe: even an armed injector must not fire
        step = injector.wrap(lambda: "ok")
        self.assertEqual("ok", step())
        self.assertEqual([], injector.fired)

    def test_armed_without_enabled_is_refused(self):
        injector = FaultInjector(enabled=False)
        with self.assertRaises(RuntimeError):
            injector.arm("timeout")

    def test_unregistered_scenario_is_refused(self):
        injector = FaultInjector(enabled=True)
        with self.assertRaises(KeyError):
            injector.arm("weather")

    def test_registered_scenarios_come_from_plan_taxonomy(self):
        # plan section 7 fault taxonomy: 重复、乱序、超时、重连、签名错误、
        # 离线补投、进程被杀、中继断开
        self.assertEqual(
            {"duplicate", "reorder", "timeout", "reconnect", "bad_signature",
             "offline_backlog", "process_kill", "relay_down"},
            set(SCENARIOS),
        )

    def test_duplicate_fires_twice_and_records(self):
        injector = FaultInjector(enabled=True)
        injector.arm("duplicate")
        counter = {"n": 0}

        def step():
            counter["n"] += 1
            return counter["n"]

        result = injector.wrap(step)()
        self.assertEqual([1, 2], result)
        self.assertEqual(["duplicate"], injector.fired)
        # one-shot: the next call passes through
        self.assertEqual(3, injector.wrap(step)())

    def test_timeout_replaces_the_call(self):
        injector = FaultInjector(enabled=True)
        injector.arm("timeout")
        with self.assertRaises(TimeoutError):
            injector.wrap(lambda: "never")()

    def test_reorder_marks_the_call(self):
        injector = FaultInjector(enabled=True)
        injector.arm("reorder")
        result = injector.wrap(lambda: "payload")()
        self.assertEqual(("reordered", "payload"), result)

    def test_disarm_restores_pass_through(self):
        injector = FaultInjector(enabled=True)
        injector.arm("timeout")
        injector.disarm()
        self.assertEqual("ok", injector.wrap(lambda: "ok")())


if __name__ == "__main__":
    unittest.main()
