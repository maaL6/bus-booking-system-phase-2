"""Resolve the locked Spring Security role matcher order for the admin inventory."""

import json
from pathlib import Path
import re

CONTRACT = Path("docs/openapi.json")
POLICY = Path("src/main/java/com/example/busbooking/security/SecurityConfig.java")
METHODS = {"GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD", "TRACE"}
REQUEST_MATCHER = re.compile(
    r'access\.requestMatchers\((.*?)\)\.(hasRole|hasAnyRole|permitAll)\((.*?)\);', re.DOTALL,
)


def match_path(pattern, path):
    parts = pattern.strip("/").split("/")
    actual = path.strip("/").split("/")
    for index, part in enumerate(parts):
        if part == "**":
            return index == len(parts) - 1
        if index >= len(actual):
            return False
        if part != actual[index] and not (part.startswith("{") and part.endswith("}")):
            return False
    return len(parts) == len(actual)


def resolve_roles(matchers, method, path):
    for arguments, action, role_arguments in matchers:
        registered_method = re.match(r"\s*HttpMethod\.(\w+)\s*,", arguments)
        paths = re.findall(r'"([^"]+)"', arguments)
        if (not registered_method or registered_method[1] == method) and any(
            match_path(pattern, path) for pattern in paths
        ):
            return sorted(re.findall(r'"([^"]+)"', role_arguments)) if action != "permitAll" else ["PUBLIC"]
    return []


def admin_role_policy():
    source = POLICY.read_text()
    if source.count("access.requestMatchers(") != len(matchers := REQUEST_MATCHER.findall(source)):
        raise RuntimeError("Cannot resolve all Spring Security request matchers in the locked policy")
    if "access.anyRequest().denyAll()" not in source:
        raise RuntimeError("Spring Security fallback policy is missing")
    paths = json.loads(CONTRACT.read_text())["paths"]
    decisions = {}
    for route, spec in sorted(paths.items()):
        if not route.startswith("/api/admin/"):
            continue
        expected = ["SUPER_ADMIN"] if route == "/api/admin/users/{userId}/role" else ["ADMIN", "SUPER_ADMIN"]
        for method in sorted(set(spec_key.upper() for spec_key in spec) & METHODS):
            actual = resolve_roles(matchers, method, route)
            decisions[f"{method} {route}"] = {"expected_roles": expected, "observed_roles": actual, "passed": actual == expected}
    if not decisions:
        raise RuntimeError("No administrative operations were found in the locked contract")
    return decisions
