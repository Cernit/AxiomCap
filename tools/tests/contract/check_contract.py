"""Validate the 3.1 contract, wire examples and optional live synthetic results."""
import argparse
import json
import re
from collections import Counter
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator
from openapi_spec_validator import validate

ROOT = Path(__file__).resolve().parents[3]
DESIGN = ROOT / "docs/design"
OPERATIONS = {
    "bytes_transform", "bytes_smart_decode", "protobuf_types", "records_protobuf",
    "rules_preview", "scripts_check", "scripts_test", "plugin_actions",
    "plugin_tool", "plugin_transform", "plugin_inspect", "plugin_session",
}


def resolve(spec, data):
    if "$ref" in data:
        for key in data["$ref"].split("/")[1:]:
            spec = spec[key]
        return spec
    return data


def android_inventory(kotlin):
    # Only identifiers belong to the contract. Labels may be literals, resource
    # IDs or calls such as uiText(...), whose closing parenthesis is inside the map.
    enum = re.search(r"\benum\s+class\s+Feature\b[^{]*\{(.*?);", (kotlin / "Features.kt").read_text(), re.DOTALL)
    if not enum:
        raise ValueError("Cannot locate the Feature enum in Features.kt")
    features = set(re.findall(r"^\s*([A-Z][A-Z_0-9]*)\s*\(", enum[1], re.MULTILINE))
    kinds = re.search(
        r"\bval\s+pluginKinds\s*(?:get\(\)\s*)?=\s*linkedMapOf\s*\((.*?)^\)",
        (kotlin / "Plugins.kt").read_text(), re.MULTILINE | re.DOTALL,
    )
    if not kinds:
        raise ValueError("Cannot locate the pluginKinds map in Plugins.kt")
    contributions = set(re.findall(r'"(\w+)"\s+to\b', kinds[1]))
    return features, contributions


def check_inventory(spec):
    kotlin = ROOT / "app/src/main/java/dev/axiomcap"
    features, contributions = android_inventory(kotlin)
    tools = (ROOT / "engine/analysis_tools.go").read_text().split("var analysisTools = []string{")[1].split("}")[0]
    if set(re.findall(r'"(\w+)"', tools)) != OPERATIONS - {"protobuf_types"}:
        raise ValueError("Update the engine tool list and cases together")
    if spec["security"] != [{"computer": []}] or spec["components"]["securitySchemes"]["computer"]["type"] != "mutualTLS":
        raise ValueError("Phone API requires mTLS")
    if any("security" in path["post"] for path in spec["paths"].values()):
        raise ValueError("Routes must share the device identity requirement")
    # The first column keeps stable IDs in comments so the displayed labels can change.
    text = (ROOT / "docs/features.md").read_text()
    rows = Counter(re.findall(r'^\|[^|\n]*<!-- feature ([A-Z][A-Z_0-9]*) -->[ \t]*\|', text, re.MULTILINE))
    duplicates = {name for name, count in rows.items() if count > 1}
    if not features or rows.keys() != features or duplicates:
        raise ValueError("Android entries in docs/features.md", {
            "missing": sorted(features - rows.keys()), "unknown": sorted(rows.keys() - features),
            "duplicates": sorted(duplicates),
        })
    mentioned = set(re.findall(r"`([a-zA-Z_0-9]+)`", text))
    operations = {path["post"]["operationId"] for path in spec["paths"].values()}
    missing = (operations | contributions) - mentioned
    if missing or not contributions:
        raise ValueError("Missing tool or plugin kind in inventory", missing)
    # Every Android preference document must have a public patch schema.
    store = (kotlin / "WorkspaceSettings.kt").read_text().split("private val keys = mapOf(")[1].split("fun revision(")[0]
    domains = {domain: set(re.findall(r'"(\w+)"', fields)) for domain, fields in
               re.findall(r'"(\w+)" to listOf\(([^)]*)\)', store)}
    names = set(spec["components"]["schemas"]["ConfigDomain"]["enum"])
    if names != domains.keys():
        raise ValueError("Android and v1 configuration domains differ", names.symmetric_difference(domains))
    preview = spec["paths"]["/v1/config_preview"]["post"]["requestBody"]["content"]["application/json"]["schema"]
    patches = {case["properties"]["domain"]["const"]: resolve(spec, case["properties"]["patch"])
               for case in preview["oneOf"] if "domain" in case["properties"]}
    for name, fields in domains.items():
        if set(patches[name]["properties"]) != fields:
            raise ValueError("Android and v1 configuration fields differ", name, fields)
    print(f"Settings: {len(domains)} named domains and the default capture document")
    print(f"Inventory: {len(features)} Android entries, {len(contributions)} contribution kinds, {len(operations)} operations")


def check(spec, filename, tools):
    examples = json.loads(filename.read_text())
    if tools and (len(examples) != len(OPERATIONS) or {sample["operation"] for sample in examples} != OPERATIONS):
        raise ValueError("Missing or duplicate analysis tool example")
    for item in examples:
        op = item["operation"]
        path = spec["paths"]["/v1/" + op]["post"]
        for key, part in [("request", path["requestBody"]), ("response", path["responses"]["200"])]:
            schema = resolve(spec, part)["content"]["application/json"]["schema"]
            validator = Draft202012Validator({"components": spec["components"], "allOf": [schema]})
            error = next(validator.iter_errors(item[key]), None)
            if error:
                raise ValueError(f"{filename.name} {op} {key} {error.json_path}: {error.message}")
            if tools and key == "request" and validator.is_valid({**item[key], "filePath": "/unexpected"}):
                raise ValueError(f"Unrestricted input object for {op}")
    print(f"{filename.name}: {len(examples)} request/response pairs")
    return examples


def comparable(examples):
    # Preserve identity across requests and replies (including reused records,
    # versions, devices and action references) without storing live identifiers.
    identities = {}

    def normalize(value, key=""):
        if isinstance(value, dict):
            return {k: normalize(value[k], k) for k in sorted(value)}
        if isinstance(value, list):
            return [normalize(item) for item in value]
        if key in {"instanceId", "sessionId", "recordId", "version", "schemaVersion", "actionRef"} and \
                re.fullmatch(r"[0-9a-f]{24}(?:[0-9a-f]{8})?", value):
            return identities.setdefault(value, len(identities))
        return value

    result = normalize({item["operation"]: item for item in examples})
    # QuickJS elapsed time and protojson's optional whitespace can vary by run.
    result["scripts_test"]["response"]["preview"].pop("durationMs")
    view = result["records_protobuf"]["response"]["view"]
    view["JSON"] = json.loads(view["JSON"])
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", type=Path)
    parser.add_argument("--live-snapshot", type=Path, help="Check the synthetic Android and Codex pairs produced by integration/desktop.py")
    args = parser.parse_args()
    spec = yaml.safe_load((DESIGN / "remote-v1.yaml").read_text())
    validate(spec)
    for route, path in spec["paths"].items():
        if "/v1/" + path["post"]["operationId"] != route:
            raise ValueError(route)
    print(f"OpenAPI {spec['info']['version']}: {len(spec['paths'])} paths")
    check_inventory(spec)
    documented = check(spec, DESIGN / "remote-v1-tools.json", True)
    check(spec, DESIGN / "remote-v1-mutations.json", False)
    if args.live_snapshot:
        actual = check(spec, args.live_snapshot, False)
        required = {"records_list", "records_get", "records_body", "records_explore", "session_get", "records_analyze",
                    "records_tags", "records_messages", "records_checks", "records_fields", "plugins_list",
                    "config_get", "config_preview", "config_apply"}
        missing = required - {example["operation"] for example in actual}
        if missing:
            raise ValueError("Missing live examples", missing)
    if args.live:
        actual = comparable(check(spec, args.live, True))
        expected = comparable(documented)
        for op in sorted(OPERATIONS):
            if expected[op] != actual[op]:
                raise ValueError(f"{op}: fixture results differ from documented examples")
        print("Live requests, results and reference relationships match the documented fixtures.")
