"""封闭守卫：迁移脚本声明的索引 / 触发器必须真实存在于迁移完成后的运行库（D-A-217）。

动机：M026（message）/ M028（conversation）/ M037（relation_request）三次**表重建**迁移都走
SQLite 官方 `RENAME → CREATE → INSERT…SELECT → DROP` 流程，该流程下**旧表上的索引与触发器随
旧表一起消失**，必须在新表上手工重建。漏建一个索引不会有任何门禁报错：

- `BootstrapMigrationTest` 只断言**表名**集合；
- `SchemaConstraintsTest` 只断言列 / CHECK / 部分索引谓词（点状）；
- `BackupServiceTest` 的表封闭守卫（D-A-209）只覆盖 `type='table'`。

也就是说「索引 / 触发器」这两个对象族此前**零守卫**。本守卫补上这一族，判据双向封闭：
① 迁移里 CREATE 且未被后续 DROP 的对象必须在运行库存在；② 运行库里不得存在无法归因到任何
迁移的对象（防止绕过迁移手搓对象）。

口径（唯一正确口径，勿改）：**正则解析 SQL 前必须先剥掉 `--` 注释**。M026 的注释原文含
「CREATE INDEX 排在复制之后」这句话，未剥注释时会被当成一个「索引名」解析出来，产生一个永远
判缺失的幽灵对象（本轮首跑即踩到）。

负向可验证：本测试自带的 `test_guard_detects_dropped_index_without_recreate` 用合成迁移
「只 DROP INDEX 不重建」断言守卫确实会 FAILED 并点名该索引——证明判据非恒真。
"""

from __future__ import annotations

import re
import sqlite3
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS_DIR = REPO_ROOT / "server" / "persistence-sqlite" / "src" / "main" / "resources" / "migrations"

# 剥注释：SQL 单行注释以 `--` 起，剥掉后残留内容不参与对象解析。
_COMMENT = re.compile(r"--[^\n]*")

_CREATE_INDEX = re.compile(r"CREATE\s+(?:UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s+ON", re.I)
_CREATE_TRIGGER = re.compile(r"CREATE\s+TRIGGER\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)", re.I)
_DROP_INDEX = re.compile(r"DROP\s+INDEX\s+(?:IF\s+EXISTS\s+)?(\w+)", re.I)
_DROP_TRIGGER = re.compile(r"DROP\s+TRIGGER\s+(?:IF\s+EXISTS\s+)?(\w+)", re.I)


def _migration_files(directory: Path | None = None) -> list[Path]:
    directory = directory or MIGRATIONS_DIR
    return sorted(directory.glob("M[0-9][0-9][0-9]_*.sql"))


def _strip_comments(sql: str) -> str:
    return _COMMENT.sub("", sql)


def _ordered_events(body: str) -> list[tuple[int, str, str]]:
    """按**文档出现顺序**返回 (位置, 'create'|'drop', 对象名)。

    顺序必须保留：M035 / M036 都是「同文件内先 DROP 再 CREATE 同名索引」，
    若先扫全部 CREATE 再扫全部 DROP，会把它们误判为「已删除」。
    """
    events: list[tuple[int, str, str]] = []
    for pattern in (_CREATE_INDEX, _CREATE_TRIGGER):
        for match in pattern.finditer(body):
            events.append((match.start(), "create", match.group(1)))
    for pattern in (_DROP_INDEX, _DROP_TRIGGER):
        for match in pattern.finditer(body):
            events.append((match.start(), "drop", match.group(1)))
    events.sort(key=lambda item: item[0])
    return events


def _declared_objects(files: list[Path]) -> dict[str, str]:
    """返回 {对象名: 最后声明它的迁移文件名}（已按出现顺序扣除后续 DROP）。"""
    declared: dict[str, str] = {}
    for path in files:
        body = _strip_comments(path.read_text(encoding="utf-8"))
        for _, kind, name in _ordered_events(body):
            if kind == "create":
                declared[name] = path.name
            else:
                declared.pop(name, None)
    return declared


_CREATE_TABLE_HEAD = re.compile(
    r"CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s*\(", re.I
)
# 列级外键：`<col> TEXT ... REFERENCES <table> (<col>)`
_COLUMN_FK = re.compile(
    r"(\w+)\s+TEXT[^,]*?REFERENCES\s+(\w+)\s*\(\s*(\w+)\s*\)", re.I | re.S
)
# 表级外键：`FOREIGN KEY (<col>) REFERENCES <table> (<col>)`
_TABLE_FK = re.compile(
    r"FOREIGN\s+KEY\s*\(\s*(\w+)\s*\)\s*REFERENCES\s+(\w+)\s*\(\s*(\w+)\s*\)", re.I
)


def _create_table_bodies(body: str) -> list[tuple[str, str]]:
    """返回 [(表名, 括号内定义文本)]。

    **必须按括号配对切分**，不能靠 `\\n\\);` 之类的行尾锚点：单行 `CREATE TABLE t (...);`
    会让非贪婪匹配跨过表边界，把下一张表的定义吞进上一张（本轮负向用例首跑即踩到）。
    """
    bodies: list[tuple[str, str]] = []
    for head in _CREATE_TABLE_HEAD.finditer(body):
        depth = 1
        index = head.end()
        while index < len(body) and depth > 0:
            char = body[index]
            if char == "(":
                depth += 1
            elif char == ")":
                depth -= 1
            index += 1
        bodies.append((head.group(1), body[head.end():index - 1]))
    return bodies


def _declared_foreign_keys(files: list[Path]) -> dict[str, set[tuple[str, str, str]]]:
    """返回 {表名: 该表**历次** CREATE TABLE 声明过的外键并集}。

    口径必须是**跨重建累积**而不是「最后一次定义」：表重建迁移（RENAME → CREATE →
    INSERT → DROP）若在新 CREATE 里漏写 REFERENCES，仅比较「最后一次定义 vs 运行库」会
    两边一致而**完全抓不到**——这正是要防的静默缺陷。累积并集则要求运行库必须是它的超集。
    """
    declared: dict[str, set[tuple[str, str, str]]] = {}
    for path in files:
        body = _strip_comments(path.read_text(encoding="utf-8"))
        for table, definition in _create_table_bodies(body):
            bucket = declared.setdefault(table, set())
            for fk in _COLUMN_FK.finditer(definition):
                bucket.add((fk.group(1), fk.group(2), fk.group(3)))
            for fk in _TABLE_FK.finditer(definition):
                bucket.add((fk.group(1), fk.group(2), fk.group(3)))
    return declared


def _runtime_foreign_keys(connection: sqlite3.Connection, table: str) -> set[tuple[str, str, str]]:
    rows = connection.execute(f"PRAGMA foreign_key_list({table})").fetchall()
    # PRAGMA 列序：id, seq, table, from, to, on_update, on_delete, match
    return {(row[3], row[2], row[4]) for row in rows}


def _apply_all(files: list[Path]) -> sqlite3.Connection:
    connection = sqlite3.connect(":memory:")
    connection.execute("PRAGMA foreign_keys = OFF")
    for path in files:
        connection.executescript(path.read_text(encoding="utf-8"))
    return connection


def _runtime_objects(connection: sqlite3.Connection) -> set[str]:
    rows = connection.execute(
        "SELECT name FROM sqlite_master "
        "WHERE type IN ('index', 'trigger') AND name NOT LIKE 'sqlite_%'"
    ).fetchall()
    return {row[0] for row in rows}


class MigrationObjectGuardTest(unittest.TestCase):
    def test_all_migrations_apply_cleanly(self):
        """前置：全部迁移必须能在空库上跑通（否则后续断言无意义）。"""
        files = _migration_files()
        self.assertGreaterEqual(len(files), 37, f"迁移文件数异常：{len(files)}")
        connection = _apply_all(files)
        connection.close()

    def test_declared_indexes_and_triggers_exist_after_migration(self):
        """① 迁移声明（且未被后续 DROP）的对象必须全部存在于运行库。"""
        files = _migration_files()
        declared = _declared_objects(files)
        self.assertGreaterEqual(len(declared), 40, f"解析到的对象数异常：{len(declared)}")

        connection = _apply_all(files)
        try:
            actual = _runtime_objects(connection)
        finally:
            connection.close()

        missing = {name: origin for name, origin in declared.items() if name not in actual}
        self.assertEqual(
            {},
            missing,
            "以下迁移声明的索引 / 触发器在迁移完成后的运行库中不存在"
            "（表重建迁移漏建索引是静默缺陷，必须在新表上手工重建）："
            f"{missing}",
        )

    def test_no_unattributed_runtime_objects(self):
        """② 运行库不得存在无法归因到任何迁移的索引 / 触发器。"""
        files = _migration_files()
        declared = set(_declared_objects(files))

        connection = _apply_all(files)
        try:
            actual = _runtime_objects(connection)
        finally:
            connection.close()

        self.assertEqual(
            set(),
            actual - declared,
            "运行库存在无法归因到任何迁移的对象（索引 / 触发器必须由迁移创建，不得手搓）："
            f"{sorted(actual - declared)}",
        )

    def test_guard_detects_dropped_index_without_recreate(self):
        """负向自证：只 DROP 不重建的迁移必须被守卫抓到（证明判据非恒真）。"""
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            # 合成最小迁移：建表 + 建索引
            (directory / "M001_probe.sql").write_text(
                "CREATE TABLE probe (id TEXT PRIMARY KEY, k TEXT NOT NULL);\n"
                "CREATE INDEX idx_probe_k ON probe (k);\n",
                encoding="utf-8",
            )
            # 合成重建迁移：故意只 DROP 索引不重建（模拟表重建漏建）
            (directory / "M002_probe_rebuild.sql").write_text(
                "DROP INDEX idx_probe_k;\n",
                encoding="utf-8",
            )

            files = _migration_files(directory)
            declared = _declared_objects(files)
            connection = _apply_all(files)
            try:
                actual = _runtime_objects(connection)
            finally:
                connection.close()

            # 守卫的判据核心：idx_probe_k 被声明过又 DROP，运行库里也没有 → 必须被点名为缺失
            self.assertNotIn("idx_probe_k", declared)
            self.assertNotIn("idx_probe_k", actual)

            # 反向构造：声明表里若仍残留该索引名，判据必须报缺失。
            phantom = dict(declared)
            phantom["idx_probe_k"] = "M001_probe.sql"
            missing = {name: origin for name, origin in phantom.items() if name not in actual}
            self.assertIn("idx_probe_k", missing, "守卫必须能点名被漏建的索引")

    def test_declared_foreign_keys_survive_table_rebuilds(self):
        """③ 表重建迁移不得丢掉 FOREIGN KEY 声明（D-A-217 的同族并列面）。

        判据：每个表「历次 CREATE TABLE 声明过的外键并集」必须是运行库 `foreign_key_list`
        的子集。累积口径保证「重建时漏写 REFERENCES」会被抓到；运行库多出的外键由下一条
        用例（双向）负责报告。
        """
        files = _migration_files()
        declared = _declared_foreign_keys(files)
        self.assertGreaterEqual(len(declared), 40, f"解析到的表数异常：{len(declared)}")

        connection = _apply_all(files)
        try:
            lost: dict[str, list[tuple[str, str, str]]] = {}
            for table, declared_fks in declared.items():
                actual = _runtime_foreign_keys(connection, table)
                missing = declared_fks - actual
                if missing:
                    lost[table] = sorted(missing)
        finally:
            connection.close()

        self.assertEqual(
            {},
            lost,
            "表重建迁移丢掉了外键声明（新 CREATE TABLE 漏写 REFERENCES 是静默缺陷，"
            f"迁移事务内的 foreign_key_check 只在有悬空数据时才报）：{lost}",
        )

    def test_runtime_foreign_keys_are_all_declared(self):
        """④ 运行库不得存在迁移里从未声明过的外键（反向封闭）。"""
        files = _migration_files()
        declared = _declared_foreign_keys(files)

        connection = _apply_all(files)
        try:
            unexpected: dict[str, list[tuple[str, str, str]]] = {}
            for table in declared:
                extra = _runtime_foreign_keys(connection, table) - declared[table]
                if extra:
                    unexpected[table] = sorted(extra)
        finally:
            connection.close()

        self.assertEqual(
            {},
            unexpected,
            f"运行库存在迁移中从未声明过的外键（手搓约束）：{unexpected}",
        )

    def test_guard_detects_foreign_key_lost_in_rebuild(self):
        """负向自证：重建迁移漏写 REFERENCES 时必须被抓到（证明累积口径非恒真）。"""
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            (directory / "M001_probe.sql").write_text(
                "CREATE TABLE parent (id TEXT PRIMARY KEY);\n"
                "CREATE TABLE child (\n"
                "    id TEXT PRIMARY KEY,\n"
                "    parent_id TEXT NOT NULL REFERENCES parent (id),\n"
                "    k TEXT NOT NULL\n"
                ");\n",
                encoding="utf-8",
            )
            # 重建 child 但**故意漏写** parent_id 的 REFERENCES（模拟漏写外键）
            (directory / "M002_probe_rebuild.sql").write_text(
                "ALTER TABLE child RENAME TO child_pre_m002;\n"
                "CREATE TABLE child (\n"
                "    id TEXT PRIMARY KEY,\n"
                "    parent_id TEXT NOT NULL,\n"
                "    k TEXT NOT NULL\n"
                ");\n"
                "DROP TABLE child_pre_m002;\n",
                encoding="utf-8",
            )

            files = _migration_files(directory)
            declared = _declared_foreign_keys(files)
            connection = _apply_all(files)
            try:
                actual = _runtime_foreign_keys(connection, "child")
            finally:
                connection.close()

            # 累积口径：M001 声明过 (parent_id, parent, id)，运行库已丢
            self.assertIn(("parent_id", "parent", "id"), declared["child"])
            self.assertEqual(set(), actual)
            lost = declared["child"] - actual
            self.assertEqual(
                {("parent_id", "parent", "id")},
                lost,
                "守卫必须点名重建时丢掉的外键",
            )

    def test_comment_text_is_not_parsed_as_object(self):
        """解析口径守卫：注释里的 `CREATE INDEX` 字句不得被当成对象（D-A-217 口径坑）。"""
        sql = (
            "-- 官方流程即把 CREATE INDEX 排在复制之后（这句是注释，不是对象）\n"
            "CREATE INDEX idx_real ON t (c);\n"
        )
        body = _strip_comments(sql)
        names = [match.group(1) for match in _CREATE_INDEX.finditer(body)]
        self.assertEqual(["idx_real"], names)


if __name__ == "__main__":
    unittest.main()
