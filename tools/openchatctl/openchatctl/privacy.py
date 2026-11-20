"""Privacy / de-identification scan (CK-13, manual 12.1-12.4, R63-R68).

Single rule set, single redaction dictionary: both live in
contracts/privacy.yaml and every gate (pre-commit hook, privacy scan, CI
re-check, publish-check) loads them from there — no gate may ship its own
rules or loosen thresholds (manual 12.2). Rules only ever tighten.

Exemptions follow R67 / 12.4: per-item, each carrying reason, scope,
validity date and reviewer, stored in docs/privacy-exemptions.json.
Global ignore switches do not exist and must never be added.

Exit codes: 0 clean, 4 hits (CK-13 hard gate), 2 usage.
"""

from __future__ import annotations

import json
import re
import subprocess
import sys
import unicodedata
from datetime import date
from pathlib import Path

import yaml

EXIT_CHECK_FAILED = 4
EXIT_USAGE = 2

PRIVACY_YAML = Path("contracts/privacy.yaml")
EXEMPTIONS_PATH = Path("docs/privacy-exemptions.json")

# 扫描面由**内容**判定，不再按扩展名白名单过滤（D-A-308）。
# 旧白名单把 tracked 的 .vue / .ps1 / .service / *.example / 无扩展名脚本
# （含 .githooks/* 自身）共 54 个文本文件整类排除在 CK-13 之外，而
# privacy.yaml 的 metadata_carrier 明列「示例配置」「代码注释」不得免检（R63）。
# 唯一排除项：含 NUL 字节的二进制资产——按行扫描对它无意义，字节级扫描
# 属另一项字典工作，不在本闸假装覆盖。
BINARY_MARKER = b"\x00"

# BOM-marked text encodings (D-A-309). UTF-32 first: its little-endian BOM
# starts with the UTF-16 LE BOM prefix, so prefix order decides correctness.
_BOM_ENCODINGS = (
    (b"\xff\xfe\x00\x00", "utf-32-le"),
    (b"\x00\x00\xfe\xff", "utf-32-be"),
    (b"\xff\xfe", "utf-16-le"),
    (b"\xfe\xff", "utf-16-be"),
)

# BOM-less UTF-16: ASCII text puts NUL in every high byte, so one parity is
# NUL-dense and the other is not. Both thresholds must hold before we decode;
# a decoded sample must also be mostly printable, otherwise real binary data
# with a coincidental NUL layout would be misread as text.
_UTF16_NUL_RATIO = 0.4
_UTF16_OTHER_NUL_RATIO = 0.05
_PRINTABLE_RATIO = 0.85

# BOM-less CJK-heavy text (D-A-310): the ratio heuristic above only holds for
# ASCII-dominant text. CJK code units have non-NUL high bytes, so a UTF-16 or
# UTF-32 file that is mostly Chinese has almost no NUL layout at all and was
# classified as binary — an encoding-level bypass of the same family as
# D-A-308/309. The fallback tries every BOM-less Unicode encoding and accepts
# it only when the sample decodes with **zero** replacement characters and is
# highly printable. Calibration (project venv): real text in any of the four
# encodings gives ratio 1.0 / 0 replacements; random bytes as UTF-16 give 0.87
# with replacements; random bytes as UTF-32 are 1.0 printable but every sample
# character is U+FFFD; zero padding is 0.0 printable.
_VALID_DECODE_PRINTABLE_RATIO = 0.95
_BOMLESS_CANDIDATE_ENCODINGS = ("utf-16-le", "utf-16-be", "utf-32-le", "utf-32-be")
_DECODE_SAMPLE_BYTES = 8192


def _bom_encoding(data: bytes) -> str | None:
    for bom, encoding in _BOM_ENCODINGS:
        if data.startswith(bom):
            return encoding
    return None


def _mostly_printable(text: str) -> bool:
    sample = text[:4096]
    if not sample:
        return False
    good = sum(1 for ch in sample if ch.isprintable() or ch in "\r\n\t\f")
    return good / len(sample) >= _PRINTABLE_RATIO


def _decodes_as_text(data: bytes, encoding: str) -> bool:
    """样本可无替换符解码且高可打印 = 该编码下的文本（D-A-310）。

    只取前 `_DECODE_SAMPLE_BYTES` 字节以免整文件四次解码；末尾一个坏字符
    可能来自样本截断切开了编码单元（UTF-16 代理对 / UTF-32 四字节组），
    故只放宽**最后一个**字符，其余任何 U+FFFD 即判失败。

    两道附加条件用于排除「任何字节流都能解码成可打印字符」的假阳性：
    - UTF-16：全文件 NUL 比例必须 < 40%。真实 UTF-16 文本只有 ASCII 片段
      产生 NUL，非 ASCII 文本（CJK / 西里尔等）NUL 极少；ASCII 为主时早已
      被比例启发式接手，兜底只该处理「非 ASCII 为主」的文件。反例
      `b"\\x00\\x01" * 64` NUL 比例 50%、解码为可打印的 U+0100，仍须排除。
    - UTF-32：要求解码样本全部落在 BMP（ord ≤ 0xFFFF）且至少含一个字母
      或数字。真实无 BOM UTF-32 中文 / 西里尔等文本都在 BMP；该条件排除
      `b"\\x00\\x01" * 64` 这类四字节组恰好解成合法增补平面码位（U+10001）
      的构造，随机字节则必然出现非法码位（U+FFFD）。
    """
    text = data[:_DECODE_SAMPLE_BYTES].decode(encoding, "replace")
    body = text[:-1]
    if not body or "�" in body:
        return False
    good = sum(1 for ch in body if ch.isprintable() or ch in "\r\n\t\f")
    if good / len(body) < _VALID_DECODE_PRINTABLE_RATIO:
        return False
    if encoding in ("utf-16-le", "utf-16-be"):
        return data.count(0) / len(data) < _UTF16_NUL_RATIO
    return (
        any(ch.isalnum() for ch in body)
        and all(ord(ch) <= 0xFFFF for ch in body)
    )


def _bomless_text_encodings(data: bytes) -> tuple[str, ...]:
    """无 BOM Unicode 文本的候选编码，返回**全部**干净解码视图（D-A-310）。

    先跑 ASCII 导向的 NUL 比例启发式（快且精确）；失败后再用解码有效性
    兜底。两种字节序都可能「干净解码成另一串 CJK」，无法只凭可打印率
    判定哪一种是真实编码，故不做单选——调用方对每个视图都跑规则，避免
    选错字节序时手机号在解码视图里消失。

    无 NUL 的 blob 直接返回空：它早已按 UTF-8 文本处理，若再跑 UTF-16/32
    兜底，任意偶数长度的 ASCII / UTF-8 文本都会「干净解码成另一串 CJK」
    （无替换符、高可打印、NUL 比例 0），从而顶掉真正的 UTF-8 视图并让
    行号与豁免错位。兜底在本函数内自守，不依赖调用方记得先判 NUL。
    """
    if len(data) < 4 or BINARY_MARKER not in data:
        return ()
    encodings: tuple[str, ...] = ()
    if len(data) % 2 == 0:
        pairs = len(data) // 2
        even_nul = data[0::2].count(0) / pairs
        odd_nul = data[1::2].count(0) / pairs
        if odd_nul >= _UTF16_NUL_RATIO and even_nul <= _UTF16_OTHER_NUL_RATIO:
            encodings = ("utf-16-le",)
        elif even_nul >= _UTF16_NUL_RATIO and odd_nul <= _UTF16_OTHER_NUL_RATIO:
            encodings = ("utf-16-be",)
    if encodings:
        try:
            text = data.decode(encodings[0])
        except UnicodeDecodeError:
            encodings = ()
        else:
            if not _mostly_printable(text):
                encodings = ()
        if encodings:
            return encodings
    return tuple(
        encoding
        for encoding in _BOMLESS_CANDIDATE_ENCODINGS
        if _decodes_as_text(data, encoding)
    )


def is_text_blob(data: bytes) -> bool:
    """扫描面判据：文本按内容识别，不按扩展名 / 编码表象跳过（D-A-308 / 309）。

    无 NUL 即按 UTF-8 扫描（含 GBK 等非 UTF-8 文本：用 `errors="replace"`
    继续扫，ASCII 形态的手机号 / 密钥赋值仍然可见）。含 NUL 时仍可能是
    文本——UTF-16 / UTF-32 **就是**以 NUL 填充的合法文本载体，直接按二进制
    跳过等于「换个编码即整文件免检」（D-A-309）。因此带 BOM 的文本编码一律
    视为文本；无 BOM 的 UTF-16 用奇偶位 NUL 比例 + 可打印率双重启发式判定，
    比例启发式对 CJK 为主的文件不成立，再以「零替换符 + 高可打印率」的
    有效解码兜底（D-A-310）；两者都不成立才按二进制排除。
    """
    if _bom_encoding(data) is not None:
        return True
    if BINARY_MARKER not in data:
        return True
    return bool(_bomless_text_encodings(data))


def decode_texts(data: bytes) -> list[str]:
    """扫描视图；UTF-16 / UTF-32 返回「按编码解码」+「latin-1 原始字节」两份。

    双视角是必需的：BOM 只是**声明**，字节未必真的符合声明。形如
    `ff fe 1 3 9 0 ...`（UTF-16LE BOM 后直接跟原始 ASCII）的畸形文件，按
    UTF-16LE 解码会把相邻 ASCII 字节两两拼成 CJK 字符，手机号在解码视图里
    消失；latin-1 视图逐字节保留 ASCII，命中仍然可见。合法 UTF-16 的 ASCII
    片段在两个视图里不会同时误报（解码视图命中、字节视图因 NUL 插空而不命中）。
    """
    bom_encoding = _bom_encoding(data)
    if bom_encoding is not None:
        return [data.decode(bom_encoding, "replace"), data.decode("latin-1")]
    encodings = _bomless_text_encodings(data)
    if not encodings:
        return [data.decode("utf-8", "replace")]
    views = [data.decode(encoding, "replace") for encoding in encodings]
    views.append(data.decode("latin-1"))
    return views


def decode_text(data: bytes) -> str:
    """主扫描视图（保留给调用方与既有判据；多视图走 `decode_texts`）。"""
    return decode_texts(data)[0]


class ScanReadError(RuntimeError):
    """扫描面文件读取失败（权限 / 独占 / IO）：必须让门禁失败，而不是当二进制跳过。"""


def read_scannable_texts(path: Path) -> list[str] | None:
    """工作区文件的全部扫描视图；二进制或扫描期删除返回 None。

    读取失败与「不是文本」必须区分（D-A-314）：被其它进程独占 / 权限拒绝的文件
    （Windows 上运行中的日志与数据库很常见）若按 `None` 处理，会静默掉出 CK-13
    扫描面；只有 `FileNotFoundError`（扫描过程中被删除的竞态）才视为「已不在扫描面」。
    """
    try:
        data = path.read_bytes()
    except FileNotFoundError:
        return None
    except OSError as exc:
        raise ScanReadError(f"无法读取扫描面文件 {path}: {exc}") from exc
    if not is_text_blob(data):
        return None
    return decode_texts(data)


def read_scannable_text(path: Path) -> str | None:
    """主扫描视图；语义同 `read_scannable_texts` 的首项。"""
    texts = read_scannable_texts(path)
    return None if texts is None else texts[0]


def load_dictionary(root: Path) -> dict:
    """The shared classification list + redaction dictionary + value rules."""
    path = root / PRIVACY_YAML
    if not path.exists():
        raise FileNotFoundError(
            f"脱敏字典缺失: {PRIVACY_YAML}（四道校验共用同一规则集，缺文件即 CK-13 失败）")
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    for section in ("classification", "redaction", "rules"):
        if section not in data:
            raise ValueError(f"脱敏字典缺少 {section} 段: {path}")
    return data


def load_rules(root: Path) -> list[tuple[str, re.Pattern[str]]]:
    """(label, compiled pattern) pairs; labels are the exemption rule keys."""
    return [(r["label"], re.compile(r["regex"]))
            for r in load_dictionary(root)["rules"]]


def load_exemptions(root: Path) -> list[dict]:
    path = root / EXEMPTIONS_PATH
    if not path.exists():
        return []
    entries = json.loads(path.read_text(encoding="utf-8"))
    required = {"file", "rule", "line", "reason", "expires", "reviewer"}
    for entry in entries:
        missing = required - set(entry)
        if missing:
            raise ValueError(
                f"privacy exemption missing fields {sorted(missing)} "
                f"(R67 / 12.4: 文件 / 行号 / 规则 / 理由 / 有效期 / 复核人 are mandatory): {entry}")
        if not isinstance(entry["line"], int) or entry["line"] < 1:
            raise ValueError(
                f"privacy exemption line must be a positive integer (12.4 精确到行): {entry}")
    return entries


EXPIRY_FORMAT = re.compile(r"^\d{4}-\d{2}-\d{2}$")


def parse_expiry(value: str) -> date | None:
    """有效期只认规范 `YYYY-MM-DD`；其它写法一律视为非法（返回 None）。

    刻意不用 `date.fromisoformat` 的宽松模式：3.11+ 会接受 `20271113`，
    把「写坏日期」变成绕过复核的通道（R67 要求有效期可机械复核）。
    """
    if not isinstance(value, str) or not EXPIRY_FORMAT.match(value):
        return None
    try:
        return date.fromisoformat(value)
    except ValueError:
        return None


def active_exemptions(root: Path) -> list[dict]:
    """R67 / 12.4: 过期或有效期非法的豁免自动失效，不得继续压制命中。

    仅凭字段齐全即放行会让「豁免一旦登记永不失效」——R67 要求每条豁免
    自带有效期，到期须重新复核；故此处把过期 / 格式非法者剔除，
    使对应命中重新暴露给 CK-13（宁可误报失败，不可静默放行）。
    """
    today = date.today()
    active: list[dict] = []
    for entry in load_exemptions(root):
        expires = parse_expiry(entry["expires"])
        if expires is not None and expires >= today:
            active.append(entry)
    return active


def _normalized_view(text: str) -> str:
    """值形态归一化视图（D-A-311）：NFKC 折叠全角 / 兼容字符，剔除 Cf 格式符。

    规则按 ASCII 形态书写，但可读值不一定用 ASCII 写：全角数字
    （`１３８…`）与零宽字符插入（`138<ZWSP>0013…`）肉眼读出的仍是同一串
    手机号 / 密钥，却让正则失配——与 D-A-308（扩展名）、D-A-309/310（编码）
    同族，都是「换一种写法即整值免检」。归一化只在**扫描副本**上做，原文件
    不变；NFKC 与删除 Cf 都不增删换行，行号与豁免键保持对齐。
    """
    normalized = unicodedata.normalize("NFKC", text)
    return "".join(ch for ch in normalized if unicodedata.category(ch) != "Cf")


_SEPARATOR_FOLD = re.compile(
    r"(?<=[0-9])[ \t.\-()\u00a0\u2007\u2009\u202f\u2010-\u2015\u2212]+(?=[0-9])"
)


def _separator_folded_view(text: str) -> str:
    """数字分隔符折叠视图（D-A-312）：只删除**两侧都是数字**的格式分隔符。

    手机号常被格式化书写——`139-xxxx-xxxx`、`139.xxxx.xxxx`、
    `(139) xxxx xxxx`、Word 自动替换出的 en dash、不断行 / 窄空格等。规则按
    11 位连续数字书写时这些写法全部失配，而肉眼读出的仍是同一串号码，与
    D-A-308（扩展名）、D-A-309/310（编码）、D-A-311（全角 / 零宽）同族。

    只折叠夹在数字之间的分隔符，字母 / 中文之间的空格不动，避免改变
    `key_shaped_assignment` 等规则的语义；换行符不在集合内，视图行号与原文
    严格对齐，豁免键 (文件, 规则, 行号) 继续有效。
    """
    return _SEPARATOR_FOLD.sub("", text)


def scan_text(text: str, rules: list[tuple[str, re.Pattern[str]]]) -> list[tuple[str, int, str]]:
    """按原始 / 归一化 / 分隔符折叠视图扫描，命中按 (规则, 行号) 去重。

    去重保证「同一行同一规则」只报一次：ASCII 文本的归一化视图与原文相同
    （不做二次扫描），全角 / 零宽变体则只在归一化视图里命中。豁免键本就是
    (文件, 规则, 行号)，去重后与豁免口径一致，不会出现同一命中两副面孔。
    """
    views = [text]
    normalized = _normalized_view(text)
    if normalized != text:
        views.append(normalized)
    folded = _separator_folded_view(normalized)
    if folded != normalized:
        views.append(folded)
    hits: list[tuple[str, int, str]] = []
    seen: set[tuple[str, int]] = set()
    for view in views:
        for line_no, line in enumerate(view.splitlines(), start=1):
            for rule_name, pattern in rules:
                key = (rule_name, line_no)
                if key in seen:
                    continue
                if pattern.search(line):
                    seen.add(key)
                    hits.append((rule_name, line_no, line.strip()))
    return hits


def iter_scannable_files(root: Path) -> list[Path]:
    """Every tracked **or untracked non-ignored** text file; generated/ is scanned too.

    以内容判定替代扩展名白名单（D-A-308）：任何在扫描面内且不含 NUL 的文件都在
    检查之列，包括无扩展名脚本、前端 .vue / .ps1 / .service 与 *.example 示例配置。

    扫描面同时包含未跟踪文件（D-A-313）：原实现只跑 `git ls-files`（仅已跟踪），
    工作树里新落盘的 `.env` / 含手机号的样本在 `git add` 之前完全游离于 CK-13
    树扫描之外，`dev scan` / `dev check` 一律判绿。`--exclude-standard` 排除
    `.gitignore` 命中的构建产物与缓存，保持 R63 的「不按目录豁免、按内容判定」。

    符号链接条目跳过（D-A-342）：`Path.is_file()` 会跟随链接，工作树里指向仓库外
    普通文件的链接会被当成仓库内容读取（越界读取、外部大文件拖垮门禁，且命中
    记在仓库路径上）。提交进 git 的是链接对象本身而非外部目标内容，所以扫描面
    按「可提交内容」口径排除链接条目；合法符号链接本身不阻断开发。
    """
    tracked = subprocess.run(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
        cwd=root, check=True, capture_output=True,
    ).stdout.decode("utf-8", "replace").split("\0")
    files: list[Path] = []
    for rel in tracked:
        if not rel:
            continue
        path = root / rel
        if path.is_symlink():
            continue
        if not path.is_file():
            continue
        if read_scannable_text(path) is not None:
            files.append(path)
    return files


def scan_tree(root: Path) -> list[tuple[str, str, int, str]]:
    """Returns (file, rule, line, snippet) for every hit not covered by a valid exemption.

    豁免键为 **(文件, 规则, 行号)**——手册 12.4 要求「精确到文件 / 行 / 规则」，
    禁止整目录或整文件放行：同一文件里新增的同类命中必须重新暴露给 CK-13，
    否则一条旧豁免就把该文件这一类隐私永久变成免检区。
    """
    rules = load_rules(root)
    exempt_keys = {(e["file"], e["rule"], e["line"]) for e in active_exemptions(root)}
    results: list[tuple[str, str, int, str]] = []
    for path in iter_scannable_files(root):
        rel = path.relative_to(root).as_posix()
        texts = read_scannable_texts(path)
        if texts is None:
            continue  # binary asset; byte-level scan joins the dictionary work
        for text in texts:
            for rule_name, line_no, snippet in scan_text(text, rules):
                if (rel, rule_name, line_no) in exempt_keys:
                    continue
                results.append((rel, rule_name, line_no, snippet))
    return results


def staged_bytes(root: Path, rel: str) -> bytes | None:
    """Index blob bytes of `rel`; None when missing / not in index."""
    blob = subprocess.run(
        ["git", "show", f":{rel}"], cwd=root, capture_output=True,
    )
    if blob.returncode != 0:
        return None
    return blob.stdout


def staged_files(root: Path) -> list[Path]:
    """Files staged for the next commit whose **index content** is text.

    只取 **index** 里的文件：提交进去什么就扫什么。若改扫工作区，
    「工作区已清理、暂存区仍是旧内容」的提交会被误判为干净（R65 禁止先传再删）。
    文本判定同样读 index（D-A-308）：按工作区扩展名过滤会让 .vue / 无扩展名
    新文件在提交时整类跳过。
    """
    out = subprocess.run(
        ["git", "diff", "--cached", "--name-only", "--diff-filter=ACMR", "-z"],
        cwd=root, check=True, capture_output=True,
    ).stdout.decode("utf-8", "replace").split("\0")
    files: list[Path] = []
    for rel in out:
        if not rel:
            continue
        data = staged_bytes(root, rel)
        if data is None or not is_text_blob(data):
            continue
        files.append(root / rel)
    return files


def staged_texts(root: Path, rel: str) -> list[str] | None:
    """Index blob 的全部扫描视图；二进制 / 缺失时返回 None。"""
    data = staged_bytes(root, rel)
    if data is None or not is_text_blob(data):
        return None
    return decode_texts(data)


def staged_text(root: Path, rel: str) -> str | None:
    """Index blob 的主扫描视图；语义同 `staged_texts` 的首项。"""
    texts = staged_texts(root, rel)
    return None if texts is None else texts[0]


def scan_staged(root: Path) -> tuple[int, list[tuple[str, str, int, str]]]:
    """CK-13 的提交前闸：扫 index，返回 (文件数, 未豁免命中)。

    与 `scan_tree()` 共用同一套规则 / 豁免键（(文件, 规则, 行号)），
    保证「提交前」与「全仓」两个口径不会各自漂移。
    """
    rules = load_rules(root)
    exempt_keys = {(e["file"], e["rule"], e["line"]) for e in active_exemptions(root)}
    files = staged_files(root)
    results: list[tuple[str, str, int, str]] = []
    for path in files:
        rel = path.relative_to(root).as_posix()
        texts = staged_texts(root, rel)
        if texts is None:
            continue
        for text in texts:
            for rule_name, line_no, snippet in scan_text(text, rules):
                if (rel, rule_name, line_no) in exempt_keys:
                    continue
                results.append((rel, rule_name, line_no, snippet))
    return len(files), results


def stale_exemptions(root: Path) -> list[str]:
    """登记了但当前已命不中的豁免（行号漂移 / 内容已删）。

    不判失败：过期与失效由 `expired_exemptions` / `active_exemptions` 守；
    这里只报告，便于复核时清理——行号漂移会让豁免「看似还在、实则失效」，
    对应命中已重新暴露，不会被静默放行。
    """
    rules = load_rules(root)
    live = set()
    for path in iter_scannable_files(root):
        rel = path.relative_to(root).as_posix()
        text = read_scannable_text(path)
        if text is None:
            continue
        for rule_name, line_no, _snippet in scan_text(text, rules):
            live.add((rel, rule_name, line_no))
    return [
        f"豁免已无对应命中（行号漂移或内容已删，请复核）: "
        f"{e['file']} / {e['rule']} / 行 {e['line']}"
        for e in load_exemptions(root)
        if (e["file"], e["rule"], e["line"]) not in live
    ]


def expired_exemptions(root: Path) -> list[str]:
    """R67 / 12.4: 过期豁免自动失效，须重新复核；过期即报告。"""
    problems: list[str] = []
    today = date.today()
    for entry in load_exemptions(root):
        expires = parse_expiry(entry["expires"])
        if expires is None:
            problems.append(f"豁免有效期格式非法（应为 YYYY-MM-DD）: {entry['file']} / {entry['rule']}")
            continue
        if expires < today:
            problems.append(
                f"豁免已过期需重新复核（R67）: {entry['file']} / {entry['rule']} / 至 {entry['expires']}")
    return problems


def message_text(path: Path) -> str | None:
    """Content of a commit-message file; None when unreadable / binary."""
    try:
        return path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError):
        return None


def scan_message(path: Path, root: Path) -> list[tuple[str, int, str]]:
    """CK-13 的提交信息闸：`metadata_carrier` 明列「commit 文本」（privacy.yaml 第 7 类）。

    与 `scan_tree()` / `scan_staged()` 共用同一份规则集（`contracts/privacy.yaml`），
    但在提交信息上**不适用豁免**：豁免键是 (文件, 规则, 行号)，把 `.git/COMMIT_EDITMSG`
    写进豁免表等于给整个提交信息面开永久免检（D-A-297 同型）。误报只能改写提交信息。
    读不到信息文件即抛 ValueError——调用方按失败处理（fail-closed）。
    """
    rules = load_rules(root)
    text = message_text(path)
    if text is None:
        raise ValueError(f"提交信息不可读: {path}")
    return scan_text(text, rules)


def _message_report(root: Path, path: Path, as_json: bool) -> int:
    hits = scan_message(path, root)
    if as_json:
        print(json.dumps({
            "ck": "CK-13 commit message",
            "message_file": str(path),
            "hits": [
                {"rule": r, "line": n, "snippet": s[:120]} for r, n, s in hits
            ],
        }, ensure_ascii=False, indent=2))
    else:
        print(f"privacy scan --message (CK-13 提交信息闸): {path}")
        if hits:
            print(f"privacy scan --message: FAILED, {len(hits)} hit(s), exit 4")
            for r, n, s in hits:
                print(f"  - [{r}] line {n}: {s[:120]}")
            print("R65: 提交信息属元数据载体，未脱密内容禁止进入任何提交及历史。")
        else:
            print("privacy scan --message: OK (no unredacted privacy content found)")
    return len(hits)


def _scan_report(root: Path, as_json: bool) -> tuple[int, int]:
    files = len(iter_scannable_files(root))
    hits = scan_tree(root)
    if as_json:
        print(json.dumps({
            "ck": "CK-13",
            "files_scanned": files,
            "hits": [
                {"file": f, "rule": r, "line": n, "snippet": s[:120]}
                for f, r, n, s in hits
            ],
        }, ensure_ascii=False, indent=2))
    else:
        print(f"privacy scan (CK-13): scanned {files} file(s)")
        if hits:
            print(f"privacy scan: FAILED, {len(hits)} hit(s), exit 4")
            for f, r, n, s in hits:
                print(f"  - [{r}] {f}:{n}: {s[:120]}")
            print("R65: 未脱密内容禁止进入提交，禁止先上传再删除。")
        else:
            print("privacy scan: OK (no unredacted privacy content found)")
    return files, len(hits)


def _staged_report(root: Path, as_json: bool) -> int:
    files, hits = scan_staged(root)
    if as_json:
        print(json.dumps({
            "ck": "CK-13 staged",
            "files_scanned": files,
            "hits": [
                {"file": f, "rule": r, "line": n, "snippet": s[:120]}
                for f, r, n, s in hits
            ],
        }, ensure_ascii=False, indent=2))
    else:
        print(f"privacy scan --staged (CK-13 提交前闸): scanned {files} staged file(s)")
        if hits:
            print(f"privacy scan --staged: FAILED, {len(hits)} hit(s), exit 4")
            for f, r, n, s in hits:
                print(f"  - [{r}] {f}:{n}: {s[:120]}")
            print("R65: 未脱密内容禁止进入提交，禁止先上传再删除（历史不可抹除）。")
        else:
            print("privacy scan --staged: OK (no unredacted privacy content found)")
    return len(hits)


def run_scan(argv: list[str], root: Path | None = None) -> int:
    repo = root or Path.cwd()
    if "--message" in argv:
        idx = argv.index("--message")
        if idx + 1 >= len(argv):
            print("privacy scan --message: FAILED, exit 4: 缺少提交信息文件路径")
            return EXIT_CHECK_FAILED
        try:
            hits = _message_report(repo, Path(argv[idx + 1]), "--json" in argv)
        except (OSError, ValueError) as exc:
            print(f"privacy scan --message: FAILED, exit 4: {exc}")
            return EXIT_CHECK_FAILED
        return EXIT_CHECK_FAILED if hits else 0
    if "--staged" in argv:
        return EXIT_CHECK_FAILED if _staged_report(repo, "--json" in argv) else 0
    try:
        _files, hit_count = _scan_report(repo, "--json" in argv)
    except ScanReadError as exc:
        print(f"privacy scan: FAILED, exit 4: {exc}")
        print("扫描实现自身的读取失败不得当作「非文本」跳过（D-A-314）。")
        return EXIT_CHECK_FAILED
    return EXIT_CHECK_FAILED if hit_count else 0


def run_publish_check(argv: list[str], root: Path | None = None) -> int:
    """Fourth gate: publish checklist for manual confirmation (R64 / 12.3).

    Real mechanical parts: full scan must be clean, exemption register must
    be structurally valid and unexpired; then it emits the per-category
    human confirmation checklist (which the human answers before upload).
    """
    repo = root or Path.cwd()
    as_json = "--json" in argv
    try:
        dictionary = load_dictionary(repo)
        expired = expired_exemptions(repo)
        stale = stale_exemptions(repo)
    except (FileNotFoundError, ValueError, ScanReadError) as exc:
        print(f"publish check: FAILED, exit 4: {exc}")
        return EXIT_CHECK_FAILED
    try:
        hits = scan_tree(repo)
    except ScanReadError as exc:
        print(f"publish check: FAILED, exit 4: {exc}")
        return EXIT_CHECK_FAILED
    categories = [c["label"] for c in dictionary["classification"]]
    checklist = [
        {"category": label, "human_confirmed": None, "question":
         "待发布内容中该类别是否只以脱敏后形式出现？（逐类人工确认，R64 第四道）"}
        for label in categories
    ]
    verdict_ok = not hits and not expired and not stale
    if as_json:
        print(json.dumps({
            "ck": "CK-13 fourth gate",
            "scan_hits": [
                {"file": f, "rule": r, "line": n, "snippet": s[:120]}
                for f, r, n, s in hits
            ],
            "expired_exemptions": expired,
            "stale_exemptions": stale,
            "human_confirmation_checklist": checklist,
            "ready_for_human_review": verdict_ok,
        }, ensure_ascii=False, indent=2))
    else:
        print(f"publish check (CK-13 第四道): {len(categories)} 个隐私类别清单")
        print(f"  扫描命中: {len(hits)}；过期豁免: {len(expired)}；失效豁免: {len(stale)}")
        for f, r, n, s in hits:
            print(f"  - [{r}] {f}:{n}: {s[:120]}")
        for e in expired:
            print(f"  - {e}")
        for e in stale:
            print(f"  - {e}")
        print("  人工逐项确认清单（上传公开仓库前必须逐类勾选，R64 / 12.3）:")
        for item in checklist:
            print(f"    [ ] {item['category']}：仅脱敏后形式出现")
        if not verdict_ok:
            print("publish check: NOT READY, exit 4（先清理命中 / 复核过期豁免）")
        else:
            print("publish check: mechanical gates clean; awaiting human confirmation")
    return EXIT_CHECK_FAILED if not verdict_ok else 0


def main(argv: list[str]) -> int:  # pragma: no cover - wiring helper
    return run_scan(argv)


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main(sys.argv[1:]))
