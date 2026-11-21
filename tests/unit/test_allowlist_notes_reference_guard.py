"""`contracts/routes.allowlist.yaml` 的 `notes` 列不得引用未登记的对象编号（D-A-345）。

背景：该文件表头对 `notes` 的描述只有一句「一句话说明（可省略）」，它是整张路由白名单里
**唯一没有校验的自由文本列**。其余列都已有守卫：

- `surface`：D-A-288 `test_allowlist_surface_guard`（取值 + 与前缀一致）；
- `fg` / `ct`：`test_allowlist_fg_ct_range_guard`（范围）；
- `cli`：CK-10 `check_cli_wiring`（与命令注册表双向核对）。

但 `notes` 里可以随手写 `AC-99` / `FG-22` / `CT-30` 这类不存在的编号，而**没有任何一层会拒绝**。
审计与验收时这些编号会被当成真实依据去反查，结果查无此项，排障方向被带偏——
与 D-A-275 / 288 / 344 同族：文档写出了一个不存在的对象。

判据：

1. `notes` 中出现的每个 `AC-xx` / `FG-xx` / `CT-xx` 编号，必须属于既有登记集合：
   - `AC-xx`：`docs/acceptance-report.md` 中实际出现的编号（验收条目是 AC 的唯一落点）；
   - `FG-xx`：`FG-01`—`FG-21`（allowlist 表头声明的功能编号范围）；
   - `CT-xx`：`CT-01`—`CT-21`（allowlist 表头声明的契约测试编号范围）。
   越界编号逐条点名「METHOD path / 写了什么」。
2. 扫描面非平凡 + **活体**：带 `notes` 的路由数、被引用的编号总数与唯一编号数都必须达到
   实际量级——防正则失效后判据恒真。
3. 纯函数负向自证：合法编号放行、越界 AC / FG / CT 判红并点名、空引用集不误报。

口径取舍（宁窄不宽，同 D-A-272 … 344）：

- **只判编号是否存在，不判引用语义是否正确**：notes 是人工说明，机械比对「这句话是否
  真的对应 AC-27」会产生大量假阳性，语义一致性留给人工审查；
- **不扫 `Hnn` 假设编号**：`notes` 中大量 `H` 前缀 token 是英文/缩写的自然出现
  （实测含 `H13` 等），无法可靠切词，强行判红只会制造噪声；
- 编号只认两位数字形态（`AC-01`），不把 `AC-1`、`AC001` 当同一对象——登记口径本身就是两位，
  放宽会掩盖登记漂移。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
ACCEPTANCE_REPORT = REPO_ROOT / "docs" / "acceptance-report.md"

FG_RANGE = {f"FG-{n:02d}" for n in range(1, 22)}   # 表头：FG-01—FG-21
CT_RANGE = {f"CT-{n:02d}" for n in range(1, 22)}   # 表头：CT-01—CT-21

REFERENCE = re.compile(r"(?<![A-Za-z0-9])(AC|FG|CT)-(\d{2})(?![0-9])")

MIN_ROUTES_WITH_NOTES = 100
MIN_TOTAL_REFS = 30
MIN_UNIQUE_REFS = 15


def load_routes(path: Path = ALLOWLIST) -> list[dict]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    return list(data.get("routes") or [])


def acceptance_ids(path: Path = ACCEPTANCE_REPORT) -> set[str]:
    return {f"AC-{n}" for n in re.findall(r"AC-(\d{2})", path.read_text(encoding="utf-8"))}


def notes_references(notes: str) -> list[str]:
    return [f"{kind}-{number}" for kind, number in REFERENCE.findall(notes)]


def reference_problems(routes: list[dict], known_ac: set[str]) -> list[str]:
    """notes 中引用的编号是否都在既有登记集合内；纯函数便于自证。"""
    allowed = known_ac | FG_RANGE | CT_RANGE
    problems: list[str] = []
    for route in routes:
        notes = str(route.get("notes") or "")
        where = f"{str(route.get('method', '?')).upper()} {route.get('path', '')}"
        for reference in notes_references(notes):
            if reference not in allowed:
                problems.append(f"{where} 的 `notes` 引用了未登记的编号 `{reference}`")
    return problems


class AllowlistNotesReferenceGuardTest(unittest.TestCase):
    def setUp(self):
        self.routes = load_routes()
        self.known_ac = acceptance_ids()

    def test_notes_references_are_registered(self):
        self.assertGreaterEqual(len(self.known_ac), 30,
                                f"验收报告里只读到 {len(self.known_ac)} 个 AC 编号，疑似解析失效")
        problems = reference_problems(self.routes, self.known_ac)
        self.assertEqual(
            problems, [],
            "routes.allowlist.yaml 的 `notes` 引用了不存在的 AC / FG / CT 编号，"
            "审计会按这些编号反查却查无此项",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        with_notes = [r for r in self.routes if str(r.get("notes") or "").strip()]
        self.assertGreaterEqual(
            len(with_notes), MIN_ROUTES_WITH_NOTES,
            f"只有 {len(with_notes)} 条路由带 notes，扫描面过窄，判据可能已失效",
        )
        references = [ref for route in with_notes for ref in notes_references(str(route["notes"]))]
        self.assertGreaterEqual(
            len(references), MIN_TOTAL_REFS,
            f"notes 里只解析到 {len(references)} 个编号引用，正则可能失效",
        )
        unique = set(references)
        self.assertGreaterEqual(
            len(unique), MIN_UNIQUE_REFS,
            f"notes 里只解析到 {len(unique)} 个唯一编号，覆盖过窄，判据可能空转",
        )
        # 三族必须都真实出现，防止某一族的正则分支失效而判据仍绿
        kinds = {ref.split("-")[0] for ref in unique}
        self.assertEqual(kinds, {"AC", "FG", "CT"}, f"编号族覆盖不全：{sorted(kinds)}")

    def test_pure_function_negative_selfcheck(self):
        def route(notes: str) -> dict:
            return {"method": "GET", "path": "/api/app/v1/probe", "notes": notes}

        known_ac = {"AC-01", "AC-27"}
        ok = [route("见 AC-01 / AC-27 / FG-03 / CT-05")]
        self.assertEqual(reference_problems(ok, known_ac), [])

        for bad in ("AC-99", "FG-22", "CT-30"):
            problems = reference_problems([route(f"依据 {bad}")], known_ac)
            self.assertEqual(len(problems), 1, f"{bad} 未被判红")
            self.assertIn(bad, problems[0])

        # 空 notes / 无编号不误报
        self.assertEqual(reference_problems([route(""), route("无编号说明")], known_ac), [])
        # AC 集合读空时任何 AC 引用都判红（防「集合读空 → 恒真」）
        self.assertEqual(len(reference_problems([route("AC-01")], set())), 1)


if __name__ == "__main__":
    unittest.main()
