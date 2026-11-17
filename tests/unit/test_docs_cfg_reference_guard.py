"""规范性文档里引用的 `CFG-n` 必须真实登记（D-A-274）。

背景：错误码侧早有 `test_error_code_docs_guard` 做**全仓反向**（规范性文档不得出现未登记码），
但 **CFG 编号侧没有任何对等判据**：

- `test_cfg_reference_guard` 只扫**源码字符串字面量**（`server/ relay/ tools/ adapters/ deploy/`），
  不看 `docs/`；
- `test_route_doc_ratelimit_guard` 只看**单接口页第 12 项**这一列；
- `test_config_docs` 校验的是 `config/` 示例文件对字典的覆盖，不校验文档里的 CFG 引用。

实测取证（先测后施工）：在 `docs/api/index.md`「统一约定速览」里插入 `CFG-77` →
`test_config_docs` / `test_cfg_reference_guard` / `test_contract_cfg_reference_guard` /
`test_docs_api` **全部 OK**。后果：文档把运维指向一个不存在的配置号，照着改必然改错变量或
改不动，且无任何门禁发现。

判据：

1. 规范性文档（`docs/**/*.md` 去掉 `EXCLUDED_PROCESS_LOGS` 四份过程日志）里出现的每个
   `CFG-n` 必须命中配置字典（幽灵编号即判红并点名文件）；
2. 扫描面非平凡 + **活体**：文档侧引用数、字典规模都必须达到实际量级，且必须含已知编号
   （防解析失效后判据恒真）；
3. 纯函数自证：幽灵编号必须判出、合法编号必须放行（不依赖改仓库文件）。

口径取舍（宁窄不宽，同 D-A-272）：只判「编号是否存在」，不判「编号与变量名是否配对」——
后者在源码侧由 `test_cfg_reference_guard` 守，文档里的中文叙述无法机械配对，宽口径会产生
大量假阳性。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DOCS_ROOT = REPO_ROOT / "docs"
CONFIG_DICT = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"

# 只追加的工程过程日志：允许出现负向探针号（同 test_error_code_docs_guard 口径，禁止为变绿扩充）
EXCLUDED_PROCESS_LOGS = {
    "01-progress.md",
    "working-notes.md",
    "decisions-auto.md",
    "worklog.md",
}

CFG_RE = re.compile(r"CFG-(\d+)")
MIN_REGISTERED = 50   # 当前 64
MIN_DOC_REFS = 20     # 文档侧引用数下限，防解析失效


def registered_cfgs() -> set[int]:
    data = json.loads(CONFIG_DICT.read_text(encoding="utf-8"))
    return {int(entry["cfg"].split("-")[1]) for entry in data["variables"]}


def normative_docs(root: Path | None = None) -> list[Path]:
    root = Path(root or DOCS_ROOT)
    return sorted(p for p in root.rglob("*.md") if p.name not in EXCLUDED_PROCESS_LOGS)


def ghost_cfgs(texts: list[tuple[str, str]], registered: set[int]) -> dict[str, set[str]]:
    """(名字, 文本) 列表 → {未登记编号: {出处名字}}。纯函数，供负向自证复用。"""
    bad: dict[str, set[str]] = {}
    for name, text in texts:
        for number in CFG_RE.findall(text):
            if int(number) not in registered:
                bad.setdefault("CFG-" + number, set()).add(name)
    return bad


class DocsCfgReferenceGuardTest(unittest.TestCase):
    def setUp(self):
        self.registered = registered_cfgs()
        self.docs = normative_docs()
        self.texts = [(str(p.relative_to(REPO_ROOT)), p.read_text(encoding="utf-8")) for p in self.docs]

    def test_docs_only_reference_registered_cfg_numbers(self):
        self.assertGreaterEqual(len(self.registered), MIN_REGISTERED,
                                "配置字典规模异常：" + str(len(self.registered)))
        ghosts = ghost_cfgs(self.texts, self.registered)
        self.assertEqual(ghosts, {},
                         "规范性文档引用未登记的 CFG 编号（运维照着改必然改错）：" + repr(ghosts))

    def test_scan_surface_is_not_trivial_and_alive(self):
        refs = {int(n) for _, text in self.texts for n in CFG_RE.findall(text)}
        self.assertGreaterEqual(len(refs), MIN_DOC_REFS,
                                "文档侧解析到的 CFG 编号过少，判据可能已失效：" + str(len(refs)))
        # 活体：CFG-11 / CFG-15 长期在册且文档必引（缺失说明解析或文档大面积损坏）
        for live in (11, 15):
            self.assertIn(live, self.registered, "活体编号已不在字典：CFG-" + str(live))
            self.assertIn(live, refs, "活体编号已不在文档引用集：CFG-" + str(live))

    def test_ghost_detection_is_self_proving(self):
        """纯函数自证：幽灵编号判出、合法放行（不依赖改仓库文件）。"""
        sample_registered = {11, 15}
        self.assertEqual(ghost_cfgs([("a.md", "CFG-11 / CFG-15")], sample_registered), {})
        self.assertEqual(ghost_cfgs([("a.md", "CFG-11 / CFG-77")], sample_registered),
                         {"CFG-77": {"a.md"}})


if __name__ == "__main__":
    unittest.main()
