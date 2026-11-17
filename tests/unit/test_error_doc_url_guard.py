"""错误响应里的 `error.doc_url` 必须指向**真实存在的文件与锚点**（D-A-248）。

`doc_url` 是每个 OCH 错误响应都携带的字段（手册 2.4 / `error.schema.json` 要求非空），
客户端排障的第一动作就是打开它。此前它被写成 `docs/api/errors#och-xxxx`，而交付物里
**该文件根本不存在**（`docs/api/` 只有 `index.md` 与 `routes/`，错误码全表在
`contracts/generated/docs/api/errors.md`），即使找到生成物也**没有任何 `och-xxxx` 锚点**
（标题是按类分的 `## auth（码段 2xxx…）`）。

三处既有判据都不接触真实文件，因此测试长期全绿：`OpenInterfaceContractTest` 断言字符串
等于同一常量（自证循环）、`test_biz_cli` / `test_server_cli` 只在各自的假响应里写同一字面量。
本守卫从 **Kotlin 源码**抽出 `docUrl` 模板，逐段校验文件与锚点，堵死该形态。

判据口径：
- 模板来源：`server/jvm/src/main/kotlin/**` 里 `docUrl = "<prefix>#${...lowercase()}"` 的写法；
- 前缀去掉 `#` 后必须解析到仓库内**已跟踪**文件（相对仓库根）；
- 该文件必须为全部登记错误码各提供一个 `<a id="och-xxxx">` 锚点（锚点与字典一一对应，
  多一个少一个都红）；
- 负向自证：虚构前缀 / 虚构码必须判缺失（判据非恒真）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SERVER_MAIN = REPO_ROOT / "server" / "jvm" / "src" / "main" / "kotlin"
ERRORS_YAML = REPO_ROOT / "contracts" / "errors.yaml"
# 生成物里 `<a id="och-1001"></a>` 形态的锚点
ANCHOR = re.compile(r'<a id="(och-\d{4})"></a>')
# Kotlin 里 docUrl 模板：docUrl = "<前缀>#${...}" 或 docUrl = "<前缀>#" + xxx
DOC_URL_TEMPLATE = re.compile(r'docUrl\s*=\s*"([^"]*?)"')


def registered_codes() -> list[str]:
    text = ERRORS_YAML.read_text(encoding="utf-8")
    return [m.lower() for m in re.findall(r"code:\s*(OCH-\d{4})", text)]


def doc_url_templates() -> list[tuple[str, str]]:
    """返回 (源文件相对路径, doc_url 前缀) 列表；前缀已去掉 `#` 及其后的锚点部分。"""
    found: list[tuple[str, str]] = []
    for path in sorted(SERVER_MAIN.rglob("*.kt")):
        text = path.read_text(encoding="utf-8")
        for match in DOC_URL_TEMPLATE.finditer(text):
            value = match.group(1)
            if "#" not in value:
                continue
            prefix = value.split("#", 1)[0]
            found.append((str(path.relative_to(REPO_ROOT)), prefix))
    return found


def resolve_prefix(prefix: str) -> Path:
    return (REPO_ROOT / prefix).resolve()


class ErrorDocUrlGuardTest(unittest.TestCase):
    def test_doc_url_prefix_resolves_to_a_real_file(self):
        templates = doc_url_templates()
        self.assertTrue(templates, "未在 Kotlin 源码中找到 docUrl 模板，扫描口径需复核")
        broken = []
        for source, prefix in templates:
            target = resolve_prefix(prefix)
            if not target.is_file():
                broken.append(f"{source} -> {prefix}（文件不存在）")
        self.assertEqual(broken, [], "error.doc_url 指向不存在的文档：" + "; ".join(broken))

    def test_every_registered_code_has_an_anchor_in_that_file(self):
        templates = doc_url_templates()
        self.assertTrue(templates, "未找到 docUrl 模板")
        codes = registered_codes()
        self.assertEqual(len(codes), 41, "错误码字典条数异常（应为 41），口径需复核")
        for source, prefix in templates:
            target = resolve_prefix(prefix)
            if not target.is_file():
                self.fail(f"{source} 的 doc_url 前缀不存在：{prefix}")
            anchors = set(ANCHOR.findall(target.read_text(encoding="utf-8")))
            missing = [code for code in codes if code not in anchors]
            extra = sorted(anchors - set(codes))
            self.assertEqual(
                missing, [], f"{prefix} 缺少锚点（{source}）：" + ", ".join(missing[:8])
            )
            self.assertEqual(
                extra, [], f"{prefix} 含有字典外的锚点：{', '.join(extra[:8])}"
            )

    def test_generated_errors_doc_is_referenced_not_hand_written_copy(self):
        # 文档导览必须指向生成物（生成物是唯一机器可读全表，手写副本会漂移）
        index = (REPO_ROOT / "docs" / "api" / "index.md").read_text(encoding="utf-8")
        self.assertIn("contracts/generated/docs/api/errors.md", index)
        # docs/api/errors.md 不是交付物：若有人创建同名手写文件，锚点判据会指向副本
        self.assertFalse(
            (REPO_ROOT / "docs" / "api" / "errors.md").exists(),
            "出现手写 docs/api/errors.md 副本会与生成物漂移，须删除或改为指向生成物",
        )

    def test_fabricated_prefix_and_code_are_detectable(self):
        self.assertFalse(resolve_prefix("docs/api/errors").is_file())
        self.assertFalse(resolve_prefix("docs/api/fabricated-errors").is_file())
        anchors = set(
            ANCHOR.findall(
                (REPO_ROOT / "contracts/generated/docs/api/errors.md").read_text(encoding="utf-8")
            )
        )
        self.assertNotIn("och-9999", anchors)
        self.assertIn("och-1001", anchors)


if __name__ == "__main__":
    unittest.main()
