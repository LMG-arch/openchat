"""JSON Schema 2020-12 -> Kotlin DTO code generation (self-built, deterministic).

Mapping rules (deliberately total — the validator rejects anything outside
this subset, so generation never silently drops a definition):

- string / integer / boolean $defs -> String / Long / Boolean (no dedicated file)
- string $def with enum          -> enum class with @SerialName values
- object $def with properties    -> @Serializable data class (one file per def)
- object $def without properties -> kotlinx.serialization.json.JsonElement (open map)

Properties:
- {"$ref": other def}            -> that def's Kotlin type
- {"anyOf": [X, null]}           -> X? (nullable)
- {"type": "array", "items": X}  -> List<T>
- inline enums in properties are rejected by the validator
"""

from __future__ import annotations

from .model import ContractModel

_SCALAR_KOTLIN = {"string": "String", "integer": "Long", "boolean": "Boolean", "number": "Double"}


def _camel(name: str) -> str:
    parts = name.split("_")
    return parts[0] + "".join(p.capitalize() for p in parts[1:])


def _enum_entry(value: str) -> str:
    return value.upper().replace(".", "_").replace("-", "_")


class KotlinRenderer:
    def __init__(self, model: ContractModel):
        self.model = model

    # ---- type resolution ---------------------------------------------------

    def def_type(self, stem: str, name: str, definition: dict) -> str:
        if "enum" in definition:
            return name
        d_type = definition.get("type")
        if d_type in _SCALAR_KOTLIN:
            return _SCALAR_KOTLIN[d_type]
        if d_type == "object":
            if not definition.get("properties"):
                return "JsonElement"
            return name
        raise ValueError(f"unmapped $defs type for {stem}#{name}")

    def prop_type(self, spec: dict, stem: str = "") -> str:
        if "$ref" in spec:
            ref = spec["$ref"]
            if ref.startswith("#/$defs/"):
                local = ref[len("#/$defs/"):]
                definition = self.model.get_def(stem, local)
                if definition is None:
                    raise ValueError(f"local $ref target missing in {stem}: {ref}")
                return self.def_type(stem, local, definition)
            resolved = self.model.resolve_def(ref)
            if resolved is None:
                raise ValueError(f"unresolvable $ref in property: {ref}")
            target_stem, name = resolved
            definition = self.model.get_def(target_stem, name)
            if definition is None:
                raise ValueError(f"$ref target missing: {ref}")
            return self.def_type(target_stem, name, definition)
        if "anyOf" in spec:
            parts = [p for p in spec["anyOf"] if p.get("type") != "null"]
            nulls = [p for p in spec["anyOf"] if p.get("type") == "null"]
            if len(parts) != 1 or len(nulls) != 1:
                raise ValueError(f"anyOf property must be exactly [T, null]: {spec}")
            return f"{self.prop_type(parts[0], stem)}?"
        if spec.get("type") == "array":
            return f"List<{self.prop_type(spec.get('items', {}), stem)}>"
        d_type = spec.get("type")
        if d_type == "object":
            return "JsonElement"
        if d_type in _SCALAR_KOTLIN:
            return _SCALAR_KOTLIN[d_type]
        raise ValueError(f"unmapped property type: {spec}")

    # ---- file rendering ----------------------------------------------------

    def render_files(self) -> dict[str, str]:
        """relative path under generated/kotlin -> file body (without header)."""
        files: dict[str, str] = {}
        files["openchat/contracts/OpenchatJson.kt"] = self._openchat_json()
        files["openchat/contracts/ApiVersions.kt"] = self._api_versions()
        files["openchat/contracts/error/OchErrorCode.kt"] = self._error_codes()
        files["openchat/contracts/event/EventType.kt"] = self._event_types()
        for stem, name, definition in self.model.all_defs():
            if "enum" in definition:
                files[f"openchat/contracts/model/{name}.kt"] = self._enum_def(stem, name, definition)
            elif definition.get("type") == "object" and definition.get("properties"):
                files[f"openchat/contracts/model/{name}.kt"] = self._object_def(stem, name, definition)
            # scalar defs map to Kotlin builtins; open objects map to JsonElement
        return files

    def _openchat_json(self) -> str:
        return '''package openchat.contracts

import kotlinx.serialization.json.Json

/**
 * Single decoder for every openchat contract payload (manual 2.9):
 * unknown optional request/response/event fields are ignored on decode —
 * forward compatibility is mandatory, receivers must never fail on new fields.
 */
val OpenchatJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}
'''

    def _api_versions(self) -> str:
        constants = []
        for prefix in self.model.allowlist_prefixes():
            name = (prefix
                    .removeprefix("/api/").removeprefix("/ws/")
                    .removesuffix("/v1").replace("/", "_").upper())
            if prefix.startswith("/ws/"):
                name = "WS_" + name
            constants.append(f'    const val {name}_V1 = "{prefix}"')
        body = "\n".join(sorted(constants))
        return f'''package openchat.contracts

/**
 * API version constants (manual 2.1): the major version lives in the path;
 * generated from contracts/routes.allowlist.yaml + contracts/version.yaml.
 */
object ApiVersions {{
    const val CONTRACT_VERSION = "{self.model.contract_version}"
    const val EVENT_CONTRACT_VERSION = {self.model.event_contract_version}

{body}
}}
'''

    def _error_codes(self) -> str:
        entries = []
        for err in self.model.error_codes():
            entry = err["code"].replace("-", "_")
            summary = err["summary"].replace('"', '\\"')
            entries.append(
                f'    /** {summary} */\n'
                f'    {entry}("{err["code"]}", {err["http_status"]}, {str(err["retryable"]).lower()}),'
            )
        joined = "\n".join(entries)
        return f'''package openchat.contracts.error

/**
 * OCH- error codes, generated from contracts/errors.yaml (manual 2.5).
 * Only codes registered there may appear in responses; `code` never changes meaning.
 */
enum class OchErrorCode(val code: String, val httpStatus: Int, val retryable: Boolean) {{
{joined};

    companion object {{
        fun fromCode(code: String): OchErrorCode? =
            entries.firstOrNull {{ it.code == code }}
    }}
}}
'''

    def _event_types(self) -> str:
        entries = []
        for group, event_id, version, summary in self.model.event_types():
            entry = _enum_entry(event_id)
            summary = summary.replace('"', '\\"')
            entries.append(
                f'    /** [{group}] {summary} */\n'
                f'    {entry}("{event_id}", "{group}", {version}),'
            )
        joined = "\n".join(entries)
        return f'''package openchat.contracts.event

/**
 * Event type registry, generated from contracts/events.yaml (appendix D groups).
 * Only registered types may be emitted (CK-04); payload evolution only adds
 * optional fields, so receivers ignore unknown payload fields (appendix D).
 */
enum class EventType(val id: String, val group: String, val version: Int) {{
{joined};

    companion object {{
        fun fromId(id: String): EventType? = entries.firstOrNull {{ it.id == id }}
    }}
}}
'''

    def _enum_def(self, stem: str, name: str, definition: dict) -> str:
        values = definition["enum"]
        doc = (definition.get("description") or "").replace("\n", " ").strip()
        entries = "\n".join(
            f'    @SerialName("{value}")\n    {_enum_entry(value)},' for value in values
        )
        class_doc = f"/** {doc} */\n" if doc else ""
        return f'''package openchat.contracts.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

{class_doc}@Serializable
enum class {name} {{
{entries}
}}
'''

    def _object_def(self, stem: str, name: str, definition: dict) -> str:
        doc = (definition.get("description") or "").replace("\n", " ")

        if name == "ResponseEnvelope":
            # The unified wrapper is generic: `data` carries the resource type T.
            if set(definition["properties"]) != {"data", "meta", "error"}:
                raise ValueError("ResponseEnvelope template requires exactly data/meta/error properties; "
                                 "update the generator template together with the schema")
            body = '''    /** 成功时的资源对象或集合对象；失败时恒为 null */
    @SerialName("data")
    val data: T? = null,
    /** 响应元信息段（手册 2.4） */
    @SerialName("meta")
    val meta: Meta,
    /** 失败时的错误体；成功时恒为 null */
    @SerialName("error")
    val error: ErrorBody? = null,'''
            return f'''package openchat.contracts.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

/** {doc} */
@Serializable
data class ResponseEnvelope<T>(
{body}
)
'''

        required = set(definition.get("required", []))
        rendered: list[tuple[str, str]] = []  # (doc line, code line)
        uses_json_element = False
        for prop, spec in definition["properties"].items():
            kt = self.prop_type(spec, stem)
            if "JsonElement" in kt:
                uses_json_element = True
            if prop in required:
                default = ""
            elif kt.endswith("?"):
                default = " = null"
            elif kt.startswith("List<"):
                default = " = emptyList()"
            elif kt == "JsonElement":
                # optional open object: tolerate absence; explicit null decodes as absent
                kt = "JsonElement?"
                default = " = null"
            else:
                # optional scalar/ref property: absent on the wire -> null on decode
                # (missing-vs-null distinction is enforced by schema validation)
                kt = kt + "?"
                default = " = null"
            doc_line = (spec.get("description") or "").replace("\n", " ")
            code_line = f'    @SerialName("{prop}")\n    val {_camel(prop)}: {kt}{default},'
            rendered.append((f"    /** {doc_line} */" if doc_line else "", code_line))

        imports = ["import kotlinx.serialization.Serializable", "import kotlinx.serialization.SerialName"]
        if uses_json_element:
            imports.append("import kotlinx.serialization.json.JsonElement")
        body = "\n".join(
            (f"{doc_line}\n" if doc_line else "") + code_line for doc_line, code_line in rendered
        ).rstrip(",")
        class_doc = f"/** {doc} */\n" if doc else ""
        return f'''package openchat.contracts.model

{chr(10).join(imports)}

{class_doc}@Serializable
data class {name}(
{body}
)
'''
