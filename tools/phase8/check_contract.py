"""Validate the 3.1 contract, wire examples and optional live synthetic results."""
import argparse
import json
import re
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator
from openapi_spec_validator import validate

ROOT = Path(__file__).resolve().parents[2]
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


def check_inventory(spec):
    kotlin = ROOT / "app/src/main/java/dev/axiomcap"
    feature_source = (kotlin / "Features.kt").read_text().split("internal enum class Feature(")[1].split(";")[0]
    features = set(re.findall(r'^    ([A-Z_]+)\("', feature_source, re.MULTILINE))
    kinds = (kotlin / "Plugins.kt").read_text().split("val pluginKinds = linkedMapOf(")[1].split(")")[0]
    contributions = set(re.findall(r'"(\w+)" to ', kinds))
    tools = (ROOT / "engine/analysis_tools.go").read_text().split("var analysisTools = []string{")[1].split("}")[0]
    if set(re.findall(r'"(\w+)"', tools)) != OPERATIONS - {"protobuf_types"}:
        raise ValueError("Update the engine tool list and cases together")
    if spec["security"] != [{"computer": []}] or spec["components"]["securitySchemes"]["computer"]["type"] != "mutualTLS":
        raise ValueError("Phone API requires mTLS")
    if any("security" in path["post"] for path in spec["paths"].values()):
        raise ValueError("Routes must share the device identity requirement")
    text = (DESIGN / "KOTLIN-INVENTORY.md").read_text().split("### 跨端任务清单")[1].split("## 9.")[0]
    rows = re.findall(r'^\| `([A-Z_]+)`', text, re.MULTILINE)
    if not features or set(rows) != features or len(rows) != len(features):
        raise ValueError("Missing or duplicate Android entry", features.symmetric_difference(rows))
    mentioned = set(re.findall(r"`([a-zA-Z_]+)`", text))
    operations = {path["post"]["operationId"] for path in spec["paths"].values()}
    missing = (operations | contributions) - mentioned
    if missing or not contributions:
        raise ValueError("Missing tool or plugin kind in inventory", missing)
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
    if args.live:
        actual = comparable(check(spec, args.live, True))
        expected = comparable(documented)
        for op in sorted(OPERATIONS):
            if expected[op] != actual[op]:
                raise ValueError(f"{op}: fixture results differ from documented examples")
        print("Live requests, results and reference relationships match the documented fixtures.")
