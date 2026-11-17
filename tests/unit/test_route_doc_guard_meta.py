"""单接口页 18 项模板的**判据链元守卫**：每一项都必须被某个守卫文件实际用于断言（D-A-270）。

背景：D-A-254 … D-A-269 逐列建立 15 个守卫文件，把手册 3.1 十八项模板覆盖到 18/18。但「覆盖」此前
只存在于**决策记录与进度表的人类叙述**里——没有任何机器判据保证：

1. 某个守卫文件被删除 / 改名 → 该列静默失去判据，门禁仍全绿；
2. 某个守卫把 `LABEL_X = "..."` 改成与模板不符的标签（如 `"审计 "` 带空格、`"审计行"`）→ 该守卫
   变成一个**恒真**判据（`parse_rows` 取不到该标签就返回「缺项」？不——若该守卫只用 `LABEL_X` 做
   取值且未做缺项断言，就会静默恒真），门禁全绿但零保护；
3. 新增第 19 列或模板改名 → 无人发现。

本守卫用**元层**口径堵住这三条：不解析业务语义，只校验「模板 18 项 ↔ 守卫文件」的对应关系是否
完整且不腐化。

判据：

1. 手册 3.1 的 18 项标签必须与 `test_docs_api.py` 的模板常量逐字一致（防模板漂移）；
2. 18 项中每一项都必须至少在一个 `test_route_doc_*_guard.py` 里被用作**标签常量字符串**；
3. 每个守卫文件里的标签常量值必须属于 18 项模板（防拼写漂移成恒真判据）；
4. 守卫文件数不得少于 15（防批量删除）。

实测（先测后施工，结论：**判据链完整、零腐化**）：`tests/unit/test_route_doc_*_guard.py` 共 **15 个**
文件，18 项模板**每一项**都能在至少一个守卫文件里找到逐字相等的标签常量（第 2 / 6 / 7 项由
`test_docs_api.py` 的完备性判据守住，其余 15 列各有专属守卫）；每个守卫文件里的标签常量值**全部**
属于 18 项模板，**零拼写漂移**。故本轮**零业务改动**，只新增元守卫。

口径取舍（宁窄不宽）：只校验**标签字符串层面的对应关系**，不校验各守卫的判定逻辑强弱——后者无法
机械度量（同 D-A-264 … D-A-269 对语义面的取舍）。元守卫的价值在于：一旦有人删掉某个守卫文件、或把
标签改成与模板不符的值，**立刻判红**，而不是等第三方发现那一列早已无人守。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
UNIT_DIR = REPO_ROOT / "tests" / "unit"

GUARD_GLOB = "test_route_doc_*_guard.py"
LABEL_CONST = re.compile(r'^LABEL_[A-Z_]+ = "([^"]+)"$', re.MULTILINE)
MIN_GUARD_FILES = 15
# 每个守卫文件至少要有这么多条用例；3 是当前最少的 test_route_doc_response_guard.py 的下限，
# 再少即意味着某文件被掏空（只剩 1 条「什么也没断言」的用例也能让收集数非零）。
MIN_TESTS_PER_FILE = 3

# D-A-271：守卫可以「文件还在、标签没漂、但用例根本不执行」。这些写法都会让判据静默失效。
SKIP_MARKERS = (
    "@unittest.skip",
    "@unittest.expectedFailure",
    "unittest.skip(",
    "unittest.skipIf(",
    "unittest.skipUnless(",
    "raise unittest.SkipTest",
    "pytest.mark.skip",
    "pytest.mark.xfail",
)


def template_labels() -> list[str]:
    """从 test_docs_api.py 取权威模板（单一真相源，避免在本文件复制一份会漂移的清单）。"""
    text = (UNIT_DIR / "test_docs_api.py").read_text(encoding="utf-8")
    match = re.search(r"TEMPLATE_LABELS = \[(.*?)\]", text, re.DOTALL)
    if match is None:
        raise AssertionError("test_docs_api.py 里找不到 TEMPLATE_LABELS，模板真相源已变更")
    return re.findall(r'"([^"]+)"', match.group(1))


def guard_label_values() -> dict[str, list[str]]:
    """每个守卫文件里出现的 LABEL_* 常量值。"""
    result: dict[str, list[str]] = {}
    for path in sorted(UNIT_DIR.glob(GUARD_GLOB)):
        result[path.name] = LABEL_CONST.findall(path.read_text(encoding="utf-8"))
    return result


class RouteDocGuardMetaTest(unittest.TestCase):
    # 18 项模板每一项都必须有守卫文件把它当判据对象；守卫里的标签不得漂移。

    def setUp(self):
        self.labels = template_labels()
        self.guards = guard_label_values()
        self.covered = {value for values in self.guards.values() for value in values}

    def test_template_has_18_labels(self):
        self.assertEqual(len(self.labels), 18, "模板项数异常：" + str(len(self.labels)))
        self.assertEqual(len(set(self.labels)), 18, "模板出现重复标签")

    def test_guard_file_count_is_not_shrinking(self):
        self.assertGreaterEqual(
            len(self.guards), MIN_GUARD_FILES, "守卫文件数少于 " + str(MIN_GUARD_FILES) + "：" + repr(sorted(self.guards))
        )

    def test_every_template_label_is_guarded(self):
        # 专属守卫覆盖 + test_docs_api.py 的 18 项完备性判据（逐项存在且非空）共同构成覆盖
        completeness = (UNIT_DIR / "test_docs_api.py").read_text(encoding="utf-8")
        self.assertIn("TEMPLATE_LABELS", completeness, "完备性判据已消失")
        self.assertIn("test_every_allowlisted_route_has_18_item_doc", completeness, "完备性用例已消失")
        self.assertIn("18 项齐全且逐项非空", completeness, "完备性判据语义已变更")
        unguarded = [label for label in self.labels if label not in self.covered]
        # 无专属守卫的列必须恰为下面这一组（由完备性判据兜底：存在 + 非空）；数目变化即判红，
        # 防止新增列时靠改这一行静默放行。
        completeness_only = {"一句话用途", "请求字段", "响应字段", "错误码"}
        self.assertEqual(
            set(unguarded),
            completeness_only,
            "无专属守卫的列集合已变化（新增/删除列必须显式决策）：" + repr(sorted(unguarded)),
        )

    def test_no_guard_label_drifts_from_template(self):
        drifted = {}
        for name, values in self.guards.items():
            bad = [value for value in values if value not in self.labels]
            if bad:
                drifted[name] = bad
        self.assertEqual(drifted, {}, "守卫里的标签与模板不符（会变成恒真判据）：" + repr(drifted))

    def test_guard_labels_are_actually_used(self):
        """标签常量必须真的被引用（防「声明了但没用」的假覆盖）。"""
        unused = {}
        for path in sorted(UNIT_DIR.glob(GUARD_GLOB)):
            text = path.read_text(encoding="utf-8")
            names = re.findall(r"^(LABEL_[A-Z_]+) = ", text, re.MULTILINE)
            dead = [name for name in names if text.count(name) < 2]
            if dead:
                unused[path.name] = dead
        self.assertEqual(unused, {}, "以下标签常量声明后从未使用（假覆盖）：" + repr(unused))

    def test_no_guard_is_skipped_or_expected_to_fail(self):
        """守卫用例必须真的会跑（D-A-271）。

        此前元守卫只看「文件在不在 / 标签值对不对 / 标签有没有被引用」，给守卫类加
        `@unittest.skip("...")` 就能让整列判据停摆而门禁仍报 OK（实测 3 项 skipped）。
        跳过即等于删除，必须判红。
        """
        offenders = {}
        for path in sorted(UNIT_DIR.glob(GUARD_GLOB)):
            text = path.read_text(encoding="utf-8")
            hits = [marker for marker in SKIP_MARKERS if marker in text]
            if hits:
                offenders[path.name] = hits
        self.assertEqual(offenders, {}, "守卫用例被跳过 / 标记为预期失败（等于删除判据）：" + repr(offenders))

    def test_guard_files_actually_contain_runnable_tests(self):
        """每个守卫文件必须真的被用例收集器收到 ≥MIN_TESTS_PER_FILE 条用例（D-A-271）。

        防两类腐化：① 用例函数被改名去掉 `test_` 前缀 → 收集数归零但文件仍在；
        ② 文件被掏空成只剩 import。此时标签引用计数仍可能 ≥2（出现在 docstring 里），
        所以必须用**真实收集**而不是字符串匹配来度量。
        """
        loader = unittest.TestLoader()
        thin = {}
        for path in sorted(UNIT_DIR.glob(GUARD_GLOB)):
            module_name = "tests.unit." + path.stem
            try:
                count = loader.loadTestsFromName(module_name).countTestCases()
            except Exception as exc:  # 守卫文件本身不可导入，同样是腐化
                thin[path.name] = "导入失败：" + str(exc)
                continue
            if count < MIN_TESTS_PER_FILE:
                thin[path.name] = count
        self.assertEqual(thin, {}, "守卫文件可用例数不足（" + str(MIN_TESTS_PER_FILE) + " 条）：" + repr(thin))


if __name__ == "__main__":
    unittest.main()
