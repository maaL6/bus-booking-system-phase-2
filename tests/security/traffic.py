"""Private HAR capture and evidence reconciliation."""
from collections import Counter
from dataclasses import dataclass
from datetime import datetime, timezone
from http.client import HTTPConnection
from urllib.parse import parse_qsl, urlencode, urlsplit
import json
import re
import time

ORIGIN = "http://fixture.invalid"
SELF_CHECK = "/__passive_self_check"
METHODS = {"GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "TRACE"}


def operations(openapi):
    return {f"{method.upper()} {path}"
            for path, item in openapi["paths"].items()
            for method in item if method.upper() in METHODS}


def template(method, url, scope):
    path = urlsplit(url).path
    exact = f"{method} {path}"
    if exact in scope:
        return exact
    for operation in sorted(scope):
        pattern = re.sub(r"\\\{[^}]*?\\\}", "[^/]+", re.escape(operation))
        if re.fullmatch(pattern, exact):
            return operation
    return None


def headers(items):
    return [{"name": name, "value": value} for name, value in items]


@dataclass
class Response:
    status: int
    headers: dict
    body: str

    def data(self):
        try:
            return json.loads(self.body)
        except ValueError:
            return None


def entry(method, path, request_headers, body, response_headers, response, elapsed):
    target = ORIGIN + path
    request = {
        "method": method, "url": target, "httpVersion": "HTTP/1.1",
        "headers": headers([("Host", urlsplit(ORIGIN).netloc), *request_headers]),
        "cookies": [], "queryString": headers(parse_qsl(urlsplit(path).query)),
        "headersSize": -1, "bodySize": len(body.encode()),
    }
    if body:
        request["postData"] = {"mimeType": dict(request_headers)["Content-Type"], "text": body}
    return {
        "startedDateTime": datetime.now(timezone.utc).isoformat(),
        "time": elapsed, "request": request,
        "response": {
            "status": response.status, "statusText": "",
            "httpVersion": "HTTP/1.1", "headers": headers(response_headers), "cookies": [],
            "content": {"size": len(response.body.encode()), "text": response.body,
                        "mimeType": response.headers.get("content-type", "")},
            "redirectURL": "", "headersSize": -1, "bodySize": len(response.body.encode()),
        },
        "cache": {}, "timings": {"send": 0, "wait": elapsed, "receive": 0},
    }


def exchange(port, method, path, payload=None, token=None):
    body = json.dumps(payload, ensure_ascii=True) if payload is not None else ""
    request_headers = {"Accept": "application/json"}
    if payload is not None:
        request_headers.update({"Content-Type": "application/json", "Content-Length": str(len(body))})
    if token:
        request_headers["Authorization"] = "Bearer " + token
    connection = HTTPConnection("127.0.0.1", port, timeout=15)
    start = time.monotonic()
    try:
        connection.request(method, path, body or None, request_headers)
        raw = connection.getresponse()
        response_headers = raw.getheaders()
        response = Response(raw.status, {k.lower(): v for k, v in response_headers},
                            raw.read().decode("utf-8", errors="replace"))
    finally:
        connection.close()
    captured = entry(method, path, list(request_headers.items()), body,
                     response_headers, response, round((time.monotonic() - start) * 1000))
    return response, captured


def archive(entries):
    sentinel = Response(200, {"content-type": "text/html"}, "<html><body>Passive scan control</body></html>")
    control = entry("GET", SELF_CHECK, [], "", list(sentinel.headers.items()), sentinel, 0)
    return {"log": {"version": "1.2", "creator": {"name": "Bus Booking security suite", "version": "1"},
                    "entries": [*entries, control]}}


def exchange_key(message):
    req = message["request"]
    return req["method"], req["url"], int(message["response"]["status"])


def reconcile(sent, exported, scope):
    expected = Counter(map(exchange_key, sent))
    observed = Counter(map(exchange_key, exported))
    # Report only operation templates and status groups. Decode nothing from the raw URL.
    processed = set()
    for (method, url, status), count in (expected & observed).items():
        operation = template(method, url, scope)
        if operation and count:
            processed.add(operation)
    return {
        "sent": sum(expected.values()), "exported": sum(observed.values()),
        "missing": sum((expected - observed).values()),
        "unexpected": sum((observed - expected).values()), "operations": sorted(processed),
    }


def filter_alerts(raw, scope):
    findings = Counter()
    sentinel = False
    for site in raw["site"]:
        for alert in site["alerts"]:
            rule, risk, confidence = (str(int(alert[field])) for field in ("pluginid", "riskcode", "confidence"))
            for instance in alert["instances"]:
                url = instance["uri"]
                if urlsplit(url).path == SELF_CHECK:
                    sentinel |= rule == "10021"
                    continue
                operation = template(instance["method"], url, scope) or "UNMAPPED"
                findings[rule, risk, confidence, operation] += 1
    return sentinel, [
        {"rule_id": rule, "risk": int(risk), "confidence": int(confidence),
         "operation": operation, "instances": count, "status": "REVIEW"}
        for (rule, risk, confidence, operation), count in sorted(findings.items())
    ]


def with_query(path, **params):
    return f"{path}?{urlencode(params)}"
