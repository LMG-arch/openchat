"""OpenAPI operation 引用的 tag 必须在文件顶层 `tags:` 段登记（D-A-290）。

背景：OpenAPI 3.1 的顶层 `tags:` 段是「标签注册表」，operation 上的 `tags:` 只是引用。
引用未登记的 tag 时，规范层面不构成非法文档（校验器普遍放行），但所有按标签分组的
消费端（Swagger UI 分组、按 tag 生成的 SDK 模块、文档站导航）都会把这类接口归入
「未分类 / 隐式分组」——契约声明的分组口径与实际分组结果不一致。

实测取证（先测后施工）：五份 `contracts/openapi/*.yaml` 中

- `openchat.agent.v1.yaml`：65 个 operation 用了 10 个 tag，其中 `auth` / `governance` /
  `group` / `usage` **4 个不在顶层 `tags:` 列表里**；
- `openchat.app.v1.yaml`：60 个 operation 用了 9 个 tag，其中 `auth` / `governance` /
  `group` / `message` **4 个未登记**；
- admin / relay / server 三面干净。

CK-01 与全部既有文档守卫均报 OK——`tags` 的取值域无人核。

判据：

1. operation 引用的每个 tag 都必须在同文件顶层 `tags:` 的 `name` 集合里；
   违约逐条点名「文件 / tag / 未登记 / 引用次数」；
2. 扫描面非平凡 + 活体（五份文件、operation >=120、tag 引用 >=120、
   agent 与 app 两面各 >=50 个 operation，且必含本轮实测的 8 个活体缺失 tag）；
3. 纯函数负向自证（未登记判红 / 全登记放行 / 只报未登记不报多余声明 / 空文件不误报）。

口径取舍（宁窄不宽，同 D-A-272 … 289）：

- 只判「引用 → 已登记」这一个方向；**不判**顶层 `tags:` 里声明的 tag 是否被用到
  （预留分组是合法的，强行要求全覆盖会造假阳性）；
- 不判 tag 与 FG / CT 的语义映射——tag 名是自由文本标识，语义映射无机器可读依据；
- 不判跨文件 tag 集合一致性——五个面各有独立分组（admin 的 `backup` 不应出现在 app 面）。
"""

from __future__ import annotations

import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

MIN_OPERATIONS = 120
MIN_TAG_REFS = 120
MIN_SURFACE_OPERATIONS = 50
# 本轮实测的活体缺失 tag：(文件名, tag)
LIVE_MISSING = (
    ("openchat.agent.v1.yaml", "auth"),
    ("openchat.agent.v1.yaml", "governance"),
    ("openchat.agent.v1.yaml", "group"),
    ("openchat.agent.v1.yaml", "usage"),
    ("openchat.app.v1.yaml", "auth"),
    ("openchat.app.v1.yaml", "governance"),
    ("openchat.app.v1.yaml", "group"),
    ("openchat.app.v1.yaml", "message"),
)

HTTP_METHODS = ("get", "put", "post", "delete", "patch", "head", "options", "trace")


def load_documents(directory: Path = OPENAPI_DIR) -> list[tuple[str, dict]]:
    docs: list[tuple[str, dict]] = []
    for path in sorted(directory.glob("*.yaml")):
        docs.append((path.name, yaml.safe_load(path.read_text(encoding="utf-8")) or {}))
    return docs


def declared_tags(document: dict) -> set[str]:
    return {
        str(entry.get("name", "")).strip()
        for entry in (document.get("tags") or [])
        if isinstance(entry, dict)
    }


def iter_operations(document: dict):
    for path, item in (document.get("paths") or {}).items():
        if not isinstance(item, dict):
            continue
        for method, operation in item.items():
            if method.lower() not in HTTP_METHODS or not isinstance(operation, dict):
                continue
            yield str(path), method.upper(), operation


def referenced_tags(document: dict) -> dict[str, int]:
    counts: dict[str, int] = {}
    for _path, _method, operation in iter_operations(document):
        for tag in operation.get("tags") or []:
            name = str(tag).strip()
            counts[name] = counts.get(name, 0) + 1
    return counts


def unregistered_tags(document: dict) -> dict[str, int]:
    """返回 {未登记 tag: 引用次数}；纯函数便于自证。"""
    declared = declared_tags(document)
    return {
        name: count
        for name, count in referenced_tags(document).items()
        if name not in declared
    }


def registration_problems(documents: list[tuple[str, dict]]) -> list[str]:
    problems: list[str] = []
    for name, document in documents:
        for tag, count in sorted(unregistered_tags(document).items()):
            problems.append(
                f"{name}: operation 引用了未登记的 tag `{tag}`（被 {count} 个 operation 引用）；"
                f"OpenAPI 顶层 tags: 段是标签注册表，未登记的 tag 会被文档站 / SDK 生成器"
                f"归入「未分类」分组，与契约声明的分组口径不一致"
            )
    return problems


class OpenApiTagRegistrationGuardTest(unittest.TestCase):
    def test_every_referenced_tag_is_registered(self):
        problems = registration_problems(load_documents())
        self.assertEqual(
            problems, [],
            "operation 引用的 tag 必须在同文件顶层 tags: 段登记；"
            "未登记时文档分组与契约声明脱节",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        documents = load_documents()
        self.assertEqual(len(documents), 5, f"只读到 {len(documents)} 份 OpenAPI，疑似解析失效")

        by_name = dict(documents)
        total_operations = 0
        total_refs = 0
        for name, document in documents:
            ops = list(iter_operations(document))
            total_operations += len(ops)
            total_refs += sum(referenced_tags(document).values())
            self.assertGreaterEqual(len(declared_tags(document)), 1,
                                    f"{name} 顶层 tags: 段为空，判据可能空转")

        self.assertGreaterEqual(total_operations, MIN_OPERATIONS,
                                f"只读到 {total_operations} 个 operation，疑似解析失效")
        self.assertGreaterEqual(total_refs, MIN_TAG_REFS,
                                f"只读到 {total_refs} 次 tag 引用，疑似解析失效")

        for name in ("openchat.agent.v1.yaml", "openchat.app.v1.yaml"):
            ops = list(iter_operations(by_name[name]))
            self.assertGreaterEqual(len(ops), MIN_SURFACE_OPERATIONS,
                                    f"{name} 只有 {len(ops)} 个 operation，疑似解析失效")

        # 活体：本轮实测的 8 个缺失 tag 必须仍在被引用（否则判据空转）
        for name, tag in LIVE_MISSING:
            self.assertIn(tag, referenced_tags(by_name[name]),
                          f"活体 tag `{tag}` 未在 {name} 中被引用，判据可能空转")

    def test_pure_function_negative_selfcheck(self):
        def document(declared: list[str], operations: list[list[str]]) -> dict:
            paths: dict[str, dict] = {}
            for index, tags in enumerate(operations):
                paths[f"/api/app/v1/probe{index}"] = {"get": {"tags": tags}}
            return {"tags": [{"name": name} for name in declared], "paths": paths}

        # 全部已登记 → 放行
        self.assertEqual(registration_problems([("probe.yaml", document(["a", "b"], [["a"], ["b"]]))]), [])

        # 未登记 → 判红并点名 tag 与次数
        problems = registration_problems(
            [("probe.yaml", document(["a"], [["a"], ["ghost"], ["ghost"]]))]
        )
        self.assertEqual(len(problems), 1)
        self.assertIn("ghost", problems[0])
        self.assertIn("2 个 operation", problems[0])

        # 声明了但未使用 → 不报（预留分组合法）
        self.assertEqual(registration_problems([("probe.yaml", document(["a", "unused"], [["a"]]))]), [])

        # 空文件不误报
        self.assertEqual(registration_problems([("empty.yaml", {})]), [])
        self.assertEqual(registration_problems([]), [])

        # 多文件互不串味：A 文件登记的 tag 不能替 B 文件背书
        left = ("a.yaml", document(["shared"], [["shared"]]))
        right = ("b.yaml", document([], [["shared"]]))
        problems = registration_problems([left, right])
        self.assertEqual(len(problems), 1)
        self.assertIn("b.yaml", problems[0])


if __name__ == "__main__":
    unittest.main()
