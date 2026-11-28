"""媒体批次（图片 / 语音）在切会话、切号、登出时必须被取消并清空（D-A-360 回归面）。

`AppViewModel` 的图片 / 语音批次**没有**用请求令牌守卫回写：它们靠两条机械约束保证
上一会话 / 上一账号的结果不会写进当前界面：

1. 批次句柄保存在 `imageUploadJob` / `voiceUploadJob`，`cancelMediaSendJobs()` 同时
   `cancel()` 两个句柄并置空；
2. `resetTransientState()`（切号 / 登出）与 `openChat()`（切会话）都先
   `cancelMediaSendJobs()`，再清空 `imageUploads` / `voiceUpload` / `uploadingImages`
   / `voiceSending` / `sending`，并取消录音计时 `voiceTickJob`。

协程取消是协作式的：句柄若被新批次覆盖却没先取消旧批次，旧批次会在下一次挂起点之前
继续 `_state.update`，把旧会话的 `UploadState` / 出站行写进新界面。这条路径此前没有
任何结构判据（D-A-382 的令牌守卫只覆盖 `*Token`，管不到 Job 句柄），因此补此守卫：

- `cancelMediaSendJobs()` 必须取消并置空两个句柄；
- `resetTransientState()` / `openChat()` 必须调用 `cancelMediaSendJobs()`、取消
  `voiceTickJob`，并清空上述媒体状态字段；
- 两个批次的 `finally` 只在「句柄仍指向本协程」时才置空（身份判断），否则会把新批次的
  句柄抹掉，使新批次不可取消；
- 解析前剥离注释，注释掉的调用不算数；
- 纯函数负向自证：漏取消、漏清空、只写注释、句柄被无条件置空均须判红。

只读源码，不改任何实现；零路由 / 字段 / 错误码 / 事件 / 迁移 / 契约改动。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
VIEW_MODEL = (
    REPO_ROOT
    / "client"
    / "android"
    / "src"
    / "main"
    / "kotlin"
    / "openchat"
    / "client"
    / "android"
    / "ui"
    / "AppViewModel.kt"
)

SIGNATURES: dict[str, re.Pattern[str]] = {
    "cancelMediaSendJobs": re.compile(
        r"private\s+fun\s+cancelMediaSendJobs\s*\(\s*\)\s*\{"
    ),
    "resetTransientState": re.compile(
        r"private\s+fun\s+resetTransientState\s*\(\s*\)\s*\{"
    ),
    "openChat": re.compile(
        r"fun\s+openChat\s*\(\s*conversation\s*:\s*ConversationSummary\s*\)\s*\{"
    ),
    "sendPickedImages": re.compile(r"fun\s+sendPickedImages\s*\(\s*\)\s*\{"),
    "sendRecordedVoice": re.compile(r"fun\s+sendRecordedVoice\s*\(\s*\)\s*\{"),
}

# 每个函数体必须同时出现的片段（比较前统一去空白）。
REQUIRED: dict[str, tuple[str, ...]] = {
    "cancelMediaSendJobs": (
        "imageUploadJob?.cancel()",
        "imageUploadJob = null",
        "voiceUploadJob?.cancel()",
        "voiceUploadJob = null",
    ),
    "resetTransientState": (
        "cancelMediaSendJobs()",
        "voiceTickJob?.cancel()",
        "imageUploads = emptyMap()",
        "uploadingImages = false",
        "voiceUpload = null",
        "voiceSending = false",
        "sending = false",
    ),
    "openChat": (
        "cancelMediaSendJobs()",
        "voiceTickJob?.cancel()",
        "imageUploads = emptyMap()",
        "uploadingImages = false",
        "voiceUpload = null",
        "voiceSending = false",
        "sending = false",
    ),
    # 批次 finally 必须做身份判断，否则旧批次会抹掉新批次句柄。
    "sendPickedImages": (
        "imageUploadJob = job",
        "if (imageUploadJob === coroutineContext[Job]) imageUploadJob = null",
    ),
    "sendRecordedVoice": (
        "voiceUploadJob = job",
        "if (voiceUploadJob === self) voiceUploadJob = null",
    ),
}


def strip_comments(source: str) -> str:
    """移除 `//` 行注释与 `/* */` 块注释。"""
    without_block = re.sub(r"/\*.*?\*/", "", source, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", without_block)


def normalize(text: str) -> str:
    """去掉全部空白，便于跨换行 / 缩进做片段匹配。"""
    return re.sub(r"\s+", "", text)


def function_body(source: str, name: str) -> str | None:
    """按花括号配对返回 `name` 对应函数的函数体；未找到返回 None。"""
    stripped = strip_comments(source)
    pattern = SIGNATURES[name]
    match = pattern.search(stripped)
    if match is None:
        return None
    depth = 1
    start = match.end()
    for index in range(start, len(stripped)):
        char = stripped[index]
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return stripped[start:index]
    return None


def missing_media_reset(source: str) -> list[str]:
    """纯函数：返回「函数名:缺失片段」清单；函数缺失本身也判红。"""
    missing: list[str] = []
    for name, fragments in REQUIRED.items():
        body = function_body(source, name)
        if body is None:
            missing.append(f"{name}:<函数未找到>")
            continue
        normalized_body = normalize(body)
        for fragment in fragments:
            if normalize(fragment) not in normalized_body:
                missing.append(f"{name}:{fragment}")
    return missing


class AndroidMediaResetGuardTest(unittest.TestCase):
    def test_live_media_jobs_are_cancelled_and_cleared(self) -> None:
        source = VIEW_MODEL.read_text(encoding="utf-8")
        missing = missing_media_reset(source)
        self.assertEqual([], missing, "媒体批次取消 / 清空缺失：" + "; ".join(missing))

    def test_guard_is_live_and_non_trivial(self) -> None:
        source = VIEW_MODEL.read_text(encoding="utf-8")
        for name in SIGNATURES:
            body = function_body(source, name)
            self.assertIsNotNone(body, f"{name} 未找到，判据会恒真")
            assert body is not None
            self.assertGreater(len(body), 40, f"{name} 函数体异常短，疑似解析失败")

    def test_pure_function_negative_self_check(self) -> None:
        incomplete = """
        class FakeViewModel {
            private var imageUploadJob: Job? = null
            private var voiceUploadJob: Job? = null
            private var voiceTickJob: Job? = null
            private fun cancelMediaSendJobs() {
                imageUploadJob?.cancel()
                imageUploadJob = null
                // voiceUploadJob?.cancel()
                voiceUploadJob = null
            }
            private fun resetTransientState() {
                // cancelMediaSendJobs()
                imageUploads = emptyMap()
                voiceUpload = null
            }
            fun openChat(conversation: ConversationSummary) {
                cancelMediaSendJobs()
                voiceTickJob?.cancel()
                imageUploads = emptyMap()
                uploadingImages = false
                voiceUpload = null
                voiceSending = false
                sending = false
            }
            fun sendPickedImages() {
                val job = scope.launch { }
                imageUploadJob = job
                job.start()
            }
            fun sendRecordedVoice() {
                val job = scope.launch { }
                voiceUploadJob = job
                job.start()
            }
        }
        """
        missing = missing_media_reset(incomplete)
        # 注释掉的 voiceUploadJob?.cancel() 与 reset 里的 cancelMediaSendJobs() 都不算数；
        # 两个批次缺少身份判断的 finally 分支也必须点名。
        self.assertIn("cancelMediaSendJobs:voiceUploadJob?.cancel()", missing)
        self.assertIn("resetTransientState:cancelMediaSendJobs()", missing)
        self.assertIn("resetTransientState:uploadingImages = false", missing)
        self.assertIn(
            "sendPickedImages:if (imageUploadJob === coroutineContext[Job]) imageUploadJob = null",
            missing,
        )
        self.assertIn(
            "sendRecordedVoice:if (voiceUploadJob === self) voiceUploadJob = null", missing
        )
        # 已完整实现的 openChat 不应点名。
        self.assertFalse([item for item in missing if item.startswith("openChat:")])

        absent = "class FakeViewModel { }"
        self.assertEqual(len(REQUIRED), len(missing_media_reset(absent)))

        complete = """
        class FakeViewModel {
            private fun cancelMediaSendJobs() {
                imageUploadJob?.cancel()
                imageUploadJob = null
                voiceUploadJob?.cancel()
                voiceUploadJob = null
            }
            private fun resetTransientState() {
                cancelMediaSendJobs()
                voiceTickJob?.cancel()
                imageUploads = emptyMap()
                uploadingImages = false
                voiceUpload = null
                voiceSending = false
                sending = false
            }
            fun openChat(conversation: ConversationSummary) {
                cancelMediaSendJobs()
                voiceTickJob?.cancel()
                imageUploads = emptyMap()
                uploadingImages = false
                voiceUpload = null
                voiceSending = false
                sending = false
            }
            fun sendPickedImages() {
                imageUploadJob = job
                if (imageUploadJob === coroutineContext[Job]) imageUploadJob = null
            }
            fun sendRecordedVoice() {
                voiceUploadJob = job
                if (voiceUploadJob === self) voiceUploadJob = null
            }
        }
        """
        self.assertEqual([], missing_media_reset(complete))


if __name__ == "__main__":
    unittest.main()
