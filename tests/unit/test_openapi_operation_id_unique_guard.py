"""封闭守卫：OpenAPI `operationId` 必须存在、唯一且为 lowerCamelCase（D-A-339）。

动机：CK-01 只校验 OpenAPI 的结构合法性，**没有任何判据检查 `operationId` 在单份
OpenAPI 内是否唯一**。`operationId` 是 SDK 生成器决定方法名的唯一来源；同文件内重复时，
生成器通常「后写覆盖先写」，**一个接口的方法会静默消失**，契约测试与文档却全绿。
同理，缺失或含 `-` / `_` / 空白 / 大写首字母的 ID 会让生成结果随生成器而异。

判定口径（宁窄不宽）：
  - 作用域 = **单份 OpenAPI 文件**：每份文件独立生成 SDK，跨文件同名（如 App 面与 Agent 面
    的镜像接口）不判重复，避免把合法的双面对等登记误判成缺陷；
  - 形态 = `^[a-z][A-Za-z0-9]*$`（lowerCamelCase，无连字符 / 下划线 / 空白）；
  - 每个 path 下的每个 method 必须恰有一个非空 `operationId`；
  - 扫描面非平凡自证：五份 OpenAPI 全部就位、operation 总数与仓库实测一致、每份至少 1 个；
  - 纯函数负向自证：同文件重复 / 非法形态 / 缺失必须被判红，跨文件同名不得误报。

负向可验证：把任一 `operationId` 改成同文件里已存在的名字 → 本守卫必须 FAILED 并点名两处。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

EXPECTED_FILES = {
    "openchat.admin.v1.yaml",
    "openchat.agent.v1.yaml",
    "openchat.app.v1.yaml",
    "openchat.relay.v1.yaml",
    "openchat.server.v1.yaml",
}

# 实测基线：五份文件共 142 个 operation（app 61 / agent 66 / admin 10 / relay 4 / server 1）。
EXPECTED_TOTAL_OPERATIONS = 142

SP = r"\s"
PATH_LINE = re.compile(r"^  (/[^:]+):" + SP + r"*$")
METHOD_LINE = re.compile(r"^    (get|post|put|patch|delete):" + SP + r"*$")
OPID_LINE = re.compile(r"^      operationId:" + SP + r"*(\S+)" + SP + r"*$")
LOWER_CAMEL = re.compile(r"^[a-z][A-Za-z0-9]*$")

Operation = tuple[str, str, str | None]  # (method, path, operationId)


def parse_operations(text: str) -> list[Operation]:
    """纯文本解析单个 OpenAPI 文件：返回 [(METHOD, path, operationId 或 None)]。"""
    operations: list[Operation] = []
    path: str | None = None
    method: str | None = None
    for line in text.splitlines():
        m = PATH_LINE.match(line)
        if m:
            path, method = m.group(1), None
            continue
        m = METHOD_LINE.match(line)
        if m:
            method = m.group(1).upper()
            # 先登记「此处应有一个 operation」，operationId 行稍后回填；
            # 缺失时保持 None，由判据点名，避免把「没写」误判成「没这个接口」。
            operations.append((method, path or "", None))
            continue
        m = OPID_LINE.match(line)
        if m and operations and method is not None:
            operations[-1] = (operations[-1][0], operations[-1][1], m.group(1))
    return operations


def inspect(files: dict[str, list[Operation]]) -> list[str]:
    """纯函数：返回问题清单（空列表表示通过）。磁盘扫描与负向自证共用。"""
    problems: list[str] = []
    for name in sorted(files):
        seen: dict[str, tuple[str, str]] = {}
        for method, path, op_id in files[name]:
            where = name + ": " + method + " " + path
            if not op_id:
                problems.append(where + " 缺 operationId")
                continue
            if not LOWER_CAMEL.match(op_id):
                problems.append(where + " operationId 非 lowerCamelCase: " + repr(op_id))
            if op_id in seen:
                prev_method, prev_path = seen[op_id]
                problems.append(
                    where
                    + " operationId 与 "
                    + prev_method
                    + " "
                    + prev_path
                    + " 重复: "
                    + op_id
                    + "（SDK 生成器会覆盖，方法静默丢失）"
                )
            else:
                seen[op_id] = (method, path)
    return problems


def load_contract_operations() -> dict[str, list[Operation]]:
    files: dict[str, list[Operation]] = {}
    for source in sorted(OPENAPI_DIR.glob("*.yaml")):
        files[source.name] = parse_operations(source.read_text(encoding="utf-8"))
    return files


class OpenapiOperationIdUniqueGuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.files = load_contract_operations()

    def test_scan_surface_is_nontrivial(self) -> None:
        """扫描面非平凡：五份文件齐全、operation 总数对齐实测、每份至少 1 个。"""
        self.assertEqual(set(self.files), EXPECTED_FILES)
        total = sum(len(ops) for ops in self.files.values())
        self.assertEqual(
            total,
            EXPECTED_TOTAL_OPERATIONS,
            "operation 总数变化时先核对是否新增了接口，再同步本守卫的基线",
        )
        for name, ops in self.files.items():
            self.assertGreaterEqual(len(ops), 1, name + " 未解析到任何 operation")

    def test_every_operation_has_valid_lower_camel_operation_id(self) -> None:
        problems = [p for p in inspect(self.files) if "缺 operationId" in p or "非 lowerCamelCase" in p]
        self.assertEqual(problems, [], "\n".join(problems))

    def test_operation_ids_are_unique_within_each_file(self) -> None:
        problems = [p for p in inspect(self.files) if "重复" in p]
        self.assertEqual(problems, [], "\n".join(problems))

    def test_pure_function_negative_self_proof(self) -> None:
        """纯函数自证：同文件重复 / 非法形态 / 缺失必须判红，跨文件同名不得误报。"""
        duplicated = {
            "a.yaml": [
                ("GET", "/api/x", "listThings"),
                ("POST", "/api/x", "listThings"),
            ]
        }
        self.assertTrue(any("重复" in p for p in inspect(duplicated)))

        bad_form = {"a.yaml": [("GET", "/api/x", "list_things"), ("POST", "/api/x", "ListThings")]}
        problems = inspect(bad_form)
        self.assertEqual(len([p for p in problems if "非 lowerCamelCase" in p]), 2)

        missing = {"a.yaml": [("GET", "/api/x", None)]}
        self.assertTrue(any("缺 operationId" in p for p in inspect(missing)))

        cross_file = {
            "app.yaml": [("GET", "/api/app/v1/x", "listThings")],
            "agent.yaml": [("GET", "/api/agent/v1/x", "listThings")],
        }
        self.assertEqual(inspect(cross_file), [], "跨文件同名是合法的双面对等登记，不得误报")


if __name__ == "__main__":
    unittest.main()
