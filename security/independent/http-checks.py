#!/usr/bin/env python3
"""Black-box checks through ZAP against the disposable target deployment."""
import json
import sys
import urllib.error
import urllib.request

proxy = urllib.request.ProxyHandler({'http': 'http://127.0.0.1:8090'})
opener = urllib.request.build_opener(proxy)
cases = [
    ('public locations', '/api/locations', {200}),
    ('public trips', '/api/trips', {200}),
    ('anonymous profile', '/api/users/me', {401, 403}),
    ('anonymous bookings', '/api/users/me/bookings', {401, 403}),
    ('anonymous admin', '/api/admin/bookings', {401, 403}),
]
rows = []
for name, path, expected in cases:
    try:
        response = opener.open('http://localhost:8086' + path, timeout=20)
        status = response.status
    except urllib.error.HTTPError as error:
        status = error.code
    rows.append({'case': name, 'path': path, 'status': status, 'expected': sorted(expected), 'pass': status in expected})
with open('independent-evidence/http-checks.json', 'w') as output:
    json.dump(rows, output, indent=2)
    output.write('\n')
for row in rows:
    print(f"{row['case']}: {row['status']} ({'pass' if row['pass'] else 'FAIL'})")
sys.exit(not all(row['pass'] for row in rows))
