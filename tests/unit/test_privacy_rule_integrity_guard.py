"""`contracts/privacy.yaml` 的每条脱敏规则都必须**实测有效**，且不得被放宽（D-A-295）。

背景：`contracts/privacy.yaml` 的 `rules[]` 是 CK-13 脱敏全量扫描的**唯一规则源**——
`openchatctl/privacy.py` 的 `load_rules()` 逐条编译 `rules[].regex`，`scan_text()` 用它扫全仓。
规则一放宽，扫描就少抓一类隐私，而门禁**照常报绿**（因为「没抓到」与「没有」不可区分）。

实测取证（先测后施工）：
- 把「手机号」规则 `(?<![0-9])1[3-9][0-9]{9}(?![0-9])` **整条改废**成 `Z{100}` →
  `test_privacy_release.test_planted_phone_number_is_detected` FAILED（**破坏**会被抓）；
- 但把它**放宽**成 `1[3-9][0-9]{8}`（少一位）→ **11 项隐私测试全 OK**（**弱化抓不到**）。

后果：`rules` 只被「正向命中」检验（每条规则一个植入样本），**没有任何「不得命中」的边界样本**。
于是「10 位工单号被当成手机号」（放宽下界）与「13 位串被截断成 11 位手机号」（丢掉前后界）
这两类误报面完全无人守；而规则**变松**只会让扫描多抓（噪声）或少抓（漏检），
后者正是 CK-13 存在的理由。手册 12.2 要求「规则只收紧、不放宽」。

判据：

1. **每条规则都必须有可命中的正向样本**，且命中必须归到**该规则自己的 label**
   （命中但归错规则 = 规则间互相覆盖，等于两条规则中有一条失效）；
2. **每条规则都必须有不得命中的边界样本**，且这些样本**不得被任何规则命中**
   （否则等于放宽了边界、把合法内容判成隐私）；
3. **闭环**：`privacy.yaml` 的每条规则 label 都必须出现在探针表里（新增规则无探针即判红）；
4. 扫描面非平凡 + 活体（≥5 条规则、探针表覆盖全部规则、正负样本各 ≥5 条）。

口径取舍（宁窄不宽，同 D-A-272 … 294）：

- 探针样本**写死在测试里而非从契约抓**——从契约抓边界会随规则一起被放宽，判据自我失效
  （同 D-A-275 对「上界不从文档抓」的取舍）；
- 只判「该抓的抓到 / 不该抓的不抓」两类二元事实，**不判正则写法**（等价写法合法：
  `{8}` 与 `{8,8}`、字符类顺序、命名分组都不承载语义）；
- 不判 `classification` / `redaction` 段的文案（自由文本，同 D-A-279 / 280 / 281 / 283）；
- 不判 `exemptions` 豁免清单的条目（`load_exemptions` 已有独立判据）。
"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy  # noqa: E402

MIN_RULES = 5
MIN_PROBES = 5

# 每条规则：(必须命中的正向样本, [不得被任何规则命中的边界样本])
# 正向样本刻意贴住规则的真实边界；边界样本刻意贴住「放宽一步就会误报」的位置。
PROBES: dict[str, tuple[list[str], list[str]]] = {
    "PEM 私钥块": (
        ["-----BEGIN RSA PRIVATE KEY-----",
         "-----BEGIN OPENSSH PRIVATE KEY-----"],
        # 放宽成 `-----BEGIN` 就会误报公钥块；去掉破折号就会误报纯文本叙述
        ["-----BEGIN PUBLIC KEY-----",
         "BEGIN RSA PRIVATE KEY-----"],
    ),
    "手机号": (
        ["联系 13812345678 结束", "号码13812345678。"],
        # 放宽下界（{9}→{8}）会误报 10 位工单号；丢掉前后界会截断 13 位串
        ["工单号 1381234567 共 10 位",
         "订单 1381234567890 共 13 位"],
    ),
    "用户目录绝对路径": (
        [r"logged in C:\Users\Admin\.zcode",
         r"C:\Users\somebody\Documents\a.txt"],
        # 规格 10.16.2 的占位写法必须放行（否则脱敏后的文档自己判不通过）
        ["<OCH_DATA_DIR>/notes.txt",
         "占位路径 <OCH_DATA_DIR>/db/openchat.sqlite3"],
    ),
    "内部工作区路径": (
        [r"C:\work\openchat\server\Main.kt"],
        ["<OCH_DATA_DIR>/openchat/server/Main.kt"],
    ),
    "密钥形赋值": (
        ['api_key = "abcdefghijklmnopqrstuvwx12345678"',
         "password: 'ABCDEFGHIJKLMNOPQRSTUVWXYZ123456'"],
        # 放宽长度下界（20→更小）会误报占位符与短串
        ['api_key = "<REDACTED>"',
         'token: "short"'],
    ),
}


def scanned_labels(text: str, rules) -> list[str]:
    return [label for label, _line, _snippet in privacy.scan_text(text, rules)]


class PrivacyRuleIntegrityGuardTest(unittest.TestCase):
    def test_every_rule_still_catches_its_positive_samples(self):
        rules = privacy.load_rules(REPO_ROOT)
        problems: list[str] = []
        for label, (positives, _negatives) in PROBES.items():
            for sample in positives:
                hits = scanned_labels(sample, rules)
                if label not in hits:
                    problems.append(
                        f"规则 `{label}` 未命中正向样本 {sample!r}（实测命中 {hits or '[]'}）；"
                        f"该规则已被放宽或改废，CK-13 会少抓这一类隐私"
                    )
                elif len(set(hits)) > 1:
                    problems.append(
                        f"正向样本 {sample!r} 同时命中 {sorted(set(hits))}；"
                        f"规则间互相覆盖说明有规则失效或边界过宽"
                    )
        self.assertEqual(problems, [], "privacy.yaml 的每条脱敏规则都必须仍能抓住自己的边界样本")

    def test_no_rule_matches_the_boundary_negatives(self):
        rules = privacy.load_rules(REPO_ROOT)
        problems: list[str] = []
        for label, (_positives, negatives) in PROBES.items():
            for sample in negatives:
                hits = scanned_labels(sample, rules)
                if hits:
                    problems.append(
                        f"规则 `{label}` 的边界样本 {sample!r} 被误判为隐私（命中 {hits}）；"
                        f"说明该规则的边界已放宽，会把合法内容判成隐私"
                    )
        self.assertEqual(problems, [], "脱敏规则不得把边界样本判成隐私（手册 12.2：规则只收紧）")

    def test_every_declared_rule_has_probes(self):
        rules = privacy.load_rules(REPO_ROOT)
        declared = {label for label, _pattern in rules}
        missing = sorted(declared - set(PROBES))
        stale = sorted(set(PROBES) - declared)
        self.assertEqual(
            missing, [],
            f"privacy.yaml 里这些规则没有探针，规则被放宽时无人察觉：{missing}",
        )
        self.assertEqual(
            stale, [],
            f"探针表里的这些规则已不在 privacy.yaml 中，探针空转：{stale}",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        rules = privacy.load_rules(REPO_ROOT)
        self.assertGreaterEqual(len(rules), MIN_RULES,
                                f"只读到 {len(rules)} 条规则，疑似解析失效")
        self.assertGreaterEqual(len(PROBES), MIN_PROBES,
                                f"探针表只有 {len(PROBES)} 条，判据覆盖面过薄")
        positives = sum(len(p) for p, _n in PROBES.values())
        negatives = sum(len(n) for _p, n in PROBES.values())
        self.assertGreaterEqual(positives, MIN_PROBES, "正向样本总数过少")
        self.assertGreaterEqual(negatives, MIN_PROBES, "边界样本总数过少")
        # 活体：干净文本必须零命中（否则所有负向断言都失去意义）
        self.assertEqual(privacy.scan_text(
            "openchat persistence module, no hits; <OCH_DATA_DIR>/db/openchat.sqlite3", rules), [])


if __name__ == "__main__":
    unittest.main()
