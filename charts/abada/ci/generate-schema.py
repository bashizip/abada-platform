#!/usr/bin/env python3
"""Regenerate values.schema.json from values.yaml plus the rules below.

Every object in values.yaml becomes a closed object (additionalProperties:
false) so a misspelt key or a plain-text password is rejected at install
time, except the free-form maps listed in OPEN. Run from charts/abada:

    python3 ci/generate-schema.py
"""
import json
import pathlib
import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent
values = yaml.safe_load((ROOT / "values.yaml").read_text())

# Free-form maps and Kubernetes structures passed through as-is.
OPEN = {
    "annotations", "podAnnotations", "nodeSelector", "affinity", "resources",
    "podSecurityContext", "containerSecurityContext", "requests", "limits",
}
# Environment maps: names that look like credentials are rejected; those
# belong in a Secret.
ENV_MAPS = {"env"}
SECRET_NAME = "(?i)(PASSWORD|SECRET|TOKEN|CREDENTIAL|(^|_)KEY$|API_KEY|PRIVATE)"


def schema_for(key, value):
    if key in ENV_MAPS:
        return {
            "type": "object",
            "description": "Non-secret environment variables (name: value).",
            "propertyNames": {"not": {"pattern": SECRET_NAME}},
            "additionalProperties": {"type": ["string", "number", "boolean"]},
        }
    if key in OPEN:
        return {"type": "object"}
    if isinstance(value, bool):
        return {"type": "boolean"}
    if isinstance(value, int):
        return {"type": "integer"}
    if isinstance(value, float):
        return {"type": "number"}
    if isinstance(value, str):
        return {"type": "string"}
    if isinstance(value, list):
        return {"type": "array"}
    if isinstance(value, dict):
        return {
            "type": "object",
            "additionalProperties": False,
            "properties": {k: schema_for(k, v) for k, v in value.items()},
        }
    return {}


schema = schema_for("", values)
schema["$schema"] = "http://json-schema.org/draft-07/schema#"
schema["title"] = "Abada Helm chart values"
p = schema["properties"]

non_empty = {"type": "string", "minLength": 1}
secret_name = {
    "type": "string",
    "minLength": 1,
    "pattern": "^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$",
    "description": "Name of an existing Secret in the release namespace.",
}
optional_secret_name = {
    "type": "string",
    "pattern": "^$|^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$",
}

schema["required"] = ["host", "database", "oidc", "files"]
p["host"] = {
    "type": "string",
    "minLength": 1,
    "pattern": "^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$",
    "description": "Public host name of the installation.",
}
p["scheme"] = {"type": "string", "enum": ["https", "http"]}

db = p["database"]
db["required"] = ["url", "existingSecret"]
db["properties"]["url"] = {
    "type": "string",
    "pattern": "^jdbc:postgresql://.+",
    "not": {"pattern": "(?i)password="},
    "description": "JDBC URL of the external PostgreSQL, without a password.",
}
db["properties"]["existingSecret"] = secret_name

oidc = p["oidc"]
oidc["required"] = ["issuerUri"]
oidc["properties"]["issuerUri"] = {
    "type": "string",
    "pattern": "^https?://[^\\s]+$",
    "description": "OIDC issuer (the iss claim of access tokens).",
}
oidc["properties"]["jwkSetUri"] = {"type": "string", "pattern": "^$|^https?://[^\\s]+$"}
oidc["properties"]["audience"] = non_empty
oidc["properties"]["keycloakAdmin"]["properties"]["existingSecret"] = optional_secret_name

files = p["files"]
files["required"] = ["existingSecret"]
files["properties"]["existingSecret"] = secret_name
files["properties"]["endpoint"] = {"type": "string", "pattern": "^$|^https?://[^\\s]+$"}
files["properties"]["bucket"] = non_empty

p["rustfs"]["properties"]["existingSecret"] = optional_secret_name
p["ai"]["properties"]["existingSecret"] = optional_secret_name
p["ai"]["properties"]["encryptionKey"]["properties"]["existingSecret"] = optional_secret_name

aw = p["agentWorker"]["properties"]
aw["auth"]["properties"]["mode"] = {"type": "string", "enum": ["oidc", "token"]}
aw["auth"]["properties"]["existingSecret"] = optional_secret_name
aw["providerSecret"] = optional_secret_name

# extraEnv: Kubernetes EnvVar entries; a credential-like name needs valueFrom.
extra_env = {
    "type": "array",
    "items": {
        "type": "object",
        "required": ["name"],
        "properties": {"name": non_empty},
        "if": {"properties": {"name": {"pattern": SECRET_NAME}}},
        "then": {
            "required": ["valueFrom"],
            "not": {"required": ["value"]},
        },
    },
}
p["engine"]["properties"]["extraEnv"] = extra_env
aw["extraEnv"] = extra_env

# Migration Job and graceful shutdown (M7 C2).
eng = p["engine"]["properties"]
eng["migration"]["properties"]["waitTimeoutSeconds"] = {"type": "integer", "minimum": 30}
eng["migration"]["properties"]["job"]["properties"]["serviceAccountName"] = {
    "type": "string",
    "pattern": "^$|^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$",
}
for key in ("preStopSleepSeconds", "drainTimeoutSeconds", "requestTimeoutSeconds"):
    eng["shutdown"]["properties"][key] = {"type": "integer", "minimum": 0}
eng["terminationGracePeriodSeconds"] = {"type": "integer", "minimum": 10}

# Autoscaling bounds.
for comp in ("engine", "agentWorker"):
    a = p[comp]["properties"]["autoscaling"]["properties"]
    a["minReplicas"] = {"type": "integer", "minimum": 1}
    a["maxReplicas"] = {"type": "integer", "minimum": 1}
    a["targetCPUUtilizationPercentage"] = {"type": "integer", "minimum": 1, "maximum": 100}
p["engine"]["properties"]["autoscaling"]["properties"]["pendingWork"]["properties"]["targetAverageValue"] = {
    "type": ["string", "integer"]
}

ing = p["ingress"]["properties"]["tls"]["properties"]
ing["certManager"]["properties"]["kind"] = {"type": "string", "enum": ["ClusterIssuer", "Issuer"]}

for key in ("database", "objectStore", "oidc", "models"):
    rule = p["networkPolicy"]["properties"]["egress"]["properties"][key]["properties"]
    rule["ports"] = {"type": "array", "items": {"type": "integer", "minimum": 1, "maximum": 65535}}

(ROOT / "values.schema.json").write_text(json.dumps(schema, indent=2) + "\n")
print("wrote values.schema.json")
