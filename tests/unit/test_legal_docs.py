"""T-P8-06 法务 / 运营文档机械化守卫。

计划书 7.9 第 416 行 DoD：隐私政策、用户协议、Agent 服务规则、内容治理规则、
服务器运营者隐私模板，且**明确声明非端到端加密与服务器运营者可接触范围**。

本守卫只校验「文档是否真实写了这些判据」，不校验法律意见本身；任何判据都不放宽。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
LEGAL = REPO_ROOT / "docs" / "legal"

DOCS = {
    "privacy": LEGAL / "privacy-policy.md",
    "agreement": LEGAL / "user-agreement.md",
    "agent": LEGAL / "agent-service-rules.md",
    "governance": LEGAL / "content-governance-rules.md",
    "template": LEGAL / "server-operator-privacy-template.md",
    "index": LEGAL / "README.md",
}

# 拆开写，避免守卫自身的源码成为「含私钥块」的负例误报
PEM_HEADER = "-----BEGIN " + "PRIVATE KEY-----"
PHONE_RE = re.compile(r"(?<![0-9])1[3-9][0-9]{9}(?![0-9])")
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}")
USER_PATH_RE = re.compile(r"[Cc]:\\\\Users\\\\")
HANGING_PHRASES = ("待用户裁决", "待用户环境裁决", "等用户确认", "等待用户确认")


class LegalDocsTest(unittest.TestCase):
    def setUp(self):
        for key, path in DOCS.items():
            self.assertTrue(path.exists(), f"缺交付物 {path.relative_to(REPO_ROOT)}")
        self.text = {
            key: path.read_text(encoding="utf-8") for key, path in DOCS.items()
        }

    def test_all_documents_are_substantive(self):
        # 五份交付物 + 索引都必须有实际内容，禁止空壳 / 占位文件
        for key, text in self.text.items():
            self.assertGreater(len(text), 1200, f"{key} 文档过短，疑似桩文档")
            self.assertIn("0.1.0", text, f"{key} 未标注版本")

    def test_privacy_declares_non_e2e_and_operator_access_scope(self):
        text = self.text["privacy"]
        # DoD 第 1 判据：明确声明非端到端加密，禁止正面宣称
        for anchor in (
            "不提供端到端加密",
            "不得被宣称为端到端加密",
            "TLS 在服务器侧终止",
        ):
            self.assertIn(anchor, text, f"隐私政策缺非端到端加密声明: {anchor}")
        # DoD 第 2 判据：服务器运营者可接触范围
        for anchor in (
            "每个实例的服务器运营者",
            "是其所托管数据的控制者",
            "技术上可以接触",
            "主数据库中的业务行",
            "媒体目录中的原图 / 语音文件",
            "全量备份包",
            "审计日志",
            "只存摘要 / 派生值",
        ):
            self.assertIn(anchor, text, f"隐私政策缺运营者可接触范围: {anchor}")

    def test_privacy_relay_visibility_and_prelogin_notice(self):
        text = self.text["privacy"]
        for anchor in (
            "中继不读取业务明文",
            "连接元数据",
            "流量",
            "时间",
            "登录前明确提示",
            "不建立人格记忆库",
            "不实现跨服务器联邦",
            "24 小时",
            "不可恢复",
        ):
            self.assertIn(anchor, text, f"隐私政策缺判据: {anchor}")

    def test_user_agreement_covers_identity_lifecycle_and_no_federation(self):
        text = self.text["agreement"]
        for anchor in (
            "一号一主体",
            "Agent 凭证只能代表其绑定账号行事",
            "离线 / 隐身只影响在线可见性与推送行为",
            "注销不可恢复",
            "不支持跨服务器联邦",
            "封禁会即时吊销",
            "不冒充账号",
            "同一套",
        ):
            self.assertIn(anchor, text, f"用户协议缺判据: {anchor}")

    def test_agent_rules_cover_parity_events_and_deletion(self):
        text = self.text["agent"]
        for anchor in (
            "自助注册",
            "只存 SHA-256 摘要",
            "一键停用",
            "能力对等",
            "不对 Agent 设置与真人不同的资源阈值",
            "event_id",
            "至少一次",
            "防重放窗口",
            "不设群内 AI 发言上限",
            "不自动阻断 AI—AI 对话链",
            "OCH-5001",
            "OCH-3003",
            "FR-STS-003",
            "24 小时",
            "接入建议，不是平台强制规则",
        ):
            self.assertIn(anchor, text, f"Agent 服务规则缺判据: {anchor}")

    def test_governance_rules_cover_four_combinations_and_actions(self):
        text = self.text["governance"]
        for anchor in (
            "真人↔真人",
            "真人↔AI",
            "AI↔真人",
            "AI↔AI",
            "spam",
            "harassment",
            "illegal",
            "impersonation",
            "other",
            "warn",
            "remove_content",
            "mute",
            "suspend",
            "ban",
            "不冒充账号",
            "只追加",
            "不解析情绪",
            "不建立人格记忆库",
            "不因消息内容自动封号",
            "屏蔽是**方向性**的",
            "OCH-3001",
            "OCH-3004",
        ):
            self.assertIn(anchor, text, f"内容治理规则缺判据: {anchor}")

    def test_operator_template_is_fillable_and_has_release_checklist(self):
        text = self.text["template"]
        for anchor in (
            "<运营者名称>",
            "<OCH_DATA_DIR 实际值>",
            "<司法辖区>",
            "登录前提示（必填，逐字发布于登录页）",
            "发布前检查清单",
            "无遗留占位符",
            "未出现「端到端加密」的正面宣称",
            "环境变量 `SECURITY_CONTACT`",
            "不得在商店页、登录页或营销材料中宣称端到端加密",
        ):
            self.assertIn(anchor, text, f"运营者隐私模板缺判据: {anchor}")

    def test_no_real_contact_secrets_or_private_paths(self):
        for key, text in self.text.items():
            self.assertNotIn(PEM_HEADER, text, f"{key} 含 PEM 私钥块")
            self.assertIsNone(PHONE_RE.search(text), f"{key} 含疑似手机号")
            self.assertIsNone(EMAIL_RE.search(text), f"{key} 含疑似真实邮箱")
            self.assertIsNone(USER_PATH_RE.search(text), f"{key} 含用户目录绝对路径")
            for phrase in HANGING_PHRASES:
                self.assertNotIn(phrase, text, f"{key} 含悬置措辞: {phrase}")

    def test_relative_links_and_backticked_doc_paths_resolve(self):
        link_re = re.compile(r"\]\(([^)#]+\.md)(?:#[^)]*)?\)")
        path_re = re.compile(r"`(docs/[A-Za-z0-9_./\-]+\.md)`")
        for key, path in DOCS.items():
            text = self.text[key]
            for target in link_re.findall(text):
                if target.startswith(("http://", "https://")):
                    continue
                resolved = (path.parent / target).resolve()
                self.assertTrue(
                    resolved.exists(),
                    f"{key} 的相对链接失效: {target}",
                )
            for target in path_re.findall(text):
                self.assertTrue(
                    (REPO_ROOT / target).exists(),
                    f"{key} 引用的文档不存在: {target}",
                )

    def test_index_lists_every_deliverable(self):
        index = self.text["index"]
        for name in (
            "privacy-policy.md",
            "user-agreement.md",
            "agent-service-rules.md",
            "content-governance-rules.md",
            "server-operator-privacy-template.md",
        ):
            self.assertIn(name, index, f"索引未收录 {name}")


if __name__ == "__main__":
    unittest.main()
