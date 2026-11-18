"""文档里「CFG 编号 + OCH_ 变量名」同现时必须**配对正确**（D-A-277）。

背景：文档面已有两条判据，但它们各自只看一侧：

- `test_docs_cfg_reference_guard`（D-A-274）：文档里出现的 `CFG-n` 必须登记（**编号存在**）；
- `test_docs_config_name_guard`（D-A-245）：文档里出现的 `OCH_*` 必须登记（**变量名存在**）。

**两者都不检查编号与变量名是否指向同一个配置项**。于是文档里写
「CFG-27 `OCH_REG_RATE_LIMIT_PER_SOURCE`」这种张冠李戴仍然全绿——编号存在、变量名也存在，
但运维按编号改一个值、按名字改另一个值，两边都不是文档想表达的那道配额闸。这比单侧写错更隐蔽：
两个判据分别看都「正确」，错的是两者之间的对应关系。

源码侧已有对等判据 `test_cfg_reference_guard`（D-A-237，扫 `server/ relay/ tools/ adapters/
deploy/` 的字符串字面量），但**文档面没有**——这正是本轮补的对称缺口。

实测取证（先测后施工）：把 `docs/self-registration-guide.md` 第 16 / 28 行的 CFG-27 与 CFG-28
变量名对调 → `test_docs_cfg_reference_guard` + `test_docs_config_name_guard` 共 **8 项全部 OK**。

判据：

1. 文档里「`CFG-n` **紧邻** `OCH_*`」的每一处，变量名必须是 `CFG-n` 在配置字典里的登记名
   （张冠李戴即判红并点名「写的 / 应为」）；
2. 扫描面非平凡 + **活体**：可判定配对行数、字典规模必须达到实际量级，且必须含已知配对
   （防解析失效后判据恒真）；
3. 纯函数自证：对调、写错名、编号不存在三类都必须判红（不依赖改仓库文件）。

口径取舍（宁窄不宽，同 D-A-272 / 274 / 275 / 276）：只认**紧邻**配对——编号与变量名之间
只允许空白 / 反引号 / 括号等少量分隔。实测否决的宽口径（重要）：只要「同一行内同时出现」
就比对，会把 `docs/backup-restore.md:252` 与 `docs/deployment.md:84` 判成张冠李戴——那里
CFG-10（真实名 `OCH_BACKUP_DIR`）后面跟着的是作为**上下文**出现的 `OCH_DATA_DIR`
（「CFG-10 指向了 `OCH_DATA_DIR` 内部」/「CFG-10）必须在根目录之外…默认 `<OCH_DATA_DIR>`」）。
两处都是合法叙述，宽口径会逼改合法文档而零信息增量（同 D-A-262 / 265 / 274 教训）。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DOCS_ROOT = REPO_ROOT / "docs"
CONFIG_DICT = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"

# 纯过程日志：记载历史与虚构探针（同 D-A-245 / 274 口径，禁止为变绿扩充）
EXCLUDED_PROCESS_LOGS = {
    "01-progress.md",
    "working-notes.md",
    "decisions-auto.md",
    "worklog.md",
}

CFG = re.compile(r"CFG-(\d+)")
# 配置变量形态：OCH_ + 大写字母开头 + 至少两位，排除错误码 OCH-4001 / 裸前缀 / 小写占位
VAR = re.compile(r"\bOCH_[A-Z][A-Z0-9_]{1,}\b")

# **紧邻**口径：编号后只允许空白 / 反引号 / 顿号 / 冒号 / 括号等少量分隔就出现变量名。
# 不含中文实词——一旦中间夹了叙述文字，配对关系不可机械确定，跳过。
ADJACENT = re.compile(r"CFG-(\d+)[`\s:：、,，（(·|]*`?(OCH_[A-Z][A-Z0-9_]{1,})")
# 反向写法（变量名在前、编号在后）：`OCH_X`（CFG-30）。实测 22 处，只守正向会漏掉整类。
# 收窄口径同正向：变量名后的分隔只允许空白 / 括号 / 冒号 / 顿号等，夹叙述即跳过。
ADJACENT_REVERSE = re.compile(r"`(OCH_[A-Z][A-Z0-9_]{1,})`[\s（(:：、,·|]*CFG-(\d+)")

MIN_REGISTERED = 50
MIN_PAIR_SITES = 10
MIN_REVERSE_SITES = 10


def config_pairs() -> dict[int, str]:
    """CFG 编号 → 登记变量名。"""
    data = json.loads(CONFIG_DICT.read_text(encoding="utf-8"))
    return {int(entry["cfg"].split("-")[1]): entry["name"] for entry in data["variables"]}


def normative_docs(root: Path | None = None) -> list[Path]:
    root = Path(root or DOCS_ROOT)
    return sorted(p for p in root.rglob("*.md") if p.name not in EXCLUDED_PROCESS_LOGS)


def pair_problems(texts: list[tuple[str, str]], registered: dict[int, str]) -> list[str]:
    """逐行核对「CFG-n 紧邻 OCH_*」的配对。纯函数，供负向自证复用。"""
    problems: list[str] = []
    for name, text in texts:
        for lineno, line in enumerate(text.splitlines(), start=1):
            for number_text, var in ADJACENT.findall(line):
                number = int(number_text)
                expected = registered.get(number)
                if expected is None:
                    problems.append(f"{name}:{lineno}: CFG-{number} 未登记（无从判断变量名配对）")
                elif var != expected:
                    problems.append(
                        f"{name}:{lineno}: CFG-{number} 写成 {var}，字典登记名为 {expected}"
                    )
    return problems


def reverse_pair_problems(
    texts: list[tuple[str, str]], registered: dict[int, str]
) -> list[str]:
    """逐行核对「`OCH_*`（CFG-n）」反向写法的配对。纯函数，供负向自证复用。

    只守正向会漏掉整类：实测「每账号凭证数量上限 `OCH_REG_SELF_ENABLED`（CFG-30）」
    这种反写张冠李戴在正向判据下全绿——编号在、变量名在，只是位置相反。
    """
    problems: list[str] = []
    for name, text in texts:
        for lineno, line in enumerate(text.splitlines(), start=1):
            for var, number_text in ADJACENT_REVERSE.findall(line):
                number = int(number_text)
                expected = registered.get(number)
                if expected is None:
                    problems.append(f"{name}:{lineno}: CFG-{number} 未登记（无从判断变量名配对）")
                elif var != expected:
                    problems.append(
                        f"{name}:{lineno}: `{var}` 配 CFG-{number}，字典登记名为 {expected}"
                    )
    return problems


def pair_site_count(texts: list[tuple[str, str]]) -> int:
    """可判定的紧邻配对数（用于扫描面非平凡断言）。"""
    return sum(len(ADJACENT.findall(text)) for _name, text in texts)


def reverse_pair_site_count(texts: list[tuple[str, str]]) -> int:
    """可判定的反向紧邻配对数（用于扫描面非平凡断言）。"""
    return sum(len(ADJACENT_REVERSE.findall(text)) for _name, text in texts)


class DocsCfgNamePairGuardTest(unittest.TestCase):
    def setUp(self):
        self.registered = config_pairs()
        self.texts = [
            (str(p.relative_to(REPO_ROOT)), p.read_text(encoding="utf-8"))
            for p in normative_docs()
        ]

    def test_cfg_number_and_variable_name_are_paired(self):
        self.assertGreaterEqual(
            len(self.registered), MIN_REGISTERED, "配置字典规模异常：" + str(len(self.registered))
        )
        problems = pair_problems(self.texts, self.registered)
        self.assertEqual(problems, [], "文档里 CFG 编号与变量名张冠李戴：\n" + "\n".join(problems))

    def test_scan_surface_is_not_trivial_and_alive(self):
        count = pair_site_count(self.texts)
        self.assertGreaterEqual(
            count, MIN_PAIR_SITES, "可判定的紧邻配对过少，判据可能已失效：" + str(count)
        )
        reverse = reverse_pair_site_count(self.texts)
        self.assertGreaterEqual(
            reverse, MIN_REVERSE_SITES, "可判定的反向配对过少，判据可能已失效：" + str(reverse)
        )
        # 活体：自注册指南的四道闸必须逐行写出配对（D-A-274 已确认这四条在文档里）
        guide = (DOCS_ROOT / "self-registration-guide.md").read_text(encoding="utf-8")
        self.assertIn("CFG-27", guide, "活体编号 CFG-27 已不在自注册指南")
        self.assertIn(self.registered[27], guide, "活体变量名已不在自注册指南：" + self.registered[27])
        self.assertIn(f"CFG-27 `{self.registered[27]}`", guide, "活体配对已不在自注册指南")
        # 反向活体：CFG-30 的凭证上限在指南里以「变量名（CFG-30）」反写出现
        self.assertIn(
            f"`{self.registered[30]}`", guide, "反向活体变量名已不在自注册指南：" + self.registered[30]
        )

    def test_reverse_written_pairs_are_also_paired(self):
        """反向写法「OCH_X（CFG-n）」同样必须配对正确。"""
        problems = reverse_pair_problems(self.texts, self.registered)
        self.assertEqual(
            problems, [], "文档里反向写法（变量名在前）张冠李戴：\n" + "\n".join(problems)
        )

    def test_pair_detection_is_self_proving(self):
        """纯函数自证：对调 / 写错 / 编号缺失都必须判红。"""
        registered = {27: "OCH_REG_DAILY_QUOTA_PER_SOURCE", 28: "OCH_REG_RATE_LIMIT_PER_SOURCE"}
        good = [("a.md", "| CFG-27 `OCH_REG_DAILY_QUOTA_PER_SOURCE` |")]
        self.assertEqual(pair_problems(good, registered), [])

        swapped = [("a.md", "| CFG-27 `OCH_REG_RATE_LIMIT_PER_SOURCE` |")]
        problems = pair_problems(swapped, registered)
        self.assertEqual(len(problems), 1)
        self.assertIn("字典登记名为 OCH_REG_DAILY_QUOTA_PER_SOURCE", problems[0])

        unknown = [("a.md", "| CFG-99 `OCH_REG_RATE_LIMIT_PER_SOURCE` |")]
        self.assertIn("CFG-99 未登记", pair_problems(unknown, registered)[0])

        # 编号与变量名之间夹了叙述文字 → 配对不可机械判定，必须跳过而不是误报。
        # 这条正是实测否决的宽口径（docs/backup-restore.md:252 / docs/deployment.md:84）。
        narrated = [("a.md", "CFG-10 指向了 `OCH_DATA_DIR` 内部")]
        self.assertEqual(pair_problems(narrated, {10: "OCH_BACKUP_DIR"}), [])

    def test_reverse_pair_detection_is_self_proving(self):
        """反向口径纯函数自证：正确放行 / 反写张冠李戴判红 / 编号不存在判红。"""
        registered = {30: "OCH_CREDENTIAL_MAX_PER_ACCOUNT", 25: "OCH_REG_SELF_ENABLED"}
        good = [("a.md", "上限 `OCH_CREDENTIAL_MAX_PER_ACCOUNT`（CFG-30）")]
        self.assertEqual(reverse_pair_problems(good, registered), [])

        swapped = [("a.md", "上限 `OCH_REG_SELF_ENABLED`（CFG-30）")]
        problems = reverse_pair_problems(swapped, registered)
        self.assertEqual(len(problems), 1)
        self.assertIn("字典登记名为 OCH_CREDENTIAL_MAX_PER_ACCOUNT", problems[0])

        unknown = [("a.md", "上限 `OCH_REG_SELF_ENABLED`（CFG-99）")]
        self.assertIn("CFG-99 未登记", reverse_pair_problems(unknown, registered)[0])

        # 变量名后夹叙述文字 → 跳过（同正向口径的宁窄不宽取舍）
        narrated = [("a.md", "把 `OCH_DATA_DIR` 下的备份目录设为 CFG-10")]
        self.assertEqual(reverse_pair_problems(narrated, {10: "OCH_BACKUP_DIR"}), [])


if __name__ == "__main__":
    unittest.main()
