#!/usr/bin/env python3
"""Measure observed OpenAPI operations by principal without saving request bodies or credentials."""
import collections
import json
import re
import urllib.parse
import urllib.request

METHODS = {'get', 'post', 'put', 'patch', 'delete', 'head', 'options'}
def compile_paths(spec):
    result = {}
    for path, item in spec['paths'].items():
        pattern = '^' + re.sub(r'\\\{[^{}]+\\\}', r'[^/]+', re.escape(path)) + '$'
        for method in METHODS & item.keys():
            result[(method.upper(), path)] = (re.compile(pattern), collections.Counter())
    return result

def observe(operations, message, tokens):
    request = message.get('requestHeader', '')
    parts = request.splitlines()[0].split() if request else []
    if len(parts) < 2:
        return
    method, path = parts[0], urllib.parse.urlsplit(parts[1]).path
    authorization = re.search(r'^authorization:\s*Bearer\s+(\S+)', request, re.I | re.M)
    token = authorization.group(1) if authorization else None
    actor = next((role for role, value in tokens.items() if token == value), 'other-bearer' if token else 'anonymous')
    match = re.search(r'^HTTP/\S+\s+(\d{3})', message.get('responseHeader', ''))
    status = match.group(1) if match else 'no-response'
    for (verb, _), (pattern, counts) in operations.items():
        if method == verb and pattern.fullmatch(path):
            counts[f'{actor}:{status}'] += 1
            break

def main():
    with open('independent-evidence/openapi.json') as source:
        operations = compile_paths(json.load(source))
    with open('/tmp/independent-zap-token') as source:
        tokens = json.load(source)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    start = 0
    while True:
        query = urllib.parse.urlencode({'baseurl': 'http://localhost:8086', 'start': start, 'count': 500})
        with opener.open('http://127.0.0.1:8090/JSON/core/view/messages/?' + query, timeout=90) as response:
            messages = json.load(response)['messages']
        if not messages:
            break
        for message in messages:
            observe(operations, message, tokens)
        start += len(messages)
    rows = [{'method': method, 'path': path, 'observed': dict(counts)}
            for (method, path), (_, counts) in sorted(operations.items())]
    if not rows or not start:
        raise SystemExit('Coverage evidence missing')
    with open('independent-evidence/coverage.json', 'w') as output:
        json.dump({'note': 'Observed traffic is not proof of functional or authorization correctness.', 'messages': start, 'operations': rows}, output, indent=2)
        output.write('\n')
    for actor in ('anonymous', 'user', 'admin'):
        print(f"{actor} observed operations: {sum(any(k.startswith(actor + ':') for k in row['observed']) for row in rows)}/{len(rows)}")

if __name__ == '__main__':
    main()
