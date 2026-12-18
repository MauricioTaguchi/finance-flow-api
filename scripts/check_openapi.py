"""Teste offline do contrato HTTP. Requer apenas a biblioteca padrão do Python."""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = ROOT / "docs/api/openapi.json"
HEALTH = {"/actuator/health" + suffix for suffix in ("", "/liveness", "/readiness")}
MONITORING = HEALTH | {"/actuator/info", "/actuator/metrics", "/actuator/metrics/{requiredMetricName}"}
MAPPING = re.compile(r"@(Get|Post|Put|Patch|Delete)Mapping\b(?:\s*\((.*?)\))?", re.DOTALL)


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def unique_keys(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, f"Chave JSON repetida: {key}")
        result[key] = value
    return result


def controller_routes():
    # Os controladores usam caminhos literais, com prefixo opcional na classe.
    routes = set()
    for source in (ROOT / "src/main/java").rglob("*.java"):
        text = source.read_text(encoding="utf-8")
        if not re.search(r"@RestController\b", text):
            continue
        prefix = re.findall(r'@RequestMapping\(\s*"([^"]+)"\s*\)', text)
        require(len(prefix) == text.count("@RequestMapping") <= 1, f"Mapeamento não suportado em {source}")
        methods = MAPPING.findall(text)
        require(methods, f"Controlador sem métodos reconhecidos em {source}")
        for method, args in methods:
            suffix = re.match(r'\s*(?:(?:value|path)\s*=\s*)?"([^"]*)"', args)
            require(not args or suffix, f"Caminho não literal em {source}: {args}")
            path = (prefix[0] if prefix else "") + (suffix[1] if suffix else "")
            route = (method.lower(), path)
            require(route not in routes, f"Mapeamento duplicado: {route}")
            routes.add(route)
    return routes


def resolve(doc, location):
    require(location.startswith("#/components/"), f"Referência externa: {location}")
    value = doc
    for part in location[2:].split("/"):
        require(part in value, f"Referência ausente: {location}")
        value = value[part]
    return value


def check_refs(doc, node):
    if isinstance(node, dict):
        if "$ref" in node:
            resolve(doc, node["$ref"])
        for child in node.values():
            check_refs(doc, child)
    elif isinstance(node, list):
        for child in node:
            check_refs(doc, child)


def main():
    doc = json.loads(SPEC.read_text(encoding="utf-8"), object_pairs_hook=unique_keys)
    require(doc.get("openapi") == "3.0.3", "Versão OpenAPI inesperada.")
    require(doc.get("security") == [{"Bearer": []}], "A segurança padrão deve exigir Bearer.")
    require(doc["components"]["securitySchemes"]["Bearer"]["scheme"] == "bearer", "Esquema incorreto.")
    check_refs(doc, doc)
    expected = controller_routes() | {("get", path) for path in MONITORING}
    actual = {(verb, path) for path, item in doc["paths"].items() for verb in item}
    require(actual == expected, f"Rotas ausentes: {sorted(expected-actual)}. Rotas extras: {sorted(actual-expected)}")
    identifiers = set()
    for verb, path in sorted(actual):
        operation = doc["paths"][path][verb]
        label = f"{verb.upper()} {path}"
        name = operation.get("operationId")
        require(name and name not in identifiers, f"{label}: operationId ausente ou repetido.")
        identifiers.add(name)
        security = operation.get("security", doc["security"])
        require(security == ([] if path in HEALTH else doc["security"]), f"{label}: segurança incorreta.")
        if "/admin/" in path or (path in MONITORING and path not in HEALTH):
            require(operation.get("x-required-role") == "ADMIN", f"{label}: papel administrativo ausente.")
        params = [resolve(doc, p["$ref"]) if "$ref" in p else p for p in operation.get("parameters", [])]
        variables = {p["name"] for p in params if p["in"] == "path" and p.get("required")}
        require(variables == set(re.findall(r"{([^}]+)}", path)), f"{label}: parâmetros de caminho divergentes.")
        responses = operation["responses"]
        require(any(status.startswith("2") for status in responses), f"{label}: sucesso ausente.")
        if path not in MONITORING:
            require({"401", "429"} <= responses.keys(), f"{label}: erros de autenticação ou cota ausentes.")
        if operation.get("x-required-role"):
            require("403" in responses, f"{label}: 403 ausente.")
    retry = doc["components"]["responses"]["RateLimit"]["headers"]
    require("Retry-After" in retry, "Falta Retry-After na resposta de cota.")
    print(f"OpenAPI válido para {len(actual)} operações locais. Referências e políticas documentadas conferidas.")


if __name__ == "__main__":
    main()
