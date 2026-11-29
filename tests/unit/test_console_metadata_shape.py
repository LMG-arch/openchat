"""控制台元信息页的 required 字段形态守卫（D-A-405）。

`metadataLoad.js` 原先只校验响应 `data` 是「非数组对象」，`{}` 或缺少
`federation` / `registration` / `media` 的响应仍被判为就绪。页面对这些 required
字段直接解引用：

- `OverviewPage.vue`：`metadata.federation.enabled`、`metadata.media.*`
- `ServerSettingsPage.vue`：`metadata.federation.disabled_notice_enabled`
- `RegistrationConfigPage.vue`：`registration.self_enabled ? '开启' : '关闭'`

缺字段会让模板对 `undefined` 解引用而报错，或把「未知」静默显示成「关闭」/
「undefined B」。本判据按契约 `contracts/schemas/server.schema.json` 的 required
清单逐项删除字段，用 node 真实执行 `validateMetadata` 与 `MetadataLoadController.load()`，
确认形态违例一律落到不可重试的 `CLIENT-INVALID-RESPONSE` 错误态、不保留假数据。

零路由 / 字段 / 错误码 / 事件 / 迁移 / 契约改动（只读取契约，不改契约）。
"""

from __future__ import annotations

import copy
import json
import shutil
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
MODULE = REPO_ROOT / "web" / "console" / "src" / "api" / "metadataLoad.js"
SCHEMA = REPO_ROOT / "contracts" / "schemas" / "server.schema.json"

BASE = {
    "server_id": "018f0000-0000-7000-8000-000000000001",
    "display_name": "测试服务器",
    "base_url": "https://chat.example.test",
    "cert_fingerprint": "a" * 64,
    "server_version": "1.0.0",
    "contract_version": "1.0.0",
    "federation": {"enabled": False, "disabled_notice_enabled": True},
    "registration": {
        "self_enabled": True,
        "method": "invite-code",
        "daily_quota_per_source": 5,
    },
    "media": {
        "max_file_bytes": 1048576,
        "max_voice_seconds": 60,
        "storage_bytes_per_account": 1073741824,
    },
    "transcription": {"adapter": "local-whisper"},
    "push": {"adapter": "webpush"},
    "relay": {"relay_type": "turn", "url": "turn://relay.example.test"},
}

NODE_HARNESS = r"""
import { pathToFileURL } from 'node:url'

const mod = await import(pathToFileURL(process.argv[1]).href)
const scenarios = JSON.parse(process.argv[2])
const out = []

for (const scenario of scenarios) {
  const data = scenario.data
  const problems = mod.validateMetadata(data)
  const controller = new mod.MetadataLoadController(async () => ({ data }))
  const state = await controller.load()
  out.push({
    name: scenario.name,
    problems,
    status: state.status,
    code: state.error?.code ?? null,
    retryable: state.error?.retryable ?? null,
    data: state.data,
    message: state.error?.message ?? null,
  })
}

console.log(JSON.stringify(out))
"""


def required_paths() -> list[str]:
    """从契约里取出 ServerMetadata 的 required 路径（顶层 + 一层嵌套）。"""
    defs = json.loads(SCHEMA.read_text(encoding="utf-8"))["$defs"]
    top = list(defs["ServerMetadata"]["required"])
    nested = {
        "federation": defs["FederationStatus"]["required"],
        "registration": defs["RegistrationPolicy"]["required"],
        "media": defs["MediaLimits"]["required"],
    }
    paths: list[str] = []
    for key in top:
        if key in nested:
            paths.extend(f"{key}.{leaf}" for leaf in nested[key])
        else:
            paths.append(key)
    return paths


def without(path: str) -> dict:
    """复制 BASE 并删除给定点号路径对应的字段。"""
    data = copy.deepcopy(BASE)
    parts = path.split(".")
    cursor = data
    for part in parts[:-1]:
        cursor = cursor[part]
    del cursor[parts[-1]]
    return data


def build_scenarios() -> list[dict]:
    scenarios: list[dict] = [
        {"name": "valid_full", "data": copy.deepcopy(BASE)},
        {
            "name": "valid_without_optional",
            "data": {
                key: value
                for key, value in copy.deepcopy(BASE).items()
                if key not in {"transcription", "push", "relay"}
            },
        },
        {"name": "empty_object", "data": {}},
        {"name": "array_root", "data": []},
        {"name": "unknown_extra_field", "data": copy.deepcopy(BASE) | {"future_field": {"x": 1}}},
    ]

    for path in required_paths():
        scenarios.append({"name": f"missing:{path}", "data": without(path)})

    wrong_types = [
        ("display_name_empty", ("display_name",), ""),
        ("federation_enabled_string", ("federation", "enabled"), "false"),
        ("registration_self_enabled_number", ("registration", "self_enabled"), 1),
        ("media_max_file_bytes_zero", ("media", "max_file_bytes"), 0),
        ("media_max_voice_seconds_float", ("media", "max_voice_seconds"), 1.5),
        ("media_storage_bytes_string", ("media", "storage_bytes_per_account"), "big"),
    ]
    for name, parts, value in wrong_types:
        data = copy.deepcopy(BASE)
        cursor = data
        for part in parts[:-1]:
            cursor = cursor[part]
        cursor[parts[-1]] = value
        scenarios.append({"name": name, "data": data})

    return scenarios


def run_harness(scenarios: list[dict]) -> dict[str, dict]:
    node = shutil.which("node")
    if node is None:
        raise unittest.SkipTest(
            "node 不在 PATH 中：控制台构建依赖 node，元信息形态判据必须真实执行模块"
        )
    completed = subprocess.run(
        [
            node,
            "--input-type=module",
            "-e",
            NODE_HARNESS,
            str(MODULE),
            json.dumps(scenarios, ensure_ascii=False),
        ],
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


class ConsoleMetadataRequiredShapeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.required = required_paths()
        cls.cases = run_harness(build_scenarios())

    def case(self, name: str) -> dict:
        self.assertIn(name, self.cases, f"缺少判据场景: {name}")
        return self.cases[name]

    def test_contract_requires_the_fields_pages_dereference(self) -> None:
        for path in [
            "server_id",
            "display_name",
            "base_url",
            "cert_fingerprint",
            "server_version",
            "contract_version",
            "federation.enabled",
            "federation.disabled_notice_enabled",
            "registration.self_enabled",
            "media.max_file_bytes",
            "media.max_voice_seconds",
            "media.storage_bytes_per_account",
        ]:
            with self.subTest(path=path):
                self.assertIn(path, self.required, "契约 required 清单变化时需同步校验器")

    def test_valid_metadata_reaches_ready(self) -> None:
        for name in ["valid_full", "valid_without_optional", "unknown_extra_field"]:
            with self.subTest(scenario=name):
                result = self.case(name)
                self.assertEqual([], result["problems"], result)
                self.assertEqual("ready", result["status"], result)
                self.assertIsNone(result["code"])
                self.assertIsNone(result["message"])

    def test_each_required_path_missing_is_invalid_response(self) -> None:
        for path in self.required:
            with self.subTest(path=path):
                result = self.case(f"missing:{path}")
                self.assertIn(path, result["problems"], result)
                self.assertEqual("error", result["status"], result)
                self.assertEqual("CLIENT-INVALID-RESPONSE", result["code"], result)
                self.assertFalse(result["retryable"], "形态违例不应承诺重试即好")
                self.assertIsNone(result["data"], "发现违例时不得把半截数据当作成功")

    def test_empty_and_array_roots_are_rejected(self) -> None:
        for name in ["empty_object", "array_root"]:
            with self.subTest(scenario=name):
                result = self.case(name)
                self.assertEqual("error", result["status"], result)
                self.assertEqual("CLIENT-INVALID-RESPONSE", result["code"], result)
                self.assertFalse(result["retryable"], result)
                self.assertIsNone(result["data"], result)

    def test_wrong_required_types_are_rejected(self) -> None:
        expectations = {
            "display_name_empty": "display_name",
            "federation_enabled_string": "federation.enabled",
            "registration_self_enabled_number": "registration.self_enabled",
            "media_max_file_bytes_zero": "media.max_file_bytes",
            "media_max_voice_seconds_float": "media.max_voice_seconds",
            "media_storage_bytes_string": "media.storage_bytes_per_account",
        }
        for name, path in expectations.items():
            with self.subTest(scenario=name):
                result = self.case(name)
                self.assertIn(path, result["problems"], result)
                self.assertEqual("error", result["status"], result)
                self.assertEqual("CLIENT-INVALID-RESPONSE", result["code"], result)

    def test_error_message_names_the_problem_path(self) -> None:
        result = self.case("missing:media.max_file_bytes")
        self.assertIsNotNone(result["message"])
        self.assertIn("media.max_file_bytes", result["message"])


class ConsoleMetadataShapeSourceGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.module = MODULE.read_text(encoding="utf-8")

    def test_validator_is_exported_and_used_at_load_boundary(self) -> None:
        self.assertIn("export function validateMetadata", self.module)
        start = self.module.index("async load()")
        end = self.module.index("\n  }\n}", start)
        body = self.module[start:end]
        self.assertIn("validateMetadata(data)", body)
        self.assertIn("formatMetadataProblems(problems)", body)
        self.assertIn("retryable: false", body)

    def test_validator_covers_contract_required_fields(self) -> None:
        for key in [
            "server_id",
            "display_name",
            "base_url",
            "cert_fingerprint",
            "server_version",
            "contract_version",
            "federation",
            "registration",
            "media",
            "max_file_bytes",
            "max_voice_seconds",
            "storage_bytes_per_account",
            "registration.self_enabled",
            "federation.disabled_notice_enabled",
        ]:
            with self.subTest(key=key):
                needle = f"'{key}'" if "." not in key else key
                self.assertIn(needle, self.module)

    def test_optional_fields_are_not_required(self) -> None:
        # 可选字段只应出现在注释里，不得进入 required 常量清单。
        for key in ["transcription", "push", "relay", "method", "daily_quota_per_source"]:
            with self.subTest(key=key):
                self.assertNotIn(f"'{key}'", self.module)


if __name__ == "__main__":
    unittest.main()
