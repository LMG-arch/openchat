"""CK-14 release / version-management compliance check (R69-R74, 12.5-12.7).

Real checks over the repository state:
- current branch matches the simplified Git Flow (main / develop /
  feature/T-P<phase>-<nn>-<slug> / release/v<semver> / hotfix/v<semver>-<slug>);
- every non-merge commit carries its T task ID (R70 commit format);
- every tag is a semantic version (R72);
- PR template with mandatory R71 fields exists.

Exit code 4 on any violation (CK-14 hard gate).
"""

from __future__ import annotations

import fnmatch
import json
import os
import re
import subprocess
import sys
from pathlib import Path

EXIT_CHECK_FAILED = 4

PR_TEMPLATE_PATH = Path(".github/PULL_REQUEST_TEMPLATE.md")
PR_TEMPLATE_REQUIRED_FIELDS = [
    "变更影响声明",
    "脱敏四道记录",
    "dev check",
    "回滚步骤",
    "评审人",
]

BRANCH_PATTERNS = [
    re.compile(r"^main$"),
    re.compile(r"^develop$"),
    re.compile(r"^feature/T-P[0-8]-\d{2}-[a-z0-9-]+$"),
    re.compile(r"^release/v\d+\.\d+\.\d+$"),
    re.compile(r"^hotfix/v\d+\.\d+\.\d+-[a-z0-9-]+$"),
]
COMMIT_MESSAGE_RE = re.compile(r"^(T-P[0-8]-\d{2}: .+|init:.+)")
TAG_RE = re.compile(r"^v\d+\.\d+\.\d+(-rc\.[1-9]\d*)?$")


def check_branch_name(branch: str) -> str | None:
    if any(p.match(branch) for p in BRANCH_PATTERNS):
        return None
    return f"分支名不符合简化 Git Flow（R69）: '{branch}'"


def check_commit_message(first_line: str) -> str | None:
    if COMMIT_MESSAGE_RE.match(first_line):
        return None
    return f"提交备注缺少 T 任务编号或格式不符（R70）: '{first_line[:80]}'"


def check_tag(tag: str) -> str | None:
    if TAG_RE.match(tag):
        return None
    return f"tag 非语义化版本（R72）: '{tag}'"


HOOKS_DIR = Path(".githooks")
REQUIRED_HOOKS = ("pre-commit", "pre-merge-commit", "commit-msg")


def hook_config(root: Path) -> str | None:
    """`core.hooksPath` 的原始值；未设置为 None。"""
    result = subprocess.run(
        ["git", "config", "--get", "core.hooksPath"], cwd=root, capture_output=True,
    )
    if result.returncode != 0:
        return None
    return result.stdout.decode("utf-8", "replace").strip() or None


def hook_index_modes(root: Path) -> dict[str, str]:
    """`git ls-files -s` 里钩子的 index 模式（如 '100755'）；无记录则缺键。

    必须读 **index** 而不是工作区：本仓在 Windows 上 `core.fileMode=false`，
    工作区恒显示 `rwxr-xr-x`，而 index 里记的是 `100644`——工作区表象与
    index 真相不一致，只有 index 才是克隆后别人拿到的东西。
    """
    result = subprocess.run(
        ["git", "ls-files", "-s", "--", HOOKS_DIR.as_posix()], cwd=root,
        capture_output=True,
    )
    if result.returncode != 0:
        return {}
    modes: dict[str, str] = {}
    for line in result.stdout.decode("utf-8", "replace").splitlines():
        # 形如 "100644 <sha> 0\t.githooks/pre-commit"
        meta, _, path = line.partition("\t")
        parts = meta.split()
        if len(parts) < 3 or not path:
            continue
        modes[Path(path).name] = parts[0]
    return modes


def check_protected_branch_guard(root: Path, hook_text: str | None = None) -> str | None:
    """`pre-commit` 必须显式处理 detached HEAD——否则禁直推闸可被整体旁路。

    实测（`D:/work/toolchain/probe_da302b.sh`）：钩子只比较 `--abbrev-ref HEAD` 的
    字面值 `main` / `develop`；detached 时该命令返回字面值 `HEAD`，两个名字都不匹配，
    整段判定被跳过。随后 `git checkout develop && git merge --ff-only <sha>` 就把该
    提交落到了 `develop` 上——同一份变更，闸门一次都没执行（R69）。

    这条与 D-A-300 / D-A-301 是同一族：钩子**在**、**可执行**、**内容含 develop 字样**，
    三层判据全绿，但规则本身可以被一条命令绕开。
    """
    if hook_text is None:
        path = root / HOOKS_DIR / "pre-commit"
        if not path.is_file():
            return f"缺少钩子脚本 {HOOKS_DIR.as_posix()}/pre-commit：禁直推闸不生效（R69）"
        hook_text = path.read_text(encoding="utf-8", errors="replace")
    # 判定面：必须用 symbolic-ref 区分「不在任何分支」与「分支尚未出生」。
    # `rev-parse --abbrev-ref HEAD` 在两种情况下都返回字面值 HEAD，无法区分，
    # 只按它判空会把任何新鲜仓库的首次提交也拦掉（D-A-303 实测过度拦截）。
    if "symbolic-ref" not in hook_text:
        return ("pre-commit 未用 symbolic-ref 判定当前分支：--abbrev-ref HEAD 在 detached 与"
                "未出生分支上都返回 'HEAD'，既可能绕过禁直推闸、也可能误拦首次提交（R69）")
    if not any(token in hook_text for token in ('-z "$branch"', "-z \"$branch\"", "-z $branch")):
        return ("pre-commit 取到分支名但没有显式处理空值（如 `-z \"$branch\"`）："
                "detached 时必须拒绝提交，否则该提交可经 merge --ff-only 落到受保护分支（R69）")
    if "detached" not in hook_text.lower():
        return ("pre-commit 的 detached 判定没有可读原因：拒绝时必须说明 'detached HEAD' "
                "以及绕过路径，否则后来者只会当它是误拦（R69）")
    return None


def check_merge_guard(root: Path, hook_text: str | None = None) -> str | None:
    """`pre-merge-commit` 必须同样挡住 detached HEAD 上的合并提交。

    实测（`D:/work/toolchain/probe_da303.sh`）：detached 时 `git merge --no-ff <branch>`
    创建的**合并提交不走 `pre-commit`**（git >= 2.24 走 `pre-merge-commit`），
    D-A-302 的 detached 判定因此被整条路径跳过；该合并提交随后仍可
    `git checkout develop && git merge --ff-only <sha>` 落到受保护分支——
    与 D-A-302 同一旁路形状，只是换了个 git 入口。

    钩子内容判据与 pre-commit 同口径（symbolic-ref + 空值处理 + 可读原因），
    宁窄不宽（同 D-A-272…303）：只核对这三项，不推断脚本语义。
    """
    if hook_text is None:
        path = root / HOOKS_DIR / "pre-merge-commit"
        if not path.is_file():
            return (f"缺少钩子脚本 {HOOKS_DIR.as_posix()}/pre-merge-commit："
                    f"detached 上的合并提交会绕过禁直推闸（R69）")
        hook_text = path.read_text(encoding="utf-8", errors="replace")
    if "symbolic-ref" not in hook_text:
        return ("pre-merge-commit 未用 symbolic-ref 判定当前分支：detached 合并提交不经过"
                " pre-commit，禁直推闸可被整条合并路径绕过（R69）")
    if not any(token in hook_text for token in ('-z "$branch"', "-z \"$branch\"", "-z $branch")):
        return ("pre-merge-commit 取到分支名但没有显式处理空值（如 `-z \"$branch\"`）："
                "detached 时合并必须被拒绝，否则合并提交可经 merge --ff-only 落到受保护分支（R69）")
    if "detached" not in hook_text.lower():
        return ("pre-merge-commit 的 detached 判定没有可读原因：拒绝时必须说明 'detached HEAD'，"
                "否则后来者只会当它是误拦（R69）")
    # D-A-304：合并提交同样要把内容闸跑一遍。`git merge` 从不运行 pre-commit，
    # 只判 detached 会让「用 --no-verify 提交了 .env / 密钥样内容的分支」在合并时
    # 一路放行（实测 merge rc=0、.env 进入 develop 历史）。要求委托同一份 pre-commit
    # 脚本，而不是复制逻辑——复制会随时间漂移出两个口径。
    if not re.search(r"exec\s+[^\n]*pre-commit", hook_text) or "--from-merge" not in hook_text:
        return ("pre-merge-commit 未把内容闸委托给 pre-commit --from-merge：git merge 不运行"
                " pre-commit，合并带入的 .env / 未脱密内容将无人扫描（硬约束 3 / CK-13，D-A-304）")
    return None


def check_hooks_active(root: Path) -> str | None:
    """钩子必须真的处于生效状态——否则三道硬闸同时静默消失。

    实测（`D:/work/toolchain/probe_da300.py`）：把 `core.hooksPath` 指向一个空目录，
    不合规的提交（无 T 编号）照常 `commit rc=0` 成功，而 `dev check` 十三阶段全绿。
    钩子是硬约束 3（提交前脱敏）、R69（禁直推）、R70（提交格式）的执行面，
    执行面可以被一个配置项整体摘掉且无任何输出变化，等于这些约束无人守卫。

    另实测（D-A-301）：两钩子在 index 里长期是 `100644`（非可执行）。Linux 上 git
    对钩子要求可执行位，否则**静默跳过**——克隆到 Linux 后三道闸全部消失，且与
    「文件不存在」不同，连一句报错都没有。故此处必须连 index 模式一起核。
    """
    configured = hook_config(root)
    if configured is None:
        return ("core.hooksPath 未设置：钩子会落到 .git/hooks，而本仓的钩子装在 .githooks，"
                "三道硬闸（禁直推 / 禁密钥文件名 / CK-13 提交前扫描）实际不生效（R69 / R70 / R65）")
    if Path(configured).as_posix().rstrip("/") != HOOKS_DIR.as_posix():
        return (f"core.hooksPath 指向 '{configured}'，不是本仓的 {HOOKS_DIR.as_posix()}："
                f"钩子闸被旁路，硬约束 3 / R69 / R70 无人执行")
    modes = hook_index_modes(root)
    for name in REQUIRED_HOOKS:
        path = root / HOOKS_DIR / name
        if not path.is_file():
            return f"缺少钩子脚本 {HOOKS_DIR.as_posix()}/{name}：对应硬闸不生效"
        if path.stat().st_size == 0:
            return f"钩子脚本为空 {HOOKS_DIR.as_posix()}/{name}：硬闸形同虚设"
        mode = modes.get(name)
        if mode is None:
            return (f"钩子脚本未纳入版本控制 {HOOKS_DIR.as_posix()}/{name}："
                    f"克隆后不存在，对应硬闸不生效")
        if mode != "100755":
            return (f"钩子脚本 {HOOKS_DIR.as_posix()}/{name} 在 index 里是 {mode}（不可执行）："
                    f"Linux 上 git 会静默跳过它，三道硬闸随之消失且无任何报错（R69 / R70 / R65）。"
                    f"修复：git update-index --chmod=+x {HOOKS_DIR.as_posix()}/{name}")
    return None


def git_env() -> dict[str, str]:
    """所有历史读取共用的 git 环境：中和本地输入视图改写。

    - `GIT_GRAFT_FILE`（D-A-323）：`.git/info/grafts` 会把提交写成另一个父链，
      `git log` / `merge-base` 都只看改写后的视图，而 push 上传的仍是原始历史。
      grafts 没有 `--no-replace-objects` 这样的 CLI 开关，只能把 graft 文件指向空设备。
    - `GIT_ATTR_NOSYSTEM`（D-A-324）：系统级 / 全局 attributes（含
      `core.attributesFile`）不得参与 diff 生成。仓库内 `.gitattributes` 与
      `.git/info/attributes` 无法用环境变量屏蔽，由 `check_diff_suppressing_attributes`
      fail-closed 判红。
    """
    env = dict(os.environ)
    env["GIT_GRAFT_FILE"] = os.devnull
    env["GIT_ATTR_NOSYSTEM"] = "1"
    return env


def git_output(root: Path, *args: str) -> str:
    # `--no-replace-objects`：`git replace` 只在本地视图里替换对象，push 上传的
    # 仍是原始对象。不加此选项时，历史判据看到的是被替换后的“干净”历史，
    # 实际会被上传的泄漏对象却完全不在扫描面内（D-A-321）。
    # `GIT_GRAFT_FILE`：`.git/info/grafts` 是同一类输入视图改写（把提交写成无父
    # 即可让 `git log` 看不到祖先内容，push 仍上传原始历史，D-A-323）。grafts
    # 没有对应 CLI 开关，只能把 graft 文件指向空设备来中和。
    return subprocess.run(
        ["git", "--no-replace-objects", *args], cwd=root, check=True,
        capture_output=True, env=git_env(),
    ).stdout.decode("utf-8", "replace")


# Forbidden path patterns, kept identical to .githooks/pre-commit (the commit
# gate). Hard constraint 3 forbids unredacted content in any commit *and its
# history*; the hook only sees the index, so a `git commit --no-verify` or a
# fast-forward merge (no hook runs at all) can land these paths with every gate
# green — measured 2026-11-18, D-A-305.
FORBIDDEN_PATH_PATTERNS = (
    "*.pem", "*.p12", "*.keystore", "*.jks", "*.key", "secrets/*",
    "*.db", "*.sqlite", "*.db-wal", "*.db-shm", "*.env",
)
ALLOWED_PATH_PATTERNS = ("*.env.example", ".env.example")


def is_forbidden_path(path: str) -> bool:
    normalized = path.replace("\\", "/")
    if any(fnmatch.fnmatchcase(normalized, pat) for pat in ALLOWED_PATH_PATTERNS):
        return False
    return any(fnmatch.fnmatchcase(normalized, pat) for pat in FORBIDDEN_PATH_PATTERNS)


def is_shallow_repository(root: Path) -> bool:
    """浅克隆里 `git log --all` 只看得到截断后的历史，历史判据会静默失效。"""
    return git_output(root, "rev-parse", "--is-shallow-repository").strip() == "true"


def check_history_coverage(root: Path) -> str | None:
    if is_shallow_repository(root):
        return (
            "当前仓库是浅克隆（shallow）：历史被截断，CK-14 的禁名文件与提交信息"
            "判据都看不到完整历史，等于历史闸形同虚设。"
            "请先 `git fetch --unshallow`（或完整克隆）后再跑门禁。"
        )
    return None


def sparse_checkout_enabled(root: Path) -> bool:
    """`core.sparseCheckout=true` 时部分 tracked 文件在磁盘上不存在。

    CK-13 按 `git ls-files` 列举路径后读**工作区**内容；sparse checkout 让
    缺席文件读不到（D-A-314 为扫描期删除竞态保留的 `FileNotFoundError → None`
    口径会静默跳过），而 `git push` 上传的是完整对象库。与 D-A-296…326 同族：
    扫描面静默缺失，未检查被写成通过。worktree 级配置也经 `git config` 统一读取。
    """
    proc = subprocess.run(
        ["git", "--no-replace-objects", "config", "--bool", "--get", "core.sparseCheckout"],
        cwd=root, capture_output=True, env=git_env(),
    )
    if proc.returncode not in (0, 1):
        raise subprocess.CalledProcessError(
            proc.returncode, proc.args, proc.stdout, proc.stderr,
        )
    return proc.returncode == 0 and proc.stdout.decode("utf-8", "replace").strip() == "true"


def check_sparse_checkout(root: Path) -> str | None:
    if not sparse_checkout_enabled(root):
        return None
    return (
        "当前仓库启用了 sparse checkout（D-A-327）: 部分受管文件不在工作区，"
        "CK-13 只扫描实际存在的文件，它们静默掉出扫描面，而 git push 上传的是"
        "完整对象库——缺失的扫描面无法证明干净。发布前请 `git sparse-checkout disable`"
        "（或移除 core.sparseCheckout 配置）并重新检出全部文件后再复核。"
    )


def replacement_refs(root: Path) -> list[str]:
    """`refs/replace/*`：本地对象替换引用。

    它们只影响本地对象视图，`git push` 上传的仍是原始对象。任何一条都足以
    让历史判据对着替换后的“干净”历史判绿，而远端拿到原始泄漏内容（D-A-321）。
    """
    out = git_output(root, "for-each-ref", "refs/replace", "--format=%(refname)")
    return sorted(line.strip() for line in out.splitlines() if line.strip())


def check_replacement_refs(root: Path) -> str | None:
    refs = replacement_refs(root)
    if not refs:
        return None
    shown = ", ".join(refs[:3]) + (" …" if len(refs) > 3 else "")
    return (
        f"仓库存在 git replace 引用（D-A-321）: {shown}。替换只在本地生效："
        f"历史判据看到的是替换后的对象，而 git push 上传的是原始对象，"
        f"未脱密内容对 CK-14 不可见。发布前必须 `git replace -d <ref>` 清空全部替换引用再复核。"
    )


def graft_file_path(root: Path) -> Path:
    """`info/grafts` 的实际路径（`git rev-parse --git-path` 兼容 linked worktree）。

    不能用 `git_output`：它把 `GIT_GRAFT_FILE` 指向空设备以中和 grafts，而
    `git rev-parse --git-path info/grafts` 会尊重该变量，返回的将是空设备路径，
    导致真正的 graft 文件永远读不到（D-A-323 自测发现）。这里显式去掉该变量。
    """
    env = dict(os.environ)
    env.pop("GIT_GRAFT_FILE", None)
    out = subprocess.run(
        ["git", "--no-replace-objects", "rev-parse", "--git-path", "info/grafts"],
        cwd=root, check=True, capture_output=True, env=env,
    ).stdout.decode("utf-8", "replace").strip()
    path = Path(out)
    return path if path.is_absolute() else root / path


def graft_entries(root: Path) -> list[str]:
    """`.git/info/grafts` 的有效条目（空行与 `#` 注释忽略）。

    grafts 是 `git replace` 的前身：一行 `<commit> <parent>…`（或只有 `<commit>`）
    就能在本地视图里改写父链。与替换引用一样，它只影响本地对象视图，`git push`
    上传的仍是原始历史；`git log --all` 会因此看不到被 graft 掉的祖先内容。
    """
    path = graft_file_path(root)
    if not path.is_file():
        return []
    text = path.read_text(encoding="utf-8", errors="replace")
    return [
        line.strip() for line in text.splitlines()
        if line.strip() and not line.strip().startswith("#")
    ]


def check_grafts(root: Path) -> str | None:
    entries = graft_entries(root)
    if not entries:
        return None
    return (
        f"仓库存在 .git/info/grafts 移植文件（D-A-323）: {len(entries)} 条有效映射。"
        f"grafts 只在本地改写父链：历史判据看不到被 graft 掉的祖先内容，"
        f"而 git push 上传的是原始历史，未脱密内容对 CK-14 不可见。"
        f"发布前必须删除 .git/info/grafts 再复核。"
    )


# 既有 `.gitattributes`（D-A-183）显式声明的真实二进制扩展名。只有这些扩展名
# 允许 `diff` / `text` 被 unset（`binary` 宏）；其它路径一旦被标记为「不产生
# 文本 diff」，历史内容闸就看不到其新增行（D-A-324）。
BINARY_PATH_EXTENSIONS = (
    ".jar", ".png", ".jpg", ".jpeg", ".gif", ".ico", ".webp",
    ".zip", ".gz", ".pdf",
)


def diff_suppressing_attributes(root: Path) -> list[str]:
    """返回被 attributes 标记为「不产生文本 diff」的受管文本路径。

    `git log -p` 是否输出新增行由 attributes 决定：`* -diff`（或 `-text` /
    `binary`）会让所有文件只显示 `Binary files ... differ`，`historical_content_hits`
    的 `+` 行扫描对泄漏内容完全失明，而 push 上传的仍是原始文本（D-A-324，
    探针 `D:/work/toolchain/probe_da324` 实证：加 `* -diff` 后命中 0）。
    仓库内 `.gitattributes`、`.git/info/attributes` 与（未中和的）全局 attributes
    都生效，因此用 `git check-attr` 对全部受管路径求值，而不是只读某一个文件。
    """
    tracked = git_output(root, "ls-files", "-z")
    if not tracked:
        return []
    proc = subprocess.run(
        ["git", "--no-replace-objects", "check-attr", "-z", "--all", "--stdin"],
        cwd=root, check=True, capture_output=True, env=git_env(),
        input=tracked.encode("utf-8"),
    )
    fields = proc.stdout.decode("utf-8", "replace").split("\0")
    suppressing: set[str] = set()
    for offset in range(0, len(fields) - 2, 3):
        path, name, value = fields[offset], fields[offset + 1], fields[offset + 2]
        if not path or name not in ("diff", "text") or value != "unset":
            continue
        if path.lower().endswith(BINARY_PATH_EXTENSIONS):
            continue
        suppressing.add(path)
    return sorted(suppressing)


def diff_binary_drivers(root: Path) -> list[str]:
    """`diff.<driver>.binary=true` 让引用该 driver 的文件不产生文本 diff。

    driver 只能定义在 config 里（仓库内文件无法定义），但本地 / 全局 config
    同样能让历史上的文本文件在 `git log -p` 里变成 `Binary files ... differ`。
    发布闸不依赖任何这类设置，存在即判红（fail-closed，D-A-324）。
    """
    proc = subprocess.run(
        ["git", "--no-replace-objects", "config", "--get-regexp", r"^diff\..*\.binary$"],
        cwd=root, capture_output=True, env=git_env(),
    )
    if proc.returncode not in (0, 1):
        raise subprocess.CalledProcessError(
            proc.returncode, proc.args, proc.stdout, proc.stderr,
        )
    drivers: list[str] = []
    for line in proc.stdout.decode("utf-8", "replace").splitlines():
        if not line.strip():
            continue
        key, _, value = line.partition(" ")
        # `git config` 里无值的布尔项等价于 true。
        if value.strip().lower() in ("", "true", "yes", "on", "1"):
            drivers.append(key)
    return sorted(drivers)


def diff_textconv_drivers(root: Path) -> list[str]:
    """`diff.<driver>.textconv` 会用命令输出替换 `git log -p` 里的文件内容。

    attributes 写 `*.txt diff=hide` + config `diff.hide.textconv=<cmd>` 后，历史
    泄漏行不再出现在 diff 输出中（探针 `D:/work/toolchain/probe_da325` 实证：
    `^+<合成手机号>` 命中 0，而 `git show` 原文仍在）。D-A-324 只覆盖 `diff`/`text`
    unset 与 `.binary`，textconv 是第三条同类改写通道。发布闸不依赖任何内容改写
    驱动，存在即判红（fail-closed，D-A-325）。

    判定口径（避免误报宿主自带、未被引用的 driver，如 Git for Windows 的
    `diff.astextplain.textconv`）：
      ① 仓库本地 config 里的任何 textconv driver 一律判红（随仓库传播）；
      ② 其它 scope（全局 / 系统）的 textconv 只有在 `.gitattributes` /
         `.git/info/attributes` 实际引用了该 driver 时才判红——此时历史内容闸
         确实会失明。仍不判断该 driver 是否真的改变内容。
    """
    local = subprocess.run(
        ["git", "--no-replace-objects", "config", "--local", "--get-regexp",
         r"^diff\..*\.textconv$"],
        cwd=root, capture_output=True, env=git_env(),
    )
    if local.returncode not in (0, 1):
        raise subprocess.CalledProcessError(
            local.returncode, local.args, local.stdout, local.stderr,
        )
    local_keys = {
        line.partition(" ")[0].strip()
        for line in local.stdout.decode("utf-8", "replace").splitlines()
        if line.partition(" ")[0].strip()
    }

    every = subprocess.run(
        ["git", "--no-replace-objects", "config", "--get-regexp",
         r"^diff\..*\.textconv$"],
        cwd=root, capture_output=True, env=git_env(),
    )
    if every.returncode not in (0, 1):
        raise subprocess.CalledProcessError(
            every.returncode, every.args, every.stdout, every.stderr,
        )
    all_keys = {
        line.partition(" ")[0].strip()
        for line in every.stdout.decode("utf-8", "replace").splitlines()
        if line.partition(" ")[0].strip()
    }

    referenced = _referenced_diff_drivers(root)
    drivers = set(local_keys)
    for key in all_keys:
        driver = key[len("diff."):-len(".textconv")]
        if driver in referenced:
            drivers.add(key)
    return sorted(drivers)


def _referenced_diff_drivers(root: Path) -> set[str]:
    """返回全部受管路径经 attributes 求值后引用到的 diff driver 名。"""
    tracked = git_output(root, "ls-files", "-z")
    if not tracked:
        return set()
    proc = subprocess.run(
        ["git", "--no-replace-objects", "check-attr", "-z", "--all", "--stdin"],
        cwd=root, check=True, capture_output=True, env=git_env(),
        input=tracked.encode("utf-8"),
    )
    fields = proc.stdout.decode("utf-8", "replace").split("\0")
    drivers: set[str] = set()
    for offset in range(0, len(fields) - 2, 3):
        name, value = fields[offset + 1], fields[offset + 2]
        if name == "diff" and value not in ("", "unset", "unspecified", "set"):
            drivers.add(value)
    return drivers


def _filter_view_config_keys(root: Path, *args: str) -> set[str]:
    proc = subprocess.run(
        ["git", "--no-replace-objects", "config", *args],
        cwd=root, capture_output=True, env=git_env(),
    )
    if proc.returncode not in (0, 1):
        raise subprocess.CalledProcessError(
            proc.returncode, proc.args, proc.stdout, proc.stderr,
        )
    return {
        line.partition(" ")[0].strip()
        for line in proc.stdout.decode("utf-8", "replace").splitlines()
        if line.partition(" ")[0].strip()
    }


def _referenced_filter_drivers(root: Path) -> set[str]:
    """返回全部受管路径经 attributes 求值后引用到的 filter driver 名。"""
    tracked = git_output(root, "ls-files", "-z")
    if not tracked:
        return set()
    proc = subprocess.run(
        ["git", "--no-replace-objects", "check-attr", "-z", "--all", "--stdin"],
        cwd=root, check=True, capture_output=True, env=git_env(),
        input=tracked.encode("utf-8"),
    )
    fields = proc.stdout.decode("utf-8", "replace").split("\0")
    drivers: set[str] = set()
    for offset in range(0, len(fields) - 2, 3):
        name, value = fields[offset + 1], fields[offset + 2]
        if name == "filter" and value not in ("", "unset", "unspecified", "set"):
            drivers.add(value)
    return drivers


def filter_view_drivers(root: Path) -> list[str]:
    """`filter.<driver>.smudge` / `.process` 会改写 checkout 后的工作区内容。

    attributes 写 `*.txt filter=mask` + config 写 `filter.mask.clean=cat`、
    `filter.mask.smudge=<掩码命令>` 后，对象库与 push 上传的仍是原文，但
    `git checkout` / `git reset --hard` 落到工作区的是命令输出。CK-13 扫描的是
    工作区，看到的是掩码视图（探针 `D:/work/toolchain/probe_da326` 实证：
    工作区命中 0、`git show HEAD:a.txt` 命中 1），与 D-A-324/325 同族——
    输入视图静默失明，发布闸判绿而原文照常上传。

    判定口径（与 D-A-325 的 textconv 一致，避免误报宿主全局配置，如
    `git lfs install` 写入的 `filter.lfs.*`）：
      ① 仓库本地 config 里的任何 smudge / process driver 一律判红；
      ② 其它 scope 的同名键只在该 driver 被 attributes 实际引用时判红。
    `.clean` 不在此列：clean 改写的是写入对象库的内容，push 上传的就是
    clean 后的结果，不存在「原文上传而闸看到另一视图」的失明路径。
    """
    pattern = r"^filter\..*\.(smudge|process)$"
    local = _filter_view_config_keys(root, "--local", "--get-regexp", pattern)
    every = _filter_view_config_keys(root, "--get-regexp", pattern)
    referenced = _referenced_filter_drivers(root)
    drivers = set(local)
    for key in every - local:
        # filter.<driver>.smudge / .process；driver 名本身可以含点。
        driver = key[len("filter."):].rsplit(".", 1)[0]
        if driver in referenced:
            drivers.add(key)
    return sorted(drivers)


def check_filter_view_drivers(root: Path) -> str | None:
    drivers = filter_view_drivers(root)
    if not drivers:
        return None
    shown = ", ".join(drivers[:3]) + (" …" if len(drivers) > 3 else "")
    return (
        f"存在改写工作区内容的 filter driver 配置（D-A-326）: {shown}。"
        f"smudge / process 在 checkout 时用命令输出替换工作区文件：CK-13 扫描的"
        f"工作区内容不再是 push 上传的原文，未脱密内容对发布闸不可见。"
        f"发布前必须移除这些 filter.<driver>.smudge / .process 配置。"
    )


def working_tree_encoding_paths(root: Path) -> list[str]:
    """`working-tree-encoding` 让工作区内容与对象库内容不同编码。

    attributes 写 `*.txt working-tree-encoding=IBM037` 后，对象库与 push 上传的
    仍是 UTF-8 原文，`git checkout` 落到工作区的是该编码的字节流。UTF-16 已由
    D-A-309/310 的 BOM / NUL 启发式覆盖，但 EBCDIC 类编码会让 ASCII 数字彻底
    变形：CK-13 按字节读 **工作区**，判据在编码视图上匹配 0，而
    `git show HEAD:<path>` 原文仍命中（探针 `D:/work/toolchain/probe_da328`
    实证：工作区命中 0、blob 命中 1）。与 D-A-324…327 同族：工作区视图静默
    失明。存在即判红，不判断编码后内容是否真的匹配不到。
    """
    tracked = git_output(root, "ls-files", "-z")
    if not tracked:
        return []
    proc = subprocess.run(
        ["git", "--no-replace-objects", "check-attr", "-z", "--all", "--stdin"],
        cwd=root, check=True, capture_output=True, env=git_env(),
        input=tracked.encode("utf-8"),
    )
    fields = proc.stdout.decode("utf-8", "replace").split("\0")
    paths: set[str] = set()
    for offset in range(0, len(fields) - 2, 3):
        path, name, value = fields[offset], fields[offset + 1], fields[offset + 2]
        if name != "working-tree-encoding":
            continue
        if value not in ("", "unspecified", "unset"):
            paths.add(path)
    return sorted(paths)


def check_working_tree_encoding(root: Path) -> str | None:
    paths = working_tree_encoding_paths(root)
    if not paths:
        return None
    shown = ", ".join(paths[:3]) + (" …" if len(paths) > 3 else "")
    return (
        f"{len(paths)} 个受管路径设置了 working-tree-encoding（D-A-328）: {shown}。"
        f"checkout 后的工作区内容与对象库编码不同：CK-13 扫描的是工作区，"
        f"UTF-8 判据在这些文件上匹配不到，而 git push 上传的仍是可读原文，"
        f"未脱密内容对发布闸不可见。发布前移除这些 working-tree-encoding 属性"
        f"（或把文件改为仓库原生 UTF-8）后再复核。"
    )


def check_diff_suppressing_attributes(root: Path) -> str | None:
    suppressing = diff_suppressing_attributes(root)
    drivers = diff_binary_drivers(root)
    textconv = diff_textconv_drivers(root)
    if not suppressing and not drivers and not textconv:
        return None
    problems: list[str] = []
    if suppressing:
        shown = ", ".join(suppressing[:3]) + (" …" if len(suppressing) > 3 else "")
        problems.append(
            f"{len(suppressing)} 个受管文本路径被 attributes 标记为不产生文本 diff"
            f"（D-A-324）: {shown}。`git log -p` 对它们只输出 `Binary files ... differ`，"
            f"历史内容闸看不到新增行，而 push 上传的仍是原始文本。"
            f"移除 `-diff` / `-text` / `binary` 标记（或改用受控的二进制扩展名）后再复核。"
        )
    if drivers:
        shown = ", ".join(drivers[:3]) + (" …" if len(drivers) > 3 else "")
        problems.append(
            f"存在将 diff 视为二进制的 driver 配置（D-A-324）: {shown}。"
            f"被引用的文件在 `git log -p` 里不产生新增行，历史内容闸会静默失明。"
            f"发布前必须移除这些 binary driver 设置。"
        )
    if textconv:
        shown = ", ".join(textconv[:3]) + (" …" if len(textconv) > 3 else "")
        problems.append(
            f"存在 textconv diff driver 配置（D-A-325）: {shown}。"
            f"被引用的文件在 `git log -p` 里用命令输出替换原文，历史内容闸看不到"
            f"泄漏行，而 `git push` 上传的仍是原始内容。发布前必须移除这些 textconv 设置。"
        )
    return "；".join(problems)


def historical_secret_paths(root: Path) -> list[str]:
    """Every path ever added on any ref or reflog entry that the commit gate forbids by name.

    `--reflog` 必需（D-A-322）：`git log --all` 只覆盖**当前 ref** 可达的提交。
    `git commit --amend` / `git reset --hard` 会把含禁名文件的提交从历史摘掉，
    对象仍留在对象库并可经 reflog / `git fsck` 恢复——旧扫描面对它零痕迹。
    """
    out = git_output(
        root, "log", "--all", "--reflog", "--pretty=format:",
        "--name-only", "--diff-filter=A",
    )
    return sorted({
        line.strip() for line in out.splitlines()
        if line.strip() and is_forbidden_path(line.strip())
    })


def check_historical_secret_paths(root: Path) -> str | None:
    leaked = historical_secret_paths(root)
    if not leaked:
        return None
    shown = ", ".join(leaked[:5]) + (" …" if len(leaked) > 5 else "")
    return (
        f"历史提交中出现禁名文件（硬约束 3 / CK-13）: {shown}。"
        f"提交时的钩子可被 --no-verify 或 fast-forward 合并绕过，"
        f"文件即使已从工作区删除仍留在历史中，必须改写历史移除后再合并。"
    )


COMMIT_MSG_HOOK = ".githooks/commit-msg"


def check_commit_msg_guard(root: Path, hook_text: str | None = None) -> str | None:
    """commit-msg 钩子必须真的扫提交信息内容，且内容闸不能排在合并豁免之后。

    静态核而非行为模拟：门禁里真去 commit 会污染仓状态（同 D-A-302 口径）。
    """
    text = hook_text
    if text is None:
        path = root / COMMIT_MSG_HOOK
        if not path.exists():
            return f"缺少提交信息钩子（CK-13 / R70）: {COMMIT_MSG_HOOK}"
        text = path.read_text(encoding="utf-8")
    if "privacy scan --message" not in text:
        return (
            "commit-msg 钩子未扫描提交信息内容（D-A-307）：privacy.yaml 的 metadata_carrier "
            "明列 commit 文本，缺此闸则正文里的未脱密内容可直接进入历史。"
        )
    if "exit 4" not in text:
        return "commit-msg 钩子的内容闸未以 exit 4 失败（fail-closed 被削弱）"
    gate = text.find("privacy scan --message")
    merge_exempt = text.find("Merge\\ *")
    if merge_exempt != -1 and gate > merge_exempt:
        return (
            "commit-msg 的内容闸排在合并豁免之后：合并提交的信息将不经过 CK-13 "
            "（合并信息同样是元数据载体）"
        )
    return None


# Git record / field separators. Commit bodies are free text; \x1f / \x1e do not
# occur in practice and survive the utf-8 decode (NUL-based formats are split by
# `git log` line handling).
MSG_RECORD_SEP = "\x1e"
MSG_FIELD_SEP = "\x1f"


def historical_commit_message_hits(root: Path) -> list[tuple[str, str, int, str]]:
    """Scan every reachable commit message with the CK-13 rule set (D-A-307).

    提交入口可被 `--no-verify` / fast-forward 合并绕过（D-A-305 同一教训），
    故历史里已有的提交信息必须由门禁自己复核。只读 message、不读 patch，
    实测 912 条历史零命中、代价可忽略。

    `--reflog` 必需（D-A-322）：被 `--amend` / `reset --hard` 摘掉的提交不在
    `--all` 可达面内，但其信息仍在对象库中；消息闸不能只信当前 ref。
    """
    from . import privacy

    rules = privacy.load_rules(root)
    out = git_output(
        root, "log", "--all", "--reflog", f"--format=%H{MSG_FIELD_SEP}%B{MSG_RECORD_SEP}",
    )
    hits: list[tuple[str, str, int, str]] = []
    for record in out.split(MSG_RECORD_SEP):
        record = record.strip("\n")
        if not record.strip():
            continue
        sha, _, body = record.partition(MSG_FIELD_SEP)
        for rule_name, line_no, snippet in privacy.scan_text(body, rules):
            hits.append((sha.strip()[:12], rule_name, line_no, snippet))
    return hits


def check_historical_commit_messages(root: Path) -> str | None:
    try:
        hits = historical_commit_message_hits(root)
    except FileNotFoundError:
        # 规则集缺失即 CK-13 失败（privacy.load_rules 的口径），不能静默跳过历史闸。
        return "CK-13 规则集缺失（contracts/privacy.yaml），历史提交信息无法扫描（D-A-307）"
    if not hits:
        return None
    shown = "; ".join(f"{sha} [{rule}] line {line}" for sha, rule, line, _ in hits[:5])
    more = " …" if len(hits) > 5 else ""
    return (
        f"历史提交信息中出现未脱密内容（硬约束 3 / CK-13 / D-A-307）: {shown}{more}。"
        f"commit 文本属元数据载体，必须改写提交信息（filter-repo / rebase）后再合并。"
    )


TAG_RECORD_SEP = "\x1e"
TAG_FIELD_SEP = "\x1f"


def annotated_tag_messages(root: Path) -> list[tuple[str, str]]:
    """Every annotated tag's message.

    附注 tag 是独立的 git object：既不在 `git log --all` 的输出里，也不经过任何
    提交钩子（`git tag -a` 不触发 pre-commit / commit-msg）。实测 2026-11-19，
    D-A-320。轻量 tag 没有自己的消息（其指向提交的 message 已由 D-A-307 覆盖），
    按 objecttype 排除，避免同一内容重复计入。
    """
    out = git_output(
        root, "for-each-ref", "refs/tags",
        f"--format=%(objecttype){TAG_FIELD_SEP}%(refname:short)"
        f"{TAG_FIELD_SEP}%(contents){TAG_RECORD_SEP}",
    )
    tags: list[tuple[str, str]] = []
    for record in out.split(TAG_RECORD_SEP):
        record = record.strip("\n")
        if not record.strip():
            continue
        kind, _, rest = record.partition(TAG_FIELD_SEP)
        name, _, message = rest.partition(TAG_FIELD_SEP)
        if kind.strip() != "tag" or not name.strip():
            continue
        tags.append((name.strip(), message))
    return tags


def historical_tag_message_hits(root: Path) -> list[tuple[str, str, int, str]]:
    """Scan annotated tag messages with the CK-13 rule set (D-A-320)."""
    from . import privacy

    rules = privacy.load_rules(root)
    hits: list[tuple[str, str, int, str]] = []
    for name, message in annotated_tag_messages(root):
        for rule_name, line_no, snippet in privacy.scan_text(message, rules):
            hits.append((name, rule_name, line_no, snippet))
    return hits


def check_historical_tag_messages(root: Path) -> str | None:
    try:
        hits = historical_tag_message_hits(root)
    except FileNotFoundError:
        return "CK-13 规则集缺失（contracts/privacy.yaml），附注 tag 消息无法扫描（D-A-320）"
    except subprocess.CalledProcessError as exc:
        return (
            f"无法读取 git tag（{exc}）：附注 tag 消息闸不得静默跳过（fail-closed，D-A-320）"
        )
    if not hits:
        return None
    shown = "; ".join(f"tag {name} [{rule}] line {line}" for name, rule, line, _ in hits[:5])
    more = " …" if len(hits) > 5 else ""
    return (
        f"附注 tag 的消息中出现未脱密内容（硬约束 3 / CK-13 / D-A-320）: {shown}{more}。"
        f"tag 对象不在 `git log --all` 内且不经过任何提交钩子，`git push --tags` 会原样"
        f"上传；必须删除并按脱敏后的消息重建 tag 后再合并。"
    )


HISTORY_CONTENT_BASELINE = Path("docs/privacy-history-content-baseline.json")
PATCH_COMMIT_PREFIX = "@@@"


def _parse_baseline_commit(text: str, context: str) -> str:
    """Parse the baseline document and return its 40-hex commit, else ValueError."""
    try:
        data = json.loads(text)
    except ValueError as exc:
        raise ValueError(f"历史内容基线不可读或不合法: {context}: {exc}") from exc
    sha = data.get("baseline_commit") if isinstance(data, dict) else None
    if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError(f"历史内容基线缺少合法的 40 位 baseline_commit: {context}")
    return sha


def baseline_introduction(root: Path) -> tuple[str, str]:
    """Return (commit that first added the baseline file, value recorded there).

    首次引入提交是不可变历史锚点：此后任何编辑都不得改变基线值。把基线
    后移可把 `git log --not <baseline>` 的扫描面缩到零，让全部历史泄漏回到
    「未检查但判绿」；删除后重加同理。读不到引入记录即 fail-closed
    （D-A-318，与 D-A-296…317「判据自身可被绕过」同族）。
    """
    rel = HISTORY_CONTENT_BASELINE.as_posix()
    out = git_output(
        root, "log", "--all", "--reverse", "--diff-filter=A",
        "--format=%H", "--", rel,
    )
    commits = [line.strip() for line in out.splitlines() if line.strip()]
    if not commits:
        raise ValueError(
            f"历史内容基线没有引入记录（文件从未提交？）：{HISTORY_CONTENT_BASELINE}"
            f"，无法锚定基线值（D-A-318）")
    introducing = commits[0]
    shown = subprocess.run(
        ["git", "--no-replace-objects", "show", f"{introducing}:{rel}"],
        cwd=root, capture_output=True, text=True, encoding="utf-8", errors="replace",
        env=git_env(),
    )
    if shown.returncode != 0:
        raise ValueError(
            f"历史内容基线引入提交 {introducing} 中读不到 {HISTORY_CONTENT_BASELINE}："
            f"基线锚点不可验证（D-A-318）")
    return introducing, _parse_baseline_commit(shown.stdout, f"{HISTORY_CONTENT_BASELINE}@{introducing}")


def load_history_content_baseline(root: Path) -> str:
    """基线提交：此提交（含）之前的历史内容已登记，只复核其后的提交。

    硬约束 3 要求未脱密内容不得进入任何提交及历史。仓内既有历史里的
    扫描规则样本（测试夹具）无法在不改写全部历史的前提下清零，故按
    「基线登记 + 前向零新增」执行：基线及更早的命中写进基线文件的
    `known_pre_baseline_hits`，基线之后的任何新增行都必须干净（D-A-317）。
    基线文件缺失 / 结构非法 / 提交不存在一律抛 ValueError（fail-closed）。

    基线值同时被钉在**首次引入提交**登记的值上，且必须是 `HEAD` 的祖先：
    只校验「是合法 SHA 且存在」时，把值改成更靠后的提交即可缩小扫描面
    （D-A-318）。
    """
    path = root / HISTORY_CONTENT_BASELINE
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise ValueError(f"历史内容基线不可读或不合法: {HISTORY_CONTENT_BASELINE}: {exc}") from exc
    sha = _parse_baseline_commit(text, str(HISTORY_CONTENT_BASELINE))
    ok = subprocess.run(
        ["git", "--no-replace-objects", "cat-file", "-e", f"{sha}^{{commit}}"],
        cwd=root, capture_output=True, env=git_env(),
    )
    if ok.returncode != 0:
        raise ValueError(
            f"历史内容基线提交 {sha} 不在本仓（浅克隆 / 未 fetch？）："
            f"历史内容闸无法确定范围（D-A-317）")
    introducing, anchored = baseline_introduction(root)
    if sha != anchored:
        raise ValueError(
            f"历史内容基线被后移或篡改（D-A-318）：当前 {sha} 与引入提交 "
            f"{introducing[:12]} 登记的 {anchored} 不一致；基线只能随历史改写前移，"
            f"不得就地后移缩小扫描面")
    ancestor = subprocess.run(
        ["git", "--no-replace-objects", "merge-base", "--is-ancestor", sha, "HEAD"],
        cwd=root, capture_output=True, env=git_env(),
    )
    if ancestor.returncode != 0:
        raise ValueError(
            f"历史内容基线 {sha} 不是 HEAD 的祖先（D-A-318）："
            f"扫描范围必须位于当前历史内")
    return sha


def historical_content_hits(root: Path) -> list[tuple[str, str, str, str]]:
    """Scan every added line of every commit after the baseline with CK-13 rules.

    `+` 行覆盖泄漏面：被删除的内容必在其更早的某个提交里以 `+` 行出现。
    `--unified=0` 去掉上下文行，避免同一命中重复计数。

    `-m` 必需（D-A-319）：`git log -p` 默认**不输出合并提交的 diff**，而冲突消解
    时写入的行不来自任何父提交——evil merge 的新增内容因此是历史内容闸的盲区。
    `-m` 让合并提交对每个父提交分别出 diff，只取 `+` 行的解析逻辑不变；重复内容
    早已在各自提交中被扫到，重复命中只影响展示条数，不引入新判据。

    `--reflog` 必需（D-A-322）：`--all` 只覆盖当前 ref 可达的提交。`--amend` /
    `reset --hard` 摘掉的提交仍在对象库（可经 reflog 恢复），其新增行若不被扫描，
    就形成与 `git replace`（D-A-321）同类的输入视图盲区。
    """
    from . import privacy

    baseline = load_history_content_baseline(root)
    rules = privacy.load_rules(root)
    out = git_output(
        root, "log", "--all", "--reflog", "--not", baseline, "-m", "-p", "--unified=0",
        "--no-color", "--no-ext-diff", f"--format={PATCH_COMMIT_PREFIX}%H",
    )
    hits: list[tuple[str, str, str, str]] = []
    sha = "unknown"
    current_file = "unknown"
    prev = ""
    for line in out.splitlines():
        if line.startswith(PATCH_COMMIT_PREFIX):
            sha = line[len(PATCH_COMMIT_PREFIX):].strip()[:12] or sha
            current_file = "unknown"
            prev = line
            continue
        if line.startswith("+++ ") and prev.startswith("--- "):
            current_file = line[4:].strip()
            prev = line
            continue
        if line.startswith("+"):
            for rule_name, _line_no, snippet in privacy.scan_text(line[1:], rules):
                hits.append((sha, current_file, rule_name, snippet))
        prev = line
    return hits


def check_historical_file_content(root: Path) -> str | None:
    from . import privacy

    try:
        hits = historical_content_hits(root)
    except ValueError as exc:
        return f"{exc}。历史内容闸不得静默跳过（fail-closed）。"
    except FileNotFoundError:
        return "CK-13 规则集缺失（contracts/privacy.yaml），历史提交内容无法扫描（D-A-317）"
    if not hits:
        return None
    shown = "; ".join(f"{sha} {path} [{rule}]" for sha, path, rule, _ in hits[:5])
    more = " …" if len(hits) > 5 else ""
    return (
        f"历史提交的新增内容中出现未脱密内容（硬约束 3 / CK-13 / D-A-317）: {shown}{more}。"
        f"提交入口可被 --no-verify / fast-forward 绕过；内容即使后来删除仍留在历史中，"
        f"必须改写历史移除后再合并（禁止先上传再删除）。"
    )


def run_release_check(argv: list[str], root: Path | None = None) -> int:
    repo = root or Path.cwd()
    as_json = "--json" in argv
    problems: list[str] = []

    branch = git_output(repo, "rev-parse", "--abbrev-ref", "HEAD").strip()
    failure = check_branch_name(branch)
    if failure:
        problems.append(failure)

    # 钩子生效性：执行面被摘掉时，下面的规则再多也无人执行。
    failure = check_hooks_active(repo)
    if failure:
        problems.append(failure)

    # 禁直推闸的规则面：钩子挂着不代表规则绕不开（D-A-302）。
    failure = check_protected_branch_guard(repo)
    if failure:
        problems.append(failure)

    # 合并入口的同一旁路（D-A-303）：合并提交不走 pre-commit。
    failure = check_merge_guard(repo)
    if failure:
        problems.append(failure)

    # 提交信息内容闸的规则面（D-A-307）：钩子挂着不代表它会读 commit 文本。
    failure = check_commit_msg_guard(repo)
    if failure:
        problems.append(failure)

    # 前置面：历史判据必须真能看到历史。浅克隆下 `git log --all` 只覆盖截断后的
    # 提交，历史闸会静默判绿（D-A-306）。
    failure = check_history_coverage(repo)
    if failure:
        problems.append(failure)

    # 扫描面完整性：sparse checkout 让部分 tracked 文件在工作区缺席，CK-13
    # 静默跳过它们，而 push 上传的是完整对象库（D-A-327）。启用即红。
    failure = check_sparse_checkout(repo)
    if failure:
        problems.append(failure)

    # 对象视图面：replace 引用让历史判据看到替换后的对象，push 却上传原始对象
    # （D-A-321）。存在即红，不判断替换是否有害。
    failure = check_replacement_refs(repo)
    if failure:
        problems.append(failure)

    # 遗留的同类入口：`.git/info/grafts` 同样只改本地父链（D-A-323）。存在即红。
    failure = check_grafts(repo)
    if failure:
        problems.append(failure)

    # diff 生成面：attributes / binary driver 让历史内容闸看不到新增行，
    # push 上传的仍是原文（D-A-324）。受管文本路径被抑制即红，fail-closed。
    failure = check_diff_suppressing_attributes(repo)
    if failure:
        problems.append(failure)

    # 工作区视图面：smudge / process filter 在 checkout 时改写文件内容，
    # CK-13 看到的是掩码视图，push 上传的仍是对象库原文（D-A-326）。
    failure = check_filter_view_drivers(repo)
    if failure:
        problems.append(failure)

    # 工作区编码面：working-tree-encoding 让 checkout 后的字节流与对象库不同编码，
    # CK-13 的工作区扫描对 UTF-8 判据失明，push 上传的仍是原文（D-A-328）。
    failure = check_working_tree_encoding(repo)
    if failure:
        problems.append(failure)

    # 结果面：提交入口可被 --no-verify / fast-forward 绕过，历史本身必须有判据
    # （硬约束 3 禁止内容进入「任何提交及历史」，D-A-305）。
    failure = check_historical_secret_paths(repo)
    if failure:
        problems.append(failure)

    # 内容面：历史闸此前只查路径名（D-A-305），commit 文本本身从未被扫描（D-A-307）。
    failure = check_historical_commit_messages(repo)
    if failure:
        problems.append(failure)

    # tag 消息面：附注 tag 是独立 object，不在 `git log --all` 内、不过任何提交钩子
    # （D-A-320）。标签消息同属元数据载体。
    failure = check_historical_tag_messages(repo)
    if failure:
        problems.append(failure)

    # 文件内容面：路径名 / 提交信息都已覆盖，但普通文件名里的历史新增行从未被扫描。
    # 文件后来被清理或删除时，工作区树扫描看不到任何痕迹（D-A-317）。
    failure = check_historical_file_content(repo)
    if failure:
        problems.append(failure)

    # R70: one commit = one T task, message carries its T ID. Merge commits are
    # exempt (the feature branch name carries the T ID).
    log = git_output(repo, "log", "--no-merges", "--pretty=%H%x00%s").strip("\0\n")
    for record in log.splitlines():
        if not record:
            continue
        sha, subject = record.split("\0", 1)
        failure = check_commit_message(subject)
        if failure:
            problems.append(f"{sha[:12]}: {failure}")

    tags = [t for t in git_output(repo, "tag").splitlines() if t]
    for tag in tags:
        failure = check_tag(tag)
        if failure:
            problems.append(failure)

    template = repo / PR_TEMPLATE_PATH
    if not template.exists():
        problems.append(f"缺少 PR 模板（R71）: {PR_TEMPLATE_PATH}")
    else:
        body = template.read_text(encoding="utf-8")
        for field in PR_TEMPLATE_REQUIRED_FIELDS:
            if field not in body:
                problems.append(f"PR 模板缺少必填字段（R71）: {field}")

    if as_json:
        import json
        print(json.dumps({
            "ck": "CK-14",
            "branch": branch,
            "tags": tags,
            "problems": problems,
        }, ensure_ascii=False, indent=2))
    else:
        print(f"release check (CK-14): branch '{branch}', {len(tags)} tag(s)")
        if problems:
            print(f"release check: FAILED, {len(problems)} problem(s), exit 4")
            for p in problems:
                print(f"  - {p}")
        else:
            print("release check: OK")
    return EXIT_CHECK_FAILED if problems else 0


def main(argv: list[str]) -> int:  # pragma: no cover - wiring helper
    return run_release_check(argv)


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main(sys.argv[1:]))
