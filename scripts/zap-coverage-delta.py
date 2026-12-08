#!/usr/bin/env python3
"""Calculate aggregate request counts added after a coverage snapshot."""
import collections
import json
import sys

with open(sys.argv[1], encoding='utf-8') as f:
    before = json.load(f)['operations']
with open(sys.argv[2], encoding='utf-8') as f:
    after = json.load(f)['operations']
index = {(r['method'], r['path']): r['observed'] for r in before}
assert len(index) == len(before) == len(after)
rows = []
for row in after:
    key = (row['method'], row['path'])
    old = collections.Counter(index.pop(key))
    new = collections.Counter(row['observed'])
    if any(new[k] < v for k, v in old.items()):
        raise ValueError(f'Coverage counters decreased for {key}')
    rows.append({'method': key[0], 'path': key[1], 'observed': dict(new - old)})
if index:
    raise ValueError('OpenAPI operations changed between snapshots')
with open(sys.argv[3], 'w', encoding='utf-8') as f:
    json.dump({'note': 'Traffic observed after the USER snapshot, including ADMIN setup and scan; bearer header does not prove authorization.', 'operations': rows}, f, indent=2)
