#!/usr/bin/env python3
"""Summarize ZAP request coverage without writing request headers or bodies."""
import collections
import json
import re
import urllib.parse
import urllib.request

with open('/tmp/openapi.json', encoding='utf-8') as source:
    spec = json.load(source)

operations = {}
for path, item in spec['paths'].items():
    pattern = '^' + re.sub(r'\\\{[^{}]+\\\}', r'[^/]+', re.escape(path)) + '$'
    for method in ('get', 'post', 'put', 'patch', 'delete', 'head', 'options'):
        if method in item:
            operations[(method.upper(), path)] = (re.compile(pattern), collections.Counter())

start = 0
while True:
    query = urllib.parse.urlencode({'baseurl': 'http://127.0.0.1:8086', 'start': start, 'count': 500})
    with urllib.request.urlopen('http://127.0.0.1:8090/JSON/core/view/messages/?' + query, timeout=30) as response:
        messages = json.load(response)['messages']
    if not messages:
        break
    for message in messages:
        request = message.get('requestHeader', '')
        first = request.splitlines()[0].split() if request else []
        if len(first) < 2:
            continue
        method, path = first[0], urllib.parse.urlsplit(first[1]).path
        authenticated = bool(re.search(r'^authorization:\s*bearer\s+\S+', request, re.I | re.M))
        status_match = re.search(r'^HTTP/\S+\s+(\d{3})', message.get('responseHeader', ''))
        status = status_match.group(1) if status_match else 'no-response'
        for (verb, _), (pattern, counts) in operations.items():
            if method == verb and pattern.fullmatch(path):
                counts[('bearer' if authenticated else 'unauthenticated') + ':' + status] += 1
                break
    start += len(messages)

rows = [{'method': method, 'path': path, 'observed': dict(counts)}
        for (method, path), (_, counts) in sorted(operations.items())]
with open('zap-report/coverage.json', 'w', encoding='utf-8') as out:
    json.dump({'note': 'Observed traffic only; bearer denotes a Bearer header, not proof of successful authorization.',
               'operations': rows}, out, indent=2)
print('OpenAPI operations:', len(rows), 'observed:', sum(bool(row['observed']) for row in rows))
