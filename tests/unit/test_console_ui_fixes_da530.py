"""内置浏览器全链路实测发现的 Web 控制台 3 项 UI 与交互缺陷守卫（D-A-530）。

复现来源：内置浏览器 1280x800 桌面视口实测 http://127.0.0.1:18765/console/#/moderation：
1. 判定不违规（dismiss）后，服务端为满足非空枚举契约回传占位 action=warn，页面未按
   decision === 'resolved' 过滤而展示「已判定不违规（动作 warn）」，误导管理员。
2. 清空理由点击「处置」时直接把空串传给 resolveReportOrAlreadyHandled 抛原生 TypeError，
   页面渲染空白 <code> 与内部函数名「resolveReportOrAlreadyHandled 缺少 reason」。
3. App.vue .content 缺 min-width: 0 且 max-width: 880px 偏窄，ModerationPage 表格无横向
   滚动包装且时间列被挤成每行 1-2 字符竖排、按钮溢出卡片。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
APP_VUE = REPO_ROOT / "web" / "console" / "src" / "App.vue"
MODERATION_VUE = REPO_ROOT / "web" / "console" / "src" / "pages" / "ModerationPage.vue"


class ConsoleUiFixesDa530Test(unittest.TestCase):

    def test_dismiss_does_not_surface_placeholder_action(self) -> None:
        source = MODERATION_VUE.read_text(encoding="utf-8")
        match = re.search(r"async function resolveReport\([\s\S]*?\n\}", source)
        self.assertIsNotNone(match, "ModerationPage.vue 必须定义 resolveReport")
        body = match.group(0)
        self.assertRegex(
            body,
            r"lastResult\.value\s*=\s*\{[\s\S]*?action:\s*[^\n]*(?:decision\s*!==\s*['\"]resolved['\"]|decision\s*===\s*['\"]resolved['\"])",
            "dismissed 决策不得展示服务端响应中的占位 action（否则界面误报「已判定不违规（动作 warn）」）",
        )

    def test_empty_reason_validates_before_calling_helper_and_guards_code_badge(self) -> None:
        source = MODERATION_VUE.read_text(encoding="utf-8")
        match = re.search(r"async function resolveReport\([\s\S]*?\n\}", source)
        self.assertIsNotNone(match)
        body = match.group(0)
        self.assertRegex(
            body,
            r"CLIENT-INPUT",
            "resolveReport 必须在调用 resolveReportOrAlreadyHandled 前拦截空理由并给出 CLIENT-INPUT 友好提示",
        )
        self.assertRegex(
            source,
            r"v-if=['\"]resolveError\.code['\"]",
            "resolveError.code 缺失时不得渲染空白 <code> 标签",
        )

    def test_console_layout_prevents_table_overflow_and_column_collapse(self) -> None:
        app_css = APP_VUE.read_text(encoding="utf-8")
        content_match = re.search(r"\.content\s*\{[^}]+\}", app_css)
        self.assertIsNotNone(content_match, "App.vue 必须定义 .content 样式")
        content_rule = content_match.group(0)
        self.assertIn("min-width: 0", content_rule, "flex 子项 .content 必须设置 min-width: 0 防止宽表格破坏布局")
        max_w = re.search(r"max-width:\s*(\d+)px", content_rule)
        self.assertIsNotNone(max_w)
        self.assertGreaterEqual(int(max_w.group(1)), 1100, ".content max-width 应至少 1100px 以容纳 6 列审核队列")

        mod_src = MODERATION_VUE.read_text(encoding="utf-8")
        self.assertIn('class="queue-wrap"', mod_src, "举报队列表格必须包裹在 .queue-wrap 横向滚动容器中")
        self.assertRegex(mod_src, r"\.queue-wrap\s*\{[^}]*overflow-x:\s*auto", ".queue-wrap 必须开启 overflow-x: auto")
        self.assertRegex(mod_src, r"\.queue\s+\.time\s*\{[^}]*white-space:\s*nowrap", "创建时间列必须禁止逐字竖排折行")


if __name__ == "__main__":
    unittest.main()
