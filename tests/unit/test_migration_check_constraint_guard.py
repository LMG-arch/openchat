"""封闭守卫：表重建迁移后 CHECK 约束必须仍然真实拦得住非法写（D-A-219）。

动机：M026（message）/ M028（conversation）/ M037（relation_request）三次**表重建**迁移都走
SQLite 官方 `RENAME → CREATE → INSERT…SELECT → DROP` 流程，新 `CREATE TABLE` 里**手工重抄**
全部列定义与 CHECK 约束。漏抄一条 CHECK 就等于**静默删掉一条数据完整性规则**——比丢索引更危险：
索引丢了只是慢，CHECK 丢了会接受非法数据，且事后无法回补。

口径（唯一正确口径，勿改）：**判据必须是「行为探针」，不是文本比对**。

1. CHECK 表达式内部有**嵌套括号**（`(last_seq IS NULL AND last_message_at IS NULL) OR (...)`、
   UUID 的 GLOB 字符类），非贪婪正则 `CHECK\\s*\\((.+?)\\)` 会在第一个内层 `)` 处截断，
   切出的片段永远匹配不上运行库原文 → 全量假阳性（本轮首跑实测产出 8 条假阳性）。
2. 更根本的是「文本相同 ≠ 行为相同」：重抄时可以把 `type IN ('direct')` 写成组合形式
   `type <> 'direct' OR ...`，是**有意放宽**而不是丢失。只有「插非法行会不会被拒」才是真判据。

探针纪律：**每条探针只构造一个违规维度**，其余字段全部合法。否则多条 CHECK 并存时，
首条失败会掩盖其余约束是否真的生效（本轮 `relation_request` 探针首跑即撞上
`requester != recipient`，差点误判）。

负向可验证：`test_guard_detects_missing_check` 用合成迁移建一张**没有 CHECK** 的同结构表，
断言同一批非法写**会被接受**——证明探针有判别力、不是恒真拒绝。
"""

from __future__ import annotations

import sqlite3
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS_DIR = REPO_ROOT / "server" / "persistence-sqlite" / "src" / "main" / "resources" / "migrations"

NOW = "2026-11-17T00:00:00.000Z"


def _uuid(n: int) -> str:
    """合法 UUID v7 字面量（版本位 7、变体位 8），第 n 号便于构造不同主体。"""
    return f"{n:08d}-0000-7000-8000-" + "0" * 12


def _migration_files(directory: Path | None = None) -> list[Path]:
    directory = directory or MIGRATIONS_DIR
    return sorted(directory.glob("M[0-9][0-9][0-9]_*.sql"))


def _apply_all(files: list[Path]) -> sqlite3.Connection:
    connection = sqlite3.connect(":memory:")
    for path in files:
        connection.executescript(path.read_text(encoding="utf-8"))
    return connection


def _assert_rejected(
    testcase: unittest.TestCase,
    connection: sqlite3.Connection,
    label: str,
    statement: str,
    parameters: tuple,
) -> str:
    """断言该写被判据拒绝；返回错误文本用于诊断。"""
    try:
        connection.execute(statement, parameters)
    except sqlite3.IntegrityError as error:
        connection.rollback()
        return str(error)
    connection.rollback()
    testcase.fail(f"{label} 被接受了——对应的 CHECK 约束在迁移后已失效（静默丢失完整性规则）")
    return ""  # pragma: no cover - fail() 已中断


class MigrationCheckConstraintGuardTest(unittest.TestCase):
    """三次表重建后，CHECK 约束必须仍然拦截非法写。"""

    def setUp(self) -> None:
        self.connection = _apply_all(_migration_files())
        self.addCleanup(self.connection.close)
        self.a, self.b = _uuid(1), _uuid(2)

    # ---------- conversation（M028 重建） ----------

    def test_conversation_direct_pair_order_enforced(self):
        """direct 会话必须满足 account_a_id < account_b_id。"""
        text = _assert_rejected(
            self,
            self.connection,
            "conversation: direct 且 a >= b",
            "INSERT INTO conversation VALUES (?, 'direct', ?, ?, ?, NULL, NULL, ?, ?, 1)",
            (_uuid(10), self.b, self.a, self.a, NOW, NOW),
        )
        self.assertIn("CHECK", text.upper())

    def test_conversation_created_by_must_be_participant(self):
        """created_by 必须在双方之内。"""
        _assert_rejected(
            self,
            self.connection,
            "conversation: created_by 不是会话参与者",
            "INSERT INTO conversation VALUES (?, 'direct', ?, ?, ?, NULL, NULL, ?, ?, 1)",
            (_uuid(11), self.a, self.b, _uuid(12), NOW, NOW),
        )

    def test_conversation_last_seq_and_time_pairing(self):
        """last_seq 与 last_message_at 必须同时有值或同时为空。"""
        _assert_rejected(
            self,
            self.connection,
            "conversation: last_seq 有值但 last_message_at 为空",
            "INSERT INTO conversation VALUES (?, 'direct', ?, ?, ?, 5, NULL, ?, ?, 1)",
            (_uuid(13), self.a, self.b, self.a, NOW, NOW),
        )

    # ---------- message（M026 重建） ----------

    def test_message_text_content_must_not_be_blank(self):
        """text 类型正文不得为空白。"""
        _assert_rejected(
            self,
            self.connection,
            "message: text 类型正文全空白",
            "INSERT INTO message VALUES (?, ?, ?, 'text', '   ', 9001, 'sent', 'app', NULL,"
            " NULL, NULL, NULL, ?, ?, 1)",
            (_uuid(20), _uuid(21), self.a, NOW, NOW),
        )

    def test_message_row_version_positive(self):
        """row_version 必须 >= 1。"""
        _assert_rejected(
            self,
            self.connection,
            "message: row_version = 0",
            "INSERT INTO message VALUES (?, ?, ?, 'text', 'x', 9002, 'sent', 'app', NULL,"
            " NULL, NULL, NULL, ?, ?, 0)",
            (_uuid(22), _uuid(21), self.a, NOW, NOW),
        )

    def test_message_type_closed_set(self):
        """type 必须是封闭集（text / image / voice），未登记类型被拒。"""
        text = _assert_rejected(
            self,
            self.connection,
            "message: type='video' 未登记",
            "INSERT INTO message VALUES (?, ?, ?, 'video', 'x', 9003, 'sent', 'app', NULL,"
            " NULL, NULL, NULL, ?, ?, 1)",
            (_uuid(23), _uuid(21), self.a, NOW, NOW),
        )
        self.assertIn("type IN", text)

    def test_message_media_body_must_be_empty(self):
        """image / voice 类型正文必须为空串（媒体经引用段表达，不写正文）。"""
        _assert_rejected(
            self,
            self.connection,
            "message: image 类型正文非空",
            "INSERT INTO message VALUES (?, ?, ?, 'image', '有正文', 9004, 'sent', 'app', NULL,"
            " NULL, NULL, NULL, ?, ?, 1)",
            (_uuid(24), _uuid(21), self.a, NOW, NOW),
        )

    # ---------- relation_request（M037 重建） ----------

    def test_relation_request_resolved_status_requires_timestamp(self):
        """非 pending 状态必须带 resolved_at。"""
        _assert_rejected(
            self,
            self.connection,
            "relation_request: status='accepted' 但 resolved_at 为空",
            "INSERT INTO relation_request VALUES (?, ?, ?, 'accepted', 'hi', 'k1', NULL, ?, ?, 1)",
            (_uuid(30), self.a, self.b, NOW, NOW),
        )

    def test_relation_request_idempotency_key_not_empty(self):
        """幂等键不得为空串。"""
        _assert_rejected(
            self,
            self.connection,
            "relation_request: 空 idempotency_key",
            "INSERT INTO relation_request VALUES (?, ?, ?, 'pending', NULL, '', NULL, ?, ?, 1)",
            (_uuid(31), self.a, self.b, NOW, NOW),
        )

    def test_relation_request_self_request_rejected(self):
        """不得对自己发起好友申请。"""
        _assert_rejected(
            self,
            self.connection,
            "relation_request: 自己申请自己",
            "INSERT INTO relation_request VALUES (?, ?, ?, 'pending', NULL, 'k2', NULL, ?, ?, 1)",
            (_uuid(32), self.a, self.a, NOW, NOW),
        )

    # ---------- 负向自证 ----------

    def test_guard_detects_missing_check(self):
        """负向自证：去掉 CHECK 的同结构表必须**接受**同样的非法写（探针非恒真）。"""
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            (directory / "M001_probe.sql").write_text(
                "CREATE TABLE probe_checked (\n"
                "    id TEXT PRIMARY KEY,\n"
                "    row_version INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)\n"
                ");\n"
                "CREATE TABLE probe_unchecked (\n"
                "    id TEXT PRIMARY KEY,\n"
                "    row_version INTEGER NOT NULL DEFAULT 1\n"
                ");\n",
                encoding="utf-8",
            )
            connection = _apply_all(_migration_files(directory))
            self.addCleanup(connection.close)

            # 有 CHECK：必须被拒
            with self.assertRaises(sqlite3.IntegrityError):
                connection.execute("INSERT INTO probe_checked VALUES ('a', 0)")
            connection.rollback()

            # 无 CHECK：同一条非法写会被接受 —— 证明探针确实有判别力
            connection.execute("INSERT INTO probe_unchecked VALUES ('a', 0)")
            stored = connection.execute(
                "SELECT row_version FROM probe_unchecked WHERE id = 'a'"
            ).fetchone()[0]
            connection.rollback()
            self.assertEqual(0, stored, "无 CHECK 的表应当接受 row_version=0，探针才有判别力")

    def test_probe_targets_actually_exist(self):
        """前置：探针覆盖的三张重建表必须真实存在（防止迁移改名后守卫空转）。"""
        names = {
            row[0]
            for row in self.connection.execute(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'"
            )
        }
        for table in ("conversation", "message", "relation_request"):
            self.assertIn(table, names, f"探针目标表 {table} 不存在——迁移结构已变，守卫需同步")


if __name__ == "__main__":
    unittest.main()
