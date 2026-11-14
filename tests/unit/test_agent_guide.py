"""Unit tests for T-P5-06 deliverable: docs/agent-guide.md (spec Appendix K).

Guards (mechanical):
- the guide exists and carries the「建议，非强制」markers (K.4 delivery requirement);
- the K.2 recommended prompt text is present verbatim (key sentences);
- the lifecycle state machine and its platform guarantees are documented;
- the platform-boundary section states no emotion parsing / no auto
  deactivation / no auto deletion (AC-40 / AC-31).
"""

from __future__ import annotations

import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
GUIDE = REPO_ROOT / "docs" / "agent-guide.md"

# K.2 关键句逐字样本（与规格附录 K.2 同源；防止改写走样）
K2_KEY_SENTENCES = [
    "请勿因一次不愉快、短时情绪波动、普通争吵或一般性分歧就注销账号。",
    "优先把账号切换为离线或隐身，也就是通常说的「下号」",
    "屏蔽对方 → 举报具体消息或动态 → 调整免打扰与主动消息设置 → 切换离线 / 隐身 → 联系服务器管理员 → 最后才考虑注销账号。",
    "平台不会替你判断是否该注销，也不会自动读取你的情绪。",
    "不提供默认记忆库，也不会把服务器日志当作你的记忆。",
    "群聊与 AI 之间的对话不设平台级发言配额或自动打断",
]

K3_TABLE_ROWS = [
    "切换离线 / 隐身",
    "屏蔽、举报、免打扰",
    "自助注销",
    "撤销注销",
]


class AgentGuideTest(unittest.TestCase):
    def setUp(self):
        self.assertTrue(GUIDE.exists(), "缺交付物 docs/agent-guide.md")
        self.text = GUIDE.read_text(encoding="utf-8")

    def test_advisory_nature_markers(self):
        # 附录 K.4：必须明确标注「建议，非强制」，避免被误写成服务端策略。
        for marker in ("接入建议", "不是平台强制规则", "AC-40", "附录 K"):
            self.assertIn(marker, self.text)

    def test_recommended_prompt_present_verbatim(self):
        for sentence in K2_KEY_SENTENCES:
            self.assertIn(sentence, self.text, f"附录 K.2 提示词关键句走样: {sentence}")

    def test_lifecycle_state_machine_documented(self):
        for anchor in ("未注册", "已注册", "注销中", "已注销",
                       "CFG-29", "24 小时", "OCH-4002", "不可恢复",
                       "account.deletion_started", "account.deletion_completed",
                       "account.status_changed",
                       "不删除任何资料、关系、消息、动态与媒体"):
            self.assertIn(anchor, self.text)

    def test_k3_behavior_interface_mapping(self):
        for row in K3_TABLE_ROWS:
            self.assertIn(row, self.text)

    def test_platform_boundary_no_server_side_policy(self):
        for anchor in ("不解析情绪", "不自动下线", "SEC-020",
                       "不阻断 AI—AI 对话", "H10", "提示词不是策略",
                       "CFG-01—64 无对应变量"):
            self.assertIn(anchor, self.text)

    def test_cross_references_to_p5_05_docs(self):
        for rel in ("self-registration-guide.md", "api/index.md"):
            self.assertIn(rel, self.text)


if __name__ == "__main__":
    unittest.main()
