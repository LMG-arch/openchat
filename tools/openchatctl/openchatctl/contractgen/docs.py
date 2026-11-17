"""Interface doc reference sources generated from contract dictionaries.

docs/api/ is rebuilt only by the generator (manual 3.1: 只读，由命令重建).
One file per dictionary: errors, event types, shared schemas.
"""

from __future__ import annotations

from .model import ContractModel


def render_docs(model: ContractModel) -> dict[str, str]:
    return {
        "docs/api/errors.md": _errors_md(model),
        "docs/api/events.md": _events_md(model),
        "docs/api/schemas.md": _schemas_md(model),
    }


def _md_escape(text: str) -> str:
    return text.replace("|", "\\|").replace("\n", " ")


def _errors_md(model: ContractModel) -> str:
    lines = [
        "# OCH- 错误码字典（生成物）",
        "",
        f"来源：`contracts/errors.yaml`（契约 {model.contract_version}）。共 {len(model.error_codes())} 个错误码。",
        "唯一登记处在 errors.yaml；本文件由生成器产出，手工修改会被 CK-02 比对发现。",
        "",
    ]
    classes = model.errors_doc.get("classes", {})
    for class_name in sorted(classes):
        meta = classes[class_name]
        lines.append(f"## {class_name}（码段 {meta['segment']}，默认 HTTP {meta['default_http']}）")
        lines.append("")
        lines.append(f"{meta['description']}")
        lines.append("")
        lines.append("| 错误码 | summary | HTTP | retryable | 触发字段 | 规则 |")
        lines.append("|---|---|---|---|---|---|")
        for err in model.error_codes():
            if err["class"] != class_name:
                continue
            retry = "是" if err["retryable"] else "否"
            backoff = err.get("backoff_seconds_config", "—")
            # 稳定锚点：错误响应的 error.doc_url 形如 `...errors#och-1001`，
            # 每个登记码必须有可跳转目标（D-A-248；生成物是唯一机器可读全表）。
            anchor = f'<a id="{err["code"].lower()}"></a>'
            lines.append(
                f"| {anchor} {err['code']} | {_md_escape(err['summary'])} | "
                f"{err['http_status']} | {retry} | "
                f"{_md_escape(str(err.get('trigger_fields', '—')))} | "
                f"{_md_escape(str(err.get('rule', '—')))}（退避来源 {backoff}） |"
            )
        lines.append("")
    return "\n".join(lines)


def _events_md(model: ContractModel) -> str:
    envelope_def = model.get_def("event-envelope", "EventEnvelope") or {}
    lines = [
        "# 事件类型与统一事件信封（生成物）",
        "",
        f"来源：`contracts/events.yaml` + `schemas/event-envelope.schema.json`（契约 {model.contract_version}）。",
        "Webhook 与 WebSocket 共用同一信封（H20）：事件 ID、类型、版本、去重语义完全一致。",
        "",
        "## 统一事件信封字段（附录 D）",
        "",
        "| 字段 | 必填 | 类型 | 说明 |",
        "|---|---|---|---|",
    ]
    required = set(envelope_def.get("required", []))
    for prop, spec in envelope_def.get("properties", {}).items():
        req = "必填" if prop in required else "可选"
        type_expr = spec.get("$ref") or spec.get("type") or (
            " | ".join(p.get("$ref", p.get("type", "")) for p in spec.get("anyOf", []))
        )
        lines.append(f"| {prop} | {req} | {_md_escape(str(type_expr))} | {_md_escape(str(spec.get('description', '')))} |")
    lines += ["", "## 事件类型清单", ""]
    groups = model.events_doc.get("groups", {})
    for group in sorted(groups):
        lines.append(f"### {group} — {groups[group].get('summary', '')}")
        lines.append("")
        lines.append("| 事件类型 | 版本 | 说明 | 载荷 schema |")
        lines.append("|---|---|---|---|")
        for ev in groups[group].get("events", []):
            payload = ev.get("payload_ref") or "开式载荷（允许未知字段，附录 D）"
            lines.append(f"| {ev['id']} | {ev['version']} | {_md_escape(ev.get('summary', ''))} | {_md_escape(payload)} |")
        lines.append("")
    return "\n".join(lines)


def _schemas_md(model: ContractModel) -> str:
    lines = [
        "# 共享数据模型（生成物）",
        "",
        f"来源：`contracts/schemas/*.schema.json`（JSON Schema 2020-12，契约 {model.contract_version}）。"
        "一处定义全平台引用（手册 3.1）；DTO 与本表由同一生成链路产出。",
        "",
    ]
    for stem, name, definition in model.all_defs():
        title = f"{stem}.schema.json#/$defs/{name}"
        lines.append(f"## {name}")
        lines.append("")
        lines.append(f"`{title}` — {_md_escape(str(definition.get('description', '')))}")
        lines.append("")
        if "enum" in definition:
            lines.append(f"枚举值：{'、'.join(definition['enum'])}")
        elif definition.get("type") == "object":
            required = set(definition.get("required", []))
            lines.append("| 字段 | 必填 | 类型 | 说明 |")
            lines.append("|---|---|---|---|")
            for prop, spec in definition.get("properties", {}).items():
                req = "是" if prop in required else "否"
                type_expr = spec.get("$ref") or spec.get("type") or (
                    " | ".join(p.get("$ref", p.get("type", "")) for p in spec.get("anyOf", []))
                )
                lines.append(f"| {prop} | {req} | {_md_escape(str(type_expr))} | {_md_escape(str(spec.get('description', '')))} |")
        else:
            lines.append(f"标量类型，映射为 Kotlin `{definition.get('type')}`。")
        lines.append("")
    return "\n".join(lines)
