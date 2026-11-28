"""Android 账号切换 / 登出时，所有请求令牌都必须在 `resetTransientState()` 里递增（D-A-381）。

`AppViewModel` 用一组进程内 `Int` 计数器给每个异步请求编号，响应回来时只接受仍持有
最新编号的那一个（`D-A-360…380`）。这些令牌的失效点集中在 `resetTransientState()`：
切号 / 登出时逐项 `++`，使上一账号在途的加载、变更、探测响应全部作废。该函数此前
**没有任何结构判据**，且实测漏掉 `messageLoadToken`：

- `loadMessages()` 以 `++messageLoadToken` 发起，`ownsMessagePage()` 只比较令牌与
  `chat.conversationId`，不比较账号；
- 现有两个调用方（`switchAccount()` / `signOut()`）都会把 `chat` 置 `null`，所以旧响应
  今天仍会被 `chat?.conversationId` 挡住——**不是当前可触发的越权**；
- 但同一函数里其余 22 个令牌全部递增，唯独消息页令牌缺席，属于真实的收口遗漏：
  一旦未来有调用方在切号时保留 `chat`（或新增调用方），上一账号的消息页就可能写入
  下一账号的会话视图。

判据口径（宁窄不宽）：

1. 从 `AppViewModel.kt` 解析所有 `private var <name>Token = 0` 声明，逐个到
   `resetTransientState()` 函数体内查 `<name>Token++`；缺一即判红并点名。
2. 函数体按花括号配对提取，先剥离 `//` 与 `/* */` 注释——注释掉的 `token++`
   不算失效，防止守卫被注释文本骗过。
3. 声明数必须 ≥ 20，防止正则失配后「零令牌 = 零缺失」的恒真通过。
4. 纯函数负向自证：遗漏令牌、注释掉的递增、用赋值代替递增、函数缺失均须判红。
5. 广义声明自证（D-A-382）：任何 `private var|val <name>Token` 若未被第 1 条的严格
   正则识别（如 `Long = 0L`、`= AtomicInteger(0)`），同样判红并点名——否则该令牌会
   从重置判据中静默消失，恒真缺口只是从正则匹配侧移到声明侧。

只读源码，不改任何实现；零路由 / 字段 / 错误码 / 事件 / 迁移 / 契约改动。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
VIEW_MODEL = (
    REPO_ROOT
    / "client"
    / "android"
    / "src"
    / "main"
    / "kotlin"
    / "openchat"
    / "client"
    / "android"
    / "ui"
    / "AppViewModel.kt"
)

TOKEN_DECL = re.compile(
    r"private\s+var\s+([A-Za-z_][A-Za-z0-9_]*Token)\s*(?::\s*Int\s*)?=\s*0\b"
)
# 广义声明：任何 private var/val 的 *Token 字段。严格正则会忽略非 `Int = 0` 的初始化形式；
# 这些声明必须先被广义正则看见，再由判据要求实现者更新严格正则，而不是静默消失。
BROAD_TOKEN_DECL = re.compile(r"private\s+(?:var|val)\s+([A-Za-z_][A-Za-z0-9_]*Token)\b")
RESET_SIGNATURE = re.compile(r"private\s+fun\s+resetTransientState\s*\(\s*\)\s*\{")

# 已登记的例外：令牌与账号无关、无需随切号失效时在此登记并写明理由。
ALLOWED_UNRESET: dict[str, str] = {}


def strip_comments(source: str) -> str:
    """移除 `//` 行注释与 `/* */` 块注释，保留字符串字面量以外的代码。"""
    without_block = re.sub(r"/\*.*?\*/", "", source, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", without_block)


def declared_tokens(source: str) -> list[str]:
    """按出现顺序返回所有令牌字段名。"""
    seen: list[str] = []
    for match in TOKEN_DECL.finditer(strip_comments(source)):
        name = match.group(1)
        if name not in seen:
            seen.append(name)
    return seen


def broad_token_declarations(source: str) -> list[str]:
    """按出现顺序返回所有 `private var|val *Token` 声明（不论初始化形式）。"""
    seen: list[str] = []
    for match in BROAD_TOKEN_DECL.finditer(strip_comments(source)):
        name = match.group(1)
        if name not in seen:
            seen.append(name)
    return seen


def unrecognized_token_declarations(
    source: str, recognized: list[str] | None = None
) -> list[str]:
    """纯函数：返回广义可见但未被严格正则承认的令牌声明名。

    严格正则只认 `private var <name>Token...= 0`；`private val`、`Long = 0L`、
    `= AtomicInteger(0)` 等写法会被漏掉。漏掉即意味着该令牌不参与「必须重置」判据，
    因此这里把差异显式判红，要求实现者主动扩展守卫。
    """
    known = set(declared_tokens(source) if recognized is None else recognized)
    unknown: list[str] = []
    for name in broad_token_declarations(source):
        if name not in known and name not in unknown:
            unknown.append(name)
    return unknown


def reset_body(source: str) -> str | None:
    """返回 `resetTransientState()` 的函数体（不含外层花括号）；未找到返回 None。"""
    stripped = strip_comments(source)
    match = RESET_SIGNATURE.search(stripped)
    if match is None:
        return None
    depth = 1
    start = match.end()
    for index in range(start, len(stripped)):
        char = stripped[index]
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return stripped[start:index]
    return None


def missing_reset_tokens(
    source: str, allowed: dict[str, str] | None = None
) -> list[str]:
    """纯函数：返回未在 `resetTransientState()` 中递增、且未登记例外的令牌名。"""
    permitted = ALLOWED_UNRESET if allowed is None else allowed
    body = reset_body(source)
    if body is None:
        return ["<resetTransientState() 未找到>"]
    missing: list[str] = []
    for token in declared_tokens(source):
        if token in permitted:
            continue
        if re.search(rf"\b{re.escape(token)}\s*\+\+", body) is None:
            missing.append(token)
    return missing


class AndroidTokenResetGuardTest(unittest.TestCase):
    def test_every_token_is_invalidated_on_reset(self) -> None:
        source = VIEW_MODEL.read_text(encoding="utf-8")
        missing = missing_reset_tokens(source)
        self.assertEqual([], missing, "resetTransientState() 未失效令牌：" + ", ".join(missing))

    def test_guard_is_live_and_non_trivial(self) -> None:
        source = VIEW_MODEL.read_text(encoding="utf-8")
        tokens = declared_tokens(source)
        # 正则失配会让「零令牌 = 零缺失」恒真；实测量级必须足够大。
        self.assertGreaterEqual(len(tokens), 20, f"仅解析到 {len(tokens)} 个令牌")
        self.assertIn("messageLoadToken", tokens)
        body = reset_body(source)
        self.assertIsNotNone(body)
        assert body is not None
        for representative in ("messageLoadToken", "authToken", "conversationLoadToken"):
            self.assertIn(representative + "++", re.sub(r"\s+", "", body))

    def test_every_token_declaration_is_recognized(self) -> None:
        source = VIEW_MODEL.read_text(encoding="utf-8")
        unknown = unrecognized_token_declarations(source)
        self.assertEqual(
            [],
            unknown,
            "以下 *Token 声明未被严格正则识别，会逃出重置判据；请扩展 TOKEN_DECL："
            + ", ".join(unknown),
        )
        broad = broad_token_declarations(source)
        # 广义正则自身也可能失配；实测量级必须足够大。
        self.assertGreaterEqual(len(broad), 20, f"广义正则仅解析到 {len(broad)} 个声明")

    def test_unrecognized_declaration_negative_self_check(self) -> None:
        fake = """
        class FakeViewModel {
            private var alphaToken = 0
            private val deltaToken: Long = 0L
            private var epsilonToken = AtomicInteger(0)
            // private var commentToken = 0
        }
        """
        self.assertEqual(
            ["deltaToken", "epsilonToken"], unrecognized_token_declarations(fake)
        )
        self.assertEqual(
            [],
            unrecognized_token_declarations("class F { private var alphaToken = 0 }"),
        )
        # 已显式承认的集合可放行，便于未来按需扩展严格正则。
        self.assertEqual(
            [],
            unrecognized_token_declarations(
                fake, ["alphaToken", "deltaToken", "epsilonToken"]
            ),
        )

    def test_pure_function_negative_self_check(self) -> None:
        incomplete = """
        class FakeViewModel {
            private var alphaToken = 0
            private var betaToken = 0
            private var gammaToken: Int = 0
            private fun resetTransientState() {
                alphaToken++
                // gammaToken++
                betaToken = 0
            }
        }
        """
        missing = missing_reset_tokens(incomplete)
        # gammaToken 只出现在注释里、betaToken 只被赋值：两者都不算失效。
        self.assertEqual(["betaToken", "gammaToken"], missing)

        complete = """
        class FakeViewModel {
            private var alphaToken = 0
            private var betaToken = 0
            private fun resetTransientState() {
                alphaToken++
                betaToken++
            }
            private fun other() { alphaToken++ }
        }
        """
        self.assertEqual([], missing_reset_tokens(complete))

        absent = "class FakeViewModel { private var alphaToken = 0 }"
        self.assertEqual(["<resetTransientState() 未找到>"], missing_reset_tokens(absent))

        allowed = missing_reset_tokens(incomplete, {"betaToken": "与账号无关", "gammaToken": "与其无关"})
        self.assertEqual([], allowed)


if __name__ == "__main__":
    unittest.main()
