"""审核页请求标识生成的环境兼容性守卫（D-A-396）。

`Crypto.randomUUID()` 只在安全上下文（HTTPS / localhost）可用；管理控制台经普通 HTTP
在局域网访问时为 undefined，登录 / 处置 / 解封会在发请求前抛 TypeError，审核页整体不可用。

本判据用 node 真实执行 `web/console/src/api/ids.js`，替换 `globalThis.crypto` 覆盖三种环境：

1. `randomUUID` 可用：优先使用它，且不触碰 `getRandomValues`；
2. 非安全上下文（无 `randomUUID`、有 `getRandomValues`）：生成合法 UUID v4，200 次不重复；
3. 无 `crypto`：Math.random 兜底仍生成合法 UUID v4，200 次不重复（不崩溃）；
4. 前缀行为：缺省 `console-`，空串返回裸 UUID。

源码守卫：审核页必须经 `newRequestId` 生成键、禁止裸 `crypto.randomUUID`；
`ids.js` 必须保留 getRandomValues / Math.random 两条降级路径。零路由 / 字段 / 契约改动。
"""

from __future__ import annotations

import json
import re
import shutil
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
MODULE = REPO_ROOT / "web" / "console" / "src" / "api" / "ids.js"
PAGE = REPO_ROOT / "web" / "console" / "src" / "pages" / "ModerationPage.vue"

NODE_HARNESS = r"""
import { pathToFileURL } from 'node:url'

const mod = await import(pathToFileURL(process.argv[1]).href)
const { newRequestId } = mod

const originalCrypto = globalThis.crypto
function setCrypto(value) {
  Object.defineProperty(globalThis, 'crypto', {
    value, configurable: true, writable: true,
  })
}
function restoreCrypto() {
  Object.defineProperty(globalThis, 'crypto', {
    value: originalCrypto, configurable: true, writable: true,
  })
}

const out = []

// 1. 安全上下文：randomUUID 可用，必须优先使用且不调用 getRandomValues
{
  let randomUuidCalls = 0
  let getRandomCalls = 0
  setCrypto({
    randomUUID() { randomUuidCalls += 1; return '11111111-2222-4333-8444-555555555555' },
    getRandomValues(arr) { getRandomCalls += 1; return arr },
  })
  out.push({ name: 'random_uuid_used', id: newRequestId('console-'), randomUuidCalls, getRandomCalls })
  restoreCrypto()
}

// 2. 非安全上下文：randomUUID 缺失，getRandomValues 仍可用
{
  let counter = 0
  setCrypto({
    getRandomValues(arr) {
      counter += 1
      arr.fill(0)
      arr[0] = counter & 0xff
      arr[1] = (counter >> 8) & 0xff
      arr[2] = (counter >> 16) & 0xff
      arr[3] = (counter >> 24) & 0xff
      return arr
    },
  })
  const ids = []
  for (let i = 0; i < 200; i += 1) ids.push(newRequestId('pre-'))
  out.push({ name: 'insecure_getrandom', ids })
  restoreCrypto()
}

// 3. 完全无 crypto：Math.random 兜底，不允许崩溃
{
  setCrypto(undefined)
  const ids = []
  for (let i = 0; i < 200; i += 1) ids.push(newRequestId(''))
  out.push({ name: 'math_fallback', ids })
  restoreCrypto()
}

// 4. 前缀行为
{
  setCrypto({ randomUUID: () => 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee' })
  out.push({ name: 'prefixes', defaultPrefix: newRequestId(), emptyPrefix: newRequestId('') })
  restoreCrypto()
}

console.log(JSON.stringify(out))
"""

V4_BODY = r"[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"
V4_BARE = re.compile(rf"^{V4_BODY}$")
V4_PREFIXED = re.compile(rf"^pre-{V4_BODY}$")


def run_harness() -> dict[str, dict]:
    node = shutil.which("node")
    if node is None:
        raise unittest.SkipTest(
            "node 不在 PATH 中：控制台构建依赖 node，标识生成判据必须真实执行模块"
        )
    completed = subprocess.run(
        [node, "--input-type=module", "-e", NODE_HARNESS, str(MODULE)],
        capture_output=True,
        timeout=120,
        check=False,
    )
    stderr = completed.stderr.decode("utf-8", errors="replace")
    if completed.returncode != 0:
        raise AssertionError(f"node harness 执行失败（exit={completed.returncode}）:\n{stderr}")
    stdout = completed.stdout.decode("utf-8", errors="replace").strip()
    if not stdout:
        raise AssertionError(f"node harness 无输出:\n{stderr}")
    return {case["name"]: case for case in json.loads(stdout)}


class ConsoleIdGenerationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.cases = run_harness()

    def case(self, name: str) -> dict:
        self.assertIn(name, self.cases, f"缺少判据场景: {name}")
        return self.cases[name]

    def test_random_uuid_preferred_in_secure_context(self) -> None:
        case = self.case("random_uuid_used")
        self.assertEqual("console-11111111-2222-4333-8444-555555555555", case["id"])
        self.assertEqual(1, case["randomUuidCalls"])
        self.assertEqual(0, case["getRandomCalls"], "randomUUID 可用时不得走降级路径")

    def test_insecure_context_uses_get_random_values(self) -> None:
        ids = self.case("insecure_getrandom")["ids"]
        self.assertEqual(200, len(ids))
        for value in ids:
            self.assertRegex(value, V4_PREFIXED, f"非安全上下文生成了非法标识: {value}")
        self.assertEqual(200, len(set(ids)), "200 次调用必须互不重复")

    def test_missing_crypto_falls_back_without_crash(self) -> None:
        ids = self.case("math_fallback")["ids"]
        self.assertEqual(200, len(ids))
        for value in ids:
            self.assertRegex(value, V4_BARE, f"兜底路径生成了非法标识: {value}")
        self.assertEqual(200, len(set(ids)), "200 次调用必须互不重复")

    def test_prefix_defaults_and_can_be_empty(self) -> None:
        case = self.case("prefixes")
        self.assertEqual("console-aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", case["defaultPrefix"])
        self.assertEqual("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", case["emptyPrefix"])


REQUIRED_CODE_FRAGMENTS = (
    ("typeof cryptoObj.randomUUID === 'function'", "randomUUID 安全上下文优先路径"),
    ("cryptoObj.getRandomValues(bytes)", "getRandomValues 降级路径"),
    ("Math.floor(Math.random() * 256)", "无 crypto 时的 Math.random 兜底"),
    ("export function newRequestId", "统一标识入口"),
)


def strip_js_comments(source: str) -> str:
    """剥离 `//` 行注释与 `/* */` 块注释，保留字符串字面量内容。

    `ids.js` 头部注释恰好提到 `getRandomValues` / `Math.random`；若源码守卫直接
    `in text` 判词，删除真实代码只留注释仍会通过（虚假保证）。剥离注释后只认真实代码。
    """
    out: list[str] = []
    i = 0
    length = len(source)
    quote: str | None = None
    while i < length:
        ch = source[i]
        if quote is not None:
            out.append(ch)
            if ch == "\\" and i + 1 < length:
                out.append(source[i + 1])
                i += 2
                continue
            if ch == quote:
                quote = None
            i += 1
            continue
        if ch in ("'", '"', "`"):
            quote = ch
            out.append(ch)
            i += 1
            continue
        if ch == "/" and i + 1 < length and source[i + 1] == "/":
            while i < length and source[i] != "\n":
                i += 1
            continue
        if ch == "/" and i + 1 < length and source[i + 1] == "*":
            i += 2
            while i + 1 < length and not (source[i] == "*" and source[i + 1] == "/"):
                i += 1
            i += 2
            out.append(" ")
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def ids_module_violations(source: str) -> list[str]:
    code = strip_js_comments(source)
    return [
        f"缺少{label}：{fragment}"
        for fragment, label in REQUIRED_CODE_FRAGMENTS
        if fragment not in code
    ]


class ConsoleIdSourceGuardTest(unittest.TestCase):
    """源码面守卫：页面必须经统一入口，模块必须保留两条降级路径。"""

    def test_page_uses_new_request_id_and_has_no_bare_random_uuid(self) -> None:
        text = PAGE.read_text(encoding="utf-8")
        self.assertIn("import { newRequestId } from '../api/ids.js'", text)
        self.assertGreaterEqual(
            text.count("newRequestId("), 2, "登录与通用请求都要经 newRequestId 生成标识"
        )
        self.assertNotIn(
            "crypto.randomUUID", text, "审核页禁止直接调用仅安全上下文可用的 randomUUID"
        )
        self.assertIn("newRequestId('console-login-')", text)
        self.assertIn("newRequestId('console-')", text)

    def test_ids_module_keeps_secure_and_fallback_paths(self) -> None:
        text = MODULE.read_text(encoding="utf-8")
        self.assertEqual([], ids_module_violations(text))

    def test_guard_rejects_comment_only_mentions(self) -> None:
        source = (
            "// 优先 randomUUID，降级 Crypto.getRandomValues()，Math.random 兜底\n"
            "export function newRequestId(prefix = 'console-') { return prefix }\n"
        )
        violations = ids_module_violations(source)
        self.assertEqual(3, len(violations), violations)

    def test_guard_ignores_commented_out_code(self) -> None:
        source = (
            "/*\n"
            "cryptoObj.getRandomValues(bytes)\n"
            "Math.floor(Math.random() * 256)\n"
            "*/\n"
            "// typeof cryptoObj.randomUUID === 'function'\n"
            "export function newRequestId() {}\n"
        )
        violations = ids_module_violations(source)
        self.assertEqual(3, len(violations), violations)

    def test_guard_accepts_real_code_forms(self) -> None:
        source = (
            "if (cryptoObj && typeof cryptoObj.randomUUID === 'function') {}\n"
            "cryptoObj.getRandomValues(bytes)\n"
            "bytes[i] = Math.floor(Math.random() * 256)\n"
            "export function newRequestId() {}\n"
        )
        self.assertEqual([], ids_module_violations(source))


if __name__ == "__main__":
    unittest.main()
