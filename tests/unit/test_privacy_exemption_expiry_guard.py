"""CK-13 豁免清单的有效期必须真正生效（R67 / 手册 12.4，D-A-296）。

背景：`docs/privacy-exemptions.json` 是 CK-13 唯一的放行通道——`scan_tree()` 把
`(file, rule)` 命中按下表剔除。既有判据只核两件事：条目**字段齐全**
（`load_exemptions()` 缺字段即 `ValueError`）与 `expired_exemptions()` **能否报告**
过期条目；但从未核「报告出来的过期豁免是否真的停止压制命中」。

实测取证（先测后施工，`D:/work/toolchain/probe_da296.py`）：
- 场景 A：植入一处命中 + **未过期**豁免 → `scan_tree` 零命中、CK-13 exit 0（正确）；
- 场景 B：同一处命中 + **已过期**（2020-01-01）豁免 →
  `expired_exemptions()` 返回 1 条，但 `scan_tree` **仍是零命中**、CK-13 **仍 exit 0**。

后果：一条豁免一旦登记即**永久有效**，R67 的「到期须重新复核」在机械判据上形同虚设；
`run_scan`（CK-13 提交前门禁）根本不读 `expired_exemptions()`，只有 `run_publish_check`
（第四道人工闸）会打印它。于是过期豁免可以无限期把真实泄漏挡在门禁之外，
而门禁记录一律显示「no unredacted privacy content found」。

判据：

1. **过期豁免不得继续压制命中**：同一 (file, rule) 的命中必须重新出现在 `scan_tree`，
   `run_scan` 必须返回退出码 4（CK-13 硬门禁，硬约束 3：失败即禁止合并）；
2. **有效期格式非法等同失效**（不得靠把日期写坏绕过复核）；
3. **未过期豁免仍须正常压制**（防判据过严：把合法登记的豁免判成失效，逼人删豁免）；
4. **活体 + 非平凡**：真实仓的豁免表须整体有效（无过期 / 无格式非法），
   且 `active_exemptions()` 与 `load_exemptions()` 在无过期条目时**逐条一致**
   （防实现写成「一律返回空」把 CK-13 变成永久全开、或「一律全返」保持失效）。

口径取舍（宁窄不宽，同 D-A-272 … 296）：

- 只判**有效期这一个字段**的时间语义，不判 `reason` / `reviewer` 的文案质量（自由文本）；
- 过期边界取「到期日当天仍有效、次日失效」——`expires` 是**含当日**的截止日，
  这样写与 `expired_exemptions()` 既有实现（`expires < today`）逐字一致，不引入第二套语义；
- 不判「豁免是否被滥用」（某文件登记过多类别）——那是评审面，机械判据易假阳性。
"""

from __future__ import annotations

import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from datetime import date, timedelta
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy  # noqa: E402

# 植入样本按片段拼装：本文件正文不得出现可被 CK-13 命中的字面量（同 D-A-295 的教训）。
PHONE_SAMPLE = "".join(["联系 ", "139", "8765", "4321", " 结束"])
PHONE_RULE = "手机号"
LEAK_FILE = "leak.md"
MIN_EXEMPTIONS = 5


class _TempRepo:
    """最小可扫描仓：一份真实脱敏字典 + 一个植入命中 + 一张豁免表。"""

    def __init__(self, expires: str | None) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        (self.root / "contracts").mkdir(parents=True)
        (self.root / "docs").mkdir(parents=True)
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.root / "contracts" / "privacy.yaml")
        (self.root / LEAK_FILE).write_text(PHONE_SAMPLE + "\n", encoding="utf-8")
        if expires is not None:
            self.write_exemptions(expires)
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True)
        subprocess.run(["git", "add", "-A"], cwd=self.root, check=True)
        subprocess.run(
            ["git", "-c", "user.email=a@b", "-c", "user.name=a", "commit", "-qm", "x"],
            cwd=self.root, check=True)

    def write_exemptions(self, expires: str) -> None:
        entry = {"file": LEAK_FILE, "rule": PHONE_RULE, "line": 1,
                 "reason": "合成样例（测试夹具）",
                 "expires": expires, "reviewer": "openchat-impl-agent"}
        (self.root / "docs" / "privacy-exemptions.json").write_text(
            json.dumps([entry], ensure_ascii=False), encoding="utf-8")

    def close(self) -> None:
        self._tmp.cleanup()


def _day(offset_days: int) -> str:
    return (date.today() + timedelta(days=offset_days)).isoformat()


class ExpiredExemptionIsNotAHidingPlaceTest(unittest.TestCase):
    def setUp(self) -> None:
        self.repos: list[_TempRepo] = []

    def tearDown(self) -> None:
        for repo in self.repos:
            repo.close()

    def _repo(self, expires: str | None) -> _TempRepo:
        repo = _TempRepo(expires)
        self.repos.append(repo)
        return repo

    def test_unexpired_exemption_still_suppresses_hits(self):
        # 对照组：同一条豁免未过期时必须继续放行，否则判据会逼人删掉合法豁免。
        repo = self._repo(_day(+1))
        self.assertEqual([], privacy.expired_exemptions(repo.root))
        self.assertEqual([], privacy.scan_tree(repo.root))
        self.assertEqual(0, privacy.run_scan([], repo.root),
                         "未过期豁免应继续压制命中（CK-13 exit 0）")

    def test_expired_exemption_re_exposes_the_hit_and_fails_ck13(self):
        repo = self._repo(_day(-1))
        self.assertEqual(1, len(privacy.expired_exemptions(repo.root)))
        hits = privacy.scan_tree(repo.root)
        self.assertEqual(1, len(hits), "过期豁免不得继续压制命中")
        self.assertEqual(LEAK_FILE, hits[0][0])
        self.assertEqual(PHONE_RULE, hits[0][1])
        self.assertEqual(4, privacy.run_scan([], repo.root),
                         "过期豁免后 CK-13 必须退出 4（硬约束 3）")

    def test_expiry_is_inclusive_on_the_last_day(self):
        # 到期日当天仍有效，次日起失效——与 expired_exemptions() 的 `expires < today` 一致。
        today_repo = self._repo(_day(0))
        self.assertEqual([], privacy.expired_exemptions(today_repo.root))
        self.assertEqual([], privacy.scan_tree(today_repo.root))

        yesterday_repo = self._repo(_day(-1))
        self.assertEqual(1, len(privacy.scan_tree(yesterday_repo.root)))

    def test_malformed_expiry_date_is_treated_as_expired(self):
        # 写坏日期不得成为绕过复核的通道。
        for bad in ("not-a-date", "2027/11/13", "20271113", ""):
            repo = self._repo(bad)
            self.assertEqual(1, len(privacy.expired_exemptions(repo.root)), bad)
            self.assertEqual(1, len(privacy.scan_tree(repo.root)),
                             f"有效期 {bad!r} 非法时豁免必须失效")
            self.assertEqual(4, privacy.run_scan([], repo.root), bad)

    def test_missing_exemptions_file_means_no_suppression(self):
        # 无豁免表时不仅不应崩，命中还必须暴露（防止「读不到就全放行」）。
        repo = self._repo(None)
        self.assertEqual([], privacy.load_exemptions(repo.root))
        self.assertEqual(1, len(privacy.scan_tree(repo.root)))
        self.assertEqual(4, privacy.run_scan([], repo.root))


class LiveExemptionRegisterTest(unittest.TestCase):
    def test_active_exemptions_matches_load_exemptions_when_none_expired(self):
        entries = privacy.load_exemptions(REPO_ROOT)
        active = privacy.active_exemptions(REPO_ROOT)
        self.assertEqual([], privacy.expired_exemptions(REPO_ROOT),
                         "真实仓的豁免表不得含过期 / 格式非法条目")
        self.assertEqual(entries, active,
                         "无过期条目时 active_exemptions() 必须与 load_exemptions() 逐条一致")

    def test_register_is_nontrivial_and_live(self):
        # 活体：豁免表非空、每条的 (file, rule) 都真实存在且 rule 名在规则表内。
        entries = privacy.load_exemptions(REPO_ROOT)
        self.assertGreaterEqual(len(entries), MIN_EXEMPTIONS,
                                f"只读到 {len(entries)} 条豁免，疑似解析失效")
        labels = {label for label, _pattern in privacy.load_rules(REPO_ROOT)}
        for entry in entries:
            self.assertIn(entry["rule"], labels, entry)
            self.assertIsInstance(entry["expires"], str, entry)
            date.fromisoformat(entry["expires"])  # 必须可解析


if __name__ == "__main__":
    unittest.main()
