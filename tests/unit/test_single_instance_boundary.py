"""T-P8-07 单实例边界说明机械化守卫。

计划书 7.9 第 417 行 DoD：开发者文档必须**明确首版不支持跨服**，并**列出后续新增联邦需重评范围**。
本守卫把规格 10.6 的四段（硬边界 / 保留扩展点 / 后续重评 / 与中继关系）逐条固定为可机械检查的锚点，
同时校验文档声明与仓库事实一致（无跨服路由）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DOC = REPO_ROOT / "docs" / "single-instance-boundary.md"
INDEX_DOCS = (
    REPO_ROOT / "README.md",
    REPO_ROOT / "docs" / "api" / "index.md",
    REPO_ROOT / "docs" / "agent-guide.md",
)

PEM_HEADER = "-----BEGIN " + "PRIVATE KEY-----"
PHONE_RE = re.compile(r"(?<![0-9])1[3-9][0-9]{9}(?![0-9])")
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}")
USER_PATH_RE = re.compile(r"[Cc]:\\\\Users\\\\")
HANGING_PHRASES = ("待用户裁决", "待用户环境裁决", "等用户确认", "等待用户确认")


class SingleInstanceBoundaryTest(unittest.TestCase):
    def setUp(self):
        self.assertTrue(DOC.exists(), "缺交付物 docs/single-instance-boundary.md")
        self.text = DOC.read_text(encoding="utf-8")

    def test_document_is_substantive(self):
        self.assertGreater(len(self.text), 3000, "边界文档过短，疑似桩文档")
        self.assertIn("0.1.0", self.text)
        self.assertIn("规格 10.6", self.text)

    def test_hard_boundary_is_explicit(self):
        for anchor in (
            "首版不实现跨服务器联邦",
            "一个完整、独立、自洽的社交 universe",
            "唯一权威来源",
            "多服务器配置只是连接切换",
            "群成员、好友申请目标、动态指定受众与邀请链接解析结果必须都属于",
            "GET /api/server/v1/metadata",
            "联邦能力：未启用",
            "OCH-3003",
            "不得静默忽略",
            "不得降级为本地模糊匹配",
            "不是联邦开关",
            "跨服好友、跨服消息、跨服动态",
        ):
            self.assertIn(anchor, self.text, f"硬边界缺判据: {anchor}")

    def test_retained_extension_points_are_listed(self):
        for anchor in (
            "本地账号 ID + 稳定服务器 ID",
            "证书指纹",
            "ServerIdentity",
            "RelayEndpoint",
            "事件信封",
            "统一账号模型",
            "remote_server_id",
            "FederatedServer",
            "FederationMessage",
            "不预留半成品表或半成品路由",
        ):
            self.assertIn(anchor, self.text, f"扩展点缺判据: {anchor}")

    def test_future_federation_review_scope_covers_all_five_areas(self):
        for anchor in (
            "跨服身份解析",
            "服务器签名与密钥轮换",
            "白名单与封禁策略",
            "跨服好友申请",
            "跨服群成员",
            "跨服消息与撤回",
            "跨服动态受众与互动",
            "跨服媒体",
            "跨服事件去重",
            "顺序游标",
            "补拉",
            "死信",
            "离线队列",
            "版本协商",
            "隐私提示",
            "数据接收方",
            "跨服举报归属",
            "远端副本不可承诺",
            "新版本需求重新评审",
            "数据字典",
            "权限矩阵",
            "验收用例",
            "不得在 v1.1.3 静默加入",
        ):
            self.assertIn(anchor, self.text, f"后续联邦重评范围缺判据: {anchor}")

    def test_relay_is_not_federation(self):
        for anchor in (
            "中继不是联邦",
            "不改变单实例边界",
            "中继不是权威来源",
            "停用中继不影响核心业务",
            "地址可变、身份不变",
        ):
            self.assertIn(anchor, self.text, f"中继口径缺判据: {anchor}")

    def test_document_matches_repository_facts(self):
        allowlist = (REPO_ROOT / "contracts" / "routes.allowlist.yaml").read_text(
            encoding="utf-8"
        )
        self.assertNotIn("/api/federation", allowlist, "白名单出现未登记的跨服路由")
        for openapi in (REPO_ROOT / "contracts" / "openapi").glob("*.yaml"):
            text = openapi.read_text(encoding="utf-8")
            self.assertNotIn(
                "/api/federation",
                text,
                f"{openapi.name} 出现跨服业务路径",
            )

    def test_cross_references_resolve(self):
        link_re = re.compile(r"\]\(([^)#]+\.md)(?:#[^)]*)?\)")
        path_re = re.compile(r"`(docs/[A-Za-z0-9_./\-]+\.md)`")
        for target in link_re.findall(self.text):
            if target.startswith(("http://", "https://")):
                continue
            self.assertTrue(
                (DOC.parent / target).resolve().exists(),
                f"边界文档相对链接失效: {target}",
            )
        for target in path_re.findall(self.text):
            self.assertTrue(
                (REPO_ROOT / target).exists(),
                f"边界文档引用的文档不存在: {target}",
            )

    def test_indexes_link_to_boundary_document(self):
        for path in INDEX_DOCS:
            text = path.read_text(encoding="utf-8")
            self.assertIn(
                "single-instance-boundary.md",
                text,
                f"{path.relative_to(REPO_ROOT)} 未交叉引用单实例边界说明",
            )

    def test_no_privacy_or_hanging_placeholders(self):
        self.assertNotIn(PEM_HEADER, self.text)
        self.assertIsNone(PHONE_RE.search(self.text), "含疑似手机号")
        self.assertIsNone(EMAIL_RE.search(self.text), "含疑似真实邮箱")
        self.assertIsNone(USER_PATH_RE.search(self.text), "含用户目录绝对路径")
        for phrase in HANGING_PHRASES:
            self.assertNotIn(phrase, self.text, f"含悬置措辞: {phrase}")


if __name__ == "__main__":
    unittest.main()
