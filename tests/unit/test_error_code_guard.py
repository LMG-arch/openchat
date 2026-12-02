"""封闭守卫：`contracts/errors.yaml` 登记的每个错误码都必须在实现侧可达，或显式登记为不可达（D-A-215）。

动机：手册 2.5 只规定「**用了的码必须已登记**」（反向），没有任何门禁检查「**登记了的码是否可达**」。
登记一个永远抛不出来的码，客户端照字典写分支永远进不去，而且不会有任何检查报错——这与
D-A-214 修掉的「事件登记但从不发射」是同一类静默缺口，只是换到了错误码面。

口径（唯一正确口径，勿改）：实现侧引用有两种形态，**必须两者都认**——
  ① 生成枚举常量 `OchErrorCode.OCH_XXXX`（生产代码的主要形态）；
  ② 字符串字面量 `"OCH-XXXX"`（`BackupException` / `RelayException` 等运维面异常用）。
只看字面量会产出大量假阳性（同 D-A-214 的口径 B 陷阱）；反之只看枚举会漏掉字面量抛出处。

判据是**双向封闭**的：
  - 新增登记码却没接线 → FAILED（登记面 > 实现面）；
  - 不可达清单里的码后来接了线、却没从清单移除 → 也 FAILED（清单必须保持「当前事实」）。
不可达清单是冻结快照，每条都必须写明理由；不接受「先塞进清单让它变绿」。

排除面：`contracts/generated/`（生成枚举自带全部码，不构成可达证据）、`docs/`（文档提及不等于可达）、
`tests/`（测试断言不等于生产可达）、`contracts/openapi|schemas|routes.allowlist.yaml`
（契约声明的是**应然**，不是实现可达性）。

负向可验证：临时往 `contracts/errors.yaml` 追一条虚构码 → 本守卫必须 FAILED。
"""

from __future__ import annotations

import ast
import re
import subprocess
import sys
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

ERRORS_YAML = REPO_ROOT / "contracts" / "errors.yaml"

# 不构成「实现侧可达」证据的路径前缀
EXCLUDED_PREFIXES = (
    "contracts/",
    "docs/",
    "tests/",
)

# 只用实现源码（main 源集）作为可达证据的根
IMPLEMENTATION_ROOTS = (
    "server/",
    "relay/",
    "tools/",
    "adapters/",
)

# 测试源集不构成可达证据（测试断言错误码不等于生产会抛）
TEST_SEGMENTS = ("src/test/", "/test/", "src/androidTest/")

# 冻结的不可达清单：code -> 理由。清单是「当前事实」快照，双向封闭校验。
UNREACHABLE = {
    "OCH-6001": (
        "Webhook 投递超时。投递是表驱动的异步状态机，失败落在 "
        "event_delivery.status='retrying'/'dead' + error 列，不经 HTTP 返回给调用方，"
        "故无抛出处；码本身保留为字典词汇。"
    ),
    "OCH-6002": (
        "中继不可达。仅在 openchat.relay.v1.yaml 与文档中声明；实现侧以连接失败 / "
        "租约过期处理（RelayException 用 OCH-4002 / OCH-4003），无本码抛出处。"
    ),
    "OCH-6003": (
        "转写服务失败。转写失败收敛为 transcription.status='failed' 并发射状态事件，"
        "不向调用方返回本码；码保留为字典词汇。"
    ),
    "OCH-6004": (
        "Agent 离线。通道状态由事件 agent.offline / agent.recovered 表达"
        "（KI-003 清偿），不向调用方返回本码；码保留为字典词汇。"
    ),
    "OCH-7003": (
        "备份校验失败。D-A-152 明确决定「恢复失败统一 OCH-7001，"
        "具体环节由消息点明，不靠错误码区分」，故本码有意不使用。"
    ),
    "OCH-7004": (
        "队列满。首版无内部投递队列（投递表驱动、无有界内存队列），"
        "容量类失败由 OCH-5003 / OCH-5004 / OCH-5005 承担；码保留为字典词汇。"
    ),
}


def _tracked_files() -> list[str]:
    out = subprocess.run(
        ["git", "ls-files"], cwd=REPO_ROOT, capture_output=True, text=True, check=True
    ).stdout.splitlines()
    roots = tuple(IMPLEMENTATION_ROOTS)
    return [
        f
        for f in out
        if f
        and any(f.startswith(r) for r in roots)
        and not any(f.startswith(p) for p in EXCLUDED_PREFIXES)
        and not any(seg in f for seg in TEST_SEGMENTS)
        and Path(f).suffix in {".kt", ".kts", ".py", ".sql"}
    ]


def _blank_python_docstrings(source: str) -> str:
    """把 Python 模块 / 类 / 函数的 docstring 区间替换为空格（保留换行）。

    docstring 是字符串字面量，但它属于文档、不是可执行的抛出处；其中提及的错误码
    不应让可达性守卫转绿（D-A-502，与 D-A-501 的注释假绿同族）。无法解析时原样返回，
    由调用方其余逻辑保持既有行为。
    """
    try:
        tree = ast.parse(source)
    except SyntaxError:
        return source
    lines = source.splitlines(keepends=True)
    starts = [0]
    for line in lines:
        starts.append(starts[-1] + len(line))
    chars = list(source)

    def char_col(line_no: int, byte_col: int) -> int:
        # ast 的 col_offset 是 UTF-8 字节偏移；转成字符偏移以免中文 docstring 错位。
        raw = lines[line_no - 1].encode("utf-8")[:byte_col]
        return len(raw.decode("utf-8", errors="ignore"))

    for node in ast.walk(tree):
        if not isinstance(
            node, (ast.Module, ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)
        ):
            continue
        body = getattr(node, "body", [])
        if not body:
            continue
        first = body[0]
        if not (
            isinstance(first, ast.Expr)
            and isinstance(first.value, ast.Constant)
            and isinstance(first.value.value, str)
        ):
            continue
        value = first.value
        begin = starts[value.lineno - 1] + char_col(value.lineno, value.col_offset)
        end = starts[value.end_lineno - 1] + char_col(
            value.end_lineno, value.end_col_offset
        )
        for index in range(begin, end):
            if chars[index] != "\n":
                chars[index] = " "
    return "".join(chars)


def _strip_comments(source: str, suffix: str) -> str:
    """剥离注释，保留字符串字面量内容。

    「实现侧可达」只认代码：注释里写 `OchErrorCode.OCH_XXXX` 或 `"OCH-XXXX"` 不代表
    实现会抛出该码。旧口径直接对原文做子串匹配，新增登记码只要在注释里提一句即可让
    守卫转绿（可复现假绿，见 D-A-501）。

    字符串字面量**保留**：形态 ② 本身就是设计内证据。由此 Kotlin `${...}` 模板表达式与
    Python f-string 花括号内的引用会被当作字符串内容忽略——只会造成「真实引用被漏判」
    的响亮失败（测试转红、迫使人工复核），不会造成静默假绿，故不引入完整词法器。
    """
    if suffix == ".py":
        source = _blank_python_docstrings(source)
    line_marker = "#" if suffix == ".py" else ("--" if suffix == ".sql" else "//")
    block_comments = suffix in (".kt", ".kts", ".sql")
    out: list[str] = []
    i = 0
    length = len(source)
    quote: str | None = None
    while i < length:
        ch = source[i]
        if quote is not None:
            if quote in ('"""', "'''"):
                if source.startswith(quote, i):
                    out.append(quote)
                    i += 3
                    quote = None
                    continue
            else:
                out.append(ch)
                if ch == "\\" and i + 1 < length:
                    out.append(source[i + 1])
                    i += 2
                    continue
                if ch == quote:
                    quote = None
                i += 1
                continue
            out.append(ch)
            i += 1
            continue
        if source.startswith('"""', i) or source.startswith("'''", i):
            quote = source[i : i + 3]
            out.append(quote)
            i += 3
            continue
        if ch in ("'", '"', "`"):
            quote = ch
            out.append(ch)
            i += 1
            continue
        if source.startswith(line_marker, i):
            while i < length and source[i] != "\n":
                i += 1
            continue
        if block_comments and source.startswith("/*", i):
            i += 2
            while i + 1 < length and not source.startswith("*/", i):
                i += 1
            i = min(i + 2, length)
            out.append(" ")
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _implementation_corpus(files: list[str]) -> str:
    return "\n".join(
        _strip_comments(
            (REPO_ROOT / f).read_text(encoding="utf-8", errors="replace"),
            Path(f).suffix,
        )
        for f in files
    )


def _registered_codes(path: Path) -> list[str]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    return [e["code"] for e in data["errors"]]


def _reachable_codes(codes: list[str], corpus: str) -> set[str]:
    """按两种实现侧形态判定可达性：生成枚举常量 或 字符串字面量。"""
    reachable: set[str] = set()
    for code in codes:
        enum_ref = "OchErrorCode." + code.replace("-", "_")
        literal_ref = '"' + code + '"'
        if enum_ref in corpus or literal_ref in corpus:
            reachable.add(code)
    return reachable


class ErrorCodeGuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.codes = _registered_codes(ERRORS_YAML)
        cls.corpus = _implementation_corpus(_tracked_files())
        cls.reachable = _reachable_codes(cls.codes, cls.corpus)

    def test_registry_is_non_trivial(self):
        # 守卫自身的健全性：登记表非空且码唯一，否则下面的断言会恒真。
        self.assertGreaterEqual(len(self.codes), 40, "错误码登记表异常偏小")
        self.assertEqual(len(self.codes), len(set(self.codes)), "错误码重复登记")
        for code in self.codes:
            self.assertRegex(code, r"^OCH-[1-7][0-9]{3}$", f"码段不符合手册 2.5：{code}")

    def test_every_registered_code_is_reachable_or_declared(self):
        undeclared = [
            c for c in self.codes if c not in self.reachable and c not in UNREACHABLE
        ]
        self.assertEqual(
            undeclared,
            [],
            "以下已登记错误码在实现侧无任何抛出处、且未登记为不可达"
            "（登记面 > 实现面，客户端按字典写分支会永远进不去）：" + ", ".join(undeclared),
        )

    def test_unreachable_list_has_no_stale_entries(self):
        # 另一方向：某码已接线却仍留在不可达清单 → 清单不再是当前事实，必须移除。
        stale = sorted(c for c in UNREACHABLE if c in self.reachable)
        self.assertEqual(
            stale,
            [],
            "以下码已变得可达，但仍留在不可达清单中（清单已失真，请移除）：" + ", ".join(stale),
        )

    def test_unreachable_entries_are_all_registered_and_reasoned(self):
        unknown = sorted(c for c in UNREACHABLE if c not in self.codes)
        self.assertEqual(unknown, [], "不可达清单含未登记码：" + ", ".join(unknown))
        for code, reason in UNREACHABLE.items():
            self.assertGreaterEqual(len(reason), 20, f"不可达理由过于简略：{code}")

    def test_comment_mentions_do_not_count_as_reachable(self):
        # 负向自证：代码只出现在行注释 / 块注释里时，不得被判为可达（D-A-501）。
        source = (
            "// 旧实现曾抛 OchErrorCode.OCH_4001\n"
            "/* 文档里写过 \"OCH-4002\" */\n"
            "val message = \"boom\"\n"
        )
        corpus = _strip_comments(source, ".kt")
        self.assertEqual(
            _reachable_codes(["OCH-4001", "OCH-4002"], corpus),
            set(),
        )

    def test_string_literal_form_still_counts_as_reachable(self):
        # 正向自证：形态 ② 是设计内证据，不能被注释剥离误伤。
        corpus = _strip_comments('val message = "OCH-4003"\n', ".kt")
        self.assertEqual(_reachable_codes(["OCH-4003"], corpus), {"OCH-4003"})

    def test_enum_form_still_counts_as_reachable(self):
        # 正向自证：形态 ① 是生产主形态，不能被注释剥离误伤。
        corpus = _strip_comments(
            "throw ApiException(OchErrorCode.OCH_4004)\n", ".kt"
        )
        self.assertEqual(_reachable_codes(["OCH-4004"], corpus), {"OCH-4004"})

    def test_python_line_comments_do_not_count(self):
        corpus = _strip_comments(
            "# OchErrorCode.OCH_5001\nmessage = \"OCH-5002\"\n", ".py"
        )
        self.assertEqual(
            _reachable_codes(["OCH-5001", "OCH-5002"], corpus),
            {"OCH-5002"},
        )

    def test_python_docstrings_do_not_count_as_reachable(self):
        # D-A-502：模块 / 函数 docstring 属文档，不是抛出处。
        source = (
            '"""Module docs mention OchErrorCode.OCH_6001."""\n'
            "def f():\n"
            '    """Function docs mention "OCH-6002"."""\n'
            '    raise BackupException("OCH-6003")\n'
        )
        corpus = _strip_comments(source, ".py")
        self.assertEqual(
            _reachable_codes(["OCH-6001", "OCH-6002", "OCH-6003"], corpus),
            {"OCH-6003"},
        )

    def test_python_docstring_offsets_survive_unicode(self):
        # ast 的 col_offset 是字节偏移，中文 docstring 必须按字符正确清空。
        source = '"""文档：OchErrorCode.OCH_6004。"""\nvalue = 1\n'
        corpus = _strip_comments(source, ".py")
        self.assertEqual(_reachable_codes(["OCH-6004"], corpus), set())

    def test_guard_detects_a_fabricated_code(self):
        # 负向自证：虚构码必须被同一判据判为「不可达且未登记」，证明上面的绿不是恒真。
        fabricated = "OCH-1999"
        self.assertNotIn(fabricated, self.codes)
        self.assertNotIn(fabricated, self.reachable)
        self.assertNotIn(fabricated, UNREACHABLE)
        by_predicate = [
            c
            for c in self.codes + [fabricated]
            if c not in self.reachable and c not in UNREACHABLE
        ]
        self.assertEqual(by_predicate, [fabricated])


if __name__ == "__main__":
    unittest.main()
