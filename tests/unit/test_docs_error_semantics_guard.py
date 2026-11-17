"""docs/ 里「错误码 + HTTP 状态 + 可重试性」必须与错误码字典一致（D-A-250）。

D-A-225 的 `test_error_code_docs_guard.py` 守住了两件事：① 文档里出现的 `OCH-nnnn` 必须已在
`contracts/errors.yaml` 登记；② `docs/error-codes.md` 的行集合 / HTTP / retryable 与字典逐行相等。
但**其余文档正文**里「`OCH-5002`（413，不可重试）」这类**就地叙述**始终没有判据：

- 把 `OCH-5002` 的状态写成 `400`（真实是 `413`）→ 门禁全绿，接入方按 400 写「参数错误」分支，
  真实响应却落在 413，**错误处理分支永远不进**；
- 把「不可重试」写成「可重试」→ 接入方对不可恢复错误做无限退避重试，**把容量问题放大成雪崩**。

这两类都不是「码写错」（D-A-225 抓得到），而是**同一行的语义写错**，任何现存判据都不报红。

判据口径（宁窄不宽，同 D-A-237 / 245 / 247 / 249）：
- 只扫 `docs/*.md`，排除四份纯过程日志（`01-progress` / `working-notes` /
  `decisions-auto` / `worklog`）——它们记载历史与虚构探针，属过程证据而非使用说明；
- 只认**同一行内紧邻**的形态：`OCH-nnnn` 之后 12 个字符内出现 3 位 HTTP 状态。
  跨行关联会把相邻两段的码与状态混在一起，猜它只会造假阳性；
- 可重试性只在**显式写了**「可重试 / 不可重试」时才核对，没写就不判（不逼文档加字）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ERRORS = REPO_ROOT / "contracts" / "errors.yaml"
DOCS = REPO_ROOT / "docs"
# 纯过程日志：记录历史与虚构探针，不是使用说明（新增条目必须写明理由）
PROCESS_LOGS = {
    "01-progress.md",
    "working-notes.md",
    "decisions-auto.md",
    "worklog.md",
}
CODE = re.compile(r"OCH-(\d{4})")
# 码之后 12 字符内的 3 位 HTTP 状态（覆盖「（409，不可重试）」「409。」「→ 503」等写法）
STATUS_NEAR = re.compile(r"OCH-\d{4}[^\n]{0,12}?\b([2-5]\d\d)\b")
RETRY_NEAR = re.compile(r"(OCH-\d{4})[^\n]{0,20}?(不可重试|可重试)")

REQUIRED_PAIRS = {
    ("OCH-4003", 409),   # compatibility-0.1.0 / version-migration：接口版本冲突
    ("OCH-6002", 503),   # deployment：中继不可达（可重试）
    ("OCH-2005", 401),   # self-registration-guide：自注册凭证无效
    ("OCH-4010", 409),   # self-registration-guide：账号名占用
}


def dictionary() -> dict[str, dict]:
    data = yaml.safe_load(ERRORS.read_text(encoding="utf-8"))
    return {str(entry["code"]): entry for entry in data["errors"]}


def documented_status_pairs() -> dict[tuple[str, int], set[str]]:
    found: dict[tuple[str, int], set[str]] = {}
    for path in sorted(DOCS.glob("*.md")):
        if path.name in PROCESS_LOGS:
            continue
        for line in path.read_text(encoding="utf-8").splitlines():
            for match in STATUS_NEAR.finditer(line):
                code = CODE.search(match.group(0)).group(0)
                found.setdefault((code, int(match.group(1))), set()).add(path.name)
    return found


def documented_retryability() -> dict[tuple[str, bool], set[str]]:
    found: dict[tuple[str, bool], set[str]] = {}
    for path in sorted(DOCS.glob("*.md")):
        if path.name in PROCESS_LOGS:
            continue
        for line in path.read_text(encoding="utf-8").splitlines():
            for match in RETRY_NEAR.finditer(line):
                code, word = match.group(1), match.group(2)
                # 「不可重试」包含「可重试」子串，必须按更长的先判
                retryable = word == "可重试"
                found.setdefault((code, retryable), set()).add(path.name)
    return found


class DocsErrorSemanticsGuardTest(unittest.TestCase):
    def test_documented_status_matches_dictionary(self):
        table = dictionary()
        mismatched = {
            pair: where
            for pair, where in documented_status_pairs().items()
            if pair[0] not in table or table[pair[0]].get("http_status") != pair[1]
        }
        rendered = "; ".join(
            f"{code} 写成 {status}（字典 {table.get(code, {}).get('http_status')}）@ {', '.join(sorted(where)[:3])}"
            for (code, status), where in sorted(mismatched.items())
        )
        self.assertEqual(mismatched, {}, f"文档把错误码的 HTTP 状态写错：{rendered}")

    def test_documented_retryability_matches_dictionary(self):
        table = dictionary()
        mismatched = {
            pair: where
            for pair, where in documented_retryability().items()
            if pair[0] not in table or bool(table[pair[0]].get("retryable")) is not pair[1]
        }
        rendered = "; ".join(
            f"{code} 写成{'可重试' if retry else '不可重试'}"
            f"（字典 {bool(table.get(code, {}).get('retryable'))}）@ {', '.join(sorted(where)[:3])}"
            for (code, retry), where in sorted(mismatched.items())
        )
        self.assertEqual(mismatched, {}, f"文档把错误码的可重试性写错：{rendered}")

    def test_scan_is_not_trivial(self):
        pairs = documented_status_pairs()
        self.assertGreaterEqual(
            len(pairs), 12, "错误码语义扫描面过小，判据可能恒真：" + str(sorted(pairs))
        )
        missing = REQUIRED_PAIRS - set(pairs)
        self.assertEqual(missing, set(), "扫描未覆盖活体文档语义：" + str(sorted(missing)))
        self.assertGreaterEqual(
            len(documented_retryability()), 3, "可重试性扫描面过小，判据可能恒真"
        )
        for name in PROCESS_LOGS:
            self.assertTrue((DOCS / name).exists(), f"排除项 {name} 不存在，排除理由需复核")

    def test_fabricated_semantics_are_reported(self):
        table = dictionary()
        # 虚构码：查不到字典 → 必须被判红（不是「字典里没有就当通过」）
        self.assertNotIn("OCH-9999", table)
        self.assertEqual(
            STATUS_NEAR.search("`OCH-9999`（503，不可重试）").group(1), "503"
        )
        # 真实码写错状态：同一行内也要能被抽出来
        found = STATUS_NEAR.search("`OCH-5002`（400，不可重试）")
        self.assertEqual(found.group(1), "400")
        self.assertEqual(table["OCH-5002"]["http_status"], 413)

    def test_retryability_parsing_prefers_longer_word(self):
        # 「不可重试」含「可重试」子串：必须按更长者判定，否则每条都会被误判成可重试
        matches = [m.group(2) for m in RETRY_NEAR.finditer("`OCH-4003`（409，不可重试）")]
        self.assertEqual(matches, ["不可重试"])
        matches = [m.group(2) for m in RETRY_NEAR.finditer("`OCH-6002`（503，可重试）")]
        self.assertEqual(matches, ["可重试"])


if __name__ == "__main__":
    unittest.main()
