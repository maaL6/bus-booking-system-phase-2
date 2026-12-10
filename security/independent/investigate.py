#!/usr/bin/env python3
"""Retain safe reproducer metadata for scanner alerts and replay representative GET 500s."""
import hashlib
import json
import re
import secrets
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

api = 'http://127.0.0.1:8090/JSON/core/view/'
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
tokens = json.loads(Path('/tmp/independent-zap-token').read_text())

def fetch(endpoint, query):
    with opener.open(api + endpoint + '/?' + urllib.parse.urlencode(query), timeout=90) as response:
        return json.load(response)

def identify(header):
    found = re.search(r'^authorization:\s*Bearer\s+(\S+)', header, re.I | re.M)
    token = found.group(1) if found else ''
    return next((role for role, value in tokens.items() if token == value), 'anonymous' if not token else 'other')

def replay(url, actor):
    headers = {'Authorization': 'Bearer ' + tokens[actor]} if actor in tokens else {}
    try:
        with opener.open(urllib.request.Request(url, headers=headers), timeout=15) as response:
            return response.status
    except urllib.error.HTTPError as error:
        return error.code
    except (OSError, ValueError) as error:
        return 'error:' + type(error).__name__

alerts = json.loads(Path('independent-evidence/zap-alerts.json').read_text())['alerts']
path_alerts = []
for alert in alerts:
    if alert.get('alert') != 'Path Traversal':
        continue
    msg = fetch('message', {'id': alert['messageId']})['message']
    try:
        body = json.loads(msg.get('requestBody', ''))
    except (ValueError, TypeError):
        body = {}
    selected = {key: str(body[key])[:300] for key in ('name', 'province', 'address') if key in body}
    response = msg.get('responseBody', '')
    replay_result = {'attempted': False}
    if all(isinstance(body.get(key), str) for key in ('name', 'province', 'address')):
        replay_body = {key: body[key] for key in ('name', 'province', 'address')}
        replay_body['name'] = 'Independent replay ' + secrets.token_hex(4)
        request = urllib.request.Request('http://localhost:8086/api/admin/locations', data=json.dumps(replay_body).encode(), headers={'Content-Type': 'application/json', 'Authorization': 'Bearer ' + tokens['admin']})
        try:
            with opener.open(request, timeout=15) as replay_response:
                content = replay_response.read().decode(errors='replace')
                replay_result = {'attempted': True, 'status': replay_response.status, 'response_contains_passwd_marker': 'root:x:0:0:' in content}
        except urllib.error.HTTPError as error:
            content = error.read().decode(errors='replace')
            replay_result = {'attempted': True, 'status': error.code, 'response_contains_passwd_marker': 'root:x:0:0:' in content}
        except OSError as error:
            replay_result = {'attempted': True, 'status': 'error:' + type(error).__name__}
    path_alerts.append({'message_id': alert['messageId'], 'method': alert.get('method'), 'param': alert.get('param'), 'risk': alert.get('risk'), 'confidence': alert.get('confidence'), 'attack': alert.get('attack'), 'reported_evidence': alert.get('evidence'), 'request_fields': selected, 'controlled_replay': replay_result, 'response_bytes': len(response.encode()), 'response_contains_passwd_marker': 'root:x:0:0:' in response, 'response_sha256': hashlib.sha256(response.encode()).hexdigest()})

samples = {}
start = 0
while True:
    data = fetch('messages', {'baseurl': 'http://localhost:8086', 'start': start, 'count': 500})['messages']
    if not data:
        break
    for msg in data:
        header = msg.get('requestHeader', '')
        first = header.splitlines()[0].split() if header else []
        response = msg.get('responseHeader', '')
        if len(first) < 2 or first[0] != 'GET' or not re.search(r'^HTTP/\S+\s+500\b', response):
            continue
        url = first[1]
        parsed = urllib.parse.urlsplit(url)
        if parsed.hostname != 'localhost' or parsed.port != 8086:
            continue
        actor = identify(header)
        key = (parsed.path, actor)
        if key not in samples:
            samples[key] = {'path': parsed.path, 'actor': actor, 'query': parsed.query[:1000], 'original_status': 500, 'replay_status': replay(url, actor)}
    start += len(data)
result = {'note': 'Only synthetic scan traffic; query parameters may be scanner payloads. No authorization headers, cookies, or response bodies are saved. Replay uses one first-seen GET request per path/actor after scanning and can differ as state or timing changes.', 'path_traversal_alerts': path_alerts, 'get_500_samples': list(samples.values())}
Path('independent-evidence/investigation.json').write_text(json.dumps(result, indent=2) + '\n')
print('Path Traversal alerts:', len(path_alerts), 'GET 500 samples:', len(samples), 'reproduced:', sum(x['replay_status'] == 500 for x in samples.values()))
