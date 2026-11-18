"""`contracts/privacy.yaml` 的每条脱敏规则都必须**实测有效**，且不得被放宽（D-A-295）。

背景：`contracts/privacy.yaml` 的 `rules[]` 是 CK-13 脱敏全量扫描的**唯一规则源**——
`openchatctl/privacy.py` 的 `load_rules()` 逐条编译 `rules[].regex`，`scan_text()` 用它扫全仓。
规则一放宽，扫描就少抓一类隐私，而门禁**照常报绿**（因为「没抓到」与「没有」不可区分）。

实测取证（先测后施工）：
- 把「手机号」规则整条改废成 `Z{100}` →
  `test_privacy_release` 的植入样本用例 FAILED（**破坏**会被抓）；
- 但把它**放宽**成少一位的写法 → **11 项隐私测试全 OK**（**弱化抓不到**）。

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
- 不判 `exemptions` 豁免清单的条目（另有 `test_privacy_exemption_expiry_guard`，D-A-296）。

**样本一律运行时拼装**（见 `_join`）：CK-13 扫的是文件正文，若把样本写成完整字面量，
这个测试文件本身就成了「已提交的未脱敏内容」，门禁 fail 4——判据变成新的违规源
（R63 明确「示例数据不是免检区」，此处只能靠拼装让字面量不成立，不申请豁免）。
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

BS = chr(92)  # 反斜杠：路径形态样本按片段拼装，避免在源码里留下可被 CK-13 命中的字面量


def _join(*parts: str) -> str:
    """片段拼接：让完整形态只存在于运行时求值结果里，磁盘上永远是碎片。"""
    return "".join(parts)


def _pem(kind: str) -> str:
    """私钥块样本：头部按片段拼装，磁盘上不存在完整字面量。"""
    return _join("-----BEGIN ", kind, " PRIVATE KEY-----").replace("  ", " ")


PEM_PUBLIC = _join("-----BEGIN ", "PUBLIC", " KEY-----")
PEM_NO_DASH = _join("BEGIN ", "RSA PRIVATE KEY-----")

# 各样本按片段拼装；片段切在规则的关键位置（数字中段 / 路径分隔符 / 引号内值）上。
PHONE_LOCAL = _join("138", "1234", "5678")
PHONE_LOOSE = _join("138", "1234", "567")          # 10 位：放宽下界即误报
PHONE_LONG = _join("138", "1234", "567890")        # 13 位：丢掉前后界即被截断
USER_HOME = _join("C:", BS, "Users", BS)
WORKSPACE = _join("C:", BS, "work", BS)
SECRET_VALUE = _join("s", "k_live_", "9f2c7ab10d43e58b6a21")   # 合成值，非真实凭证
KEY_NAME = _join("api", "_", "key")

# 每条规则：(必须命中的正向样本, [不得被任何规则命中的边界样本])
# 正向样本刻意贴住规则的真实边界；边界样本刻意贴住「放宽一步就会误报」的位置。
PROBES: dict[str, tuple[list[str], list[str]]] = {
    "PEM 私钥块": (
        [_pem("RSA "), _pem("OPENSSH ")],
        # 放宽成只认 BEGIN 就会误报公钥块；去掉前导破折号就会误报纯文本叙述
        [PEM_PUBLIC, PEM_NO_DASH],
    ),
    "手机号": (
        [_join("联系 ", PHONE_LOCAL, " 结束"),
         _join("号码", PHONE_LOCAL, "。")],
        # 放宽下界（少一位）会误报 10 位工单号；丢掉前后界会截断 13 位串
        [_join("工单号 ", PHONE_LOOSE, " 共 10 位"),
         _join("订单 ", PHONE_LONG, " 共 13 位")],
    ),
    "用户目录绝对路径": (
        [_join("logged in ", USER_HOME, "somebody", BS, "Documents", BS, "a.txt")],
        # 规格 10.16.2 的占位写法必须放行（否则脱敏后的文档自己判不通过）
        ["<OCH_DATA_DIR>/notes.txt",
         "占位路径 <OCH_DATA_DIR>/db/openchat.sqlite3"],
    ),
    "内部工作区路径": (
        [_join(WORKSPACE, "openchat", BS, "server", BS, "Main", ".kt")],
        ["<OCH_DATA_DIR>/openchat/server/Main.kt"],
    ),
    "密钥形赋值": (
        [_join(KEY_NAME, ' = "', SECRET_VALUE, '"'),
         _join("password", ": '", SECRET_VALUE, "'")],
        # 放宽长度下界会误报占位符与短串
        [_join(KEY_NAME, ' = "<REDACTED>"'),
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

    def test_probe_samples_are_not_literal_on_disk(self):
        # 自证：本文件正文必须不含任何完整样本，否则测试文件自己会被 CK-13 命中。
        source = Path(__file__).read_text(encoding="utf-8")
        rules = privacy.load_rules(REPO_ROOT)
        hits = privacy.scan_text(source, rules)
        self.assertEqual(
            [], hits,
            f"本测试文件正文出现可被 CK-13 命中的字面量（{hits}）；"
            f"样本必须运行时拼装，否则判据自身成为未脱敏内容"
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
