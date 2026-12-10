#!/usr/bin/env python3
"""Prepare a disposable user before scanning and later authenticate the ZAP proxy."""
import json
import os
import secrets
import subprocess
import sys
import urllib.parse
import urllib.request

base = 'http://localhost:8086'
direct = urllib.request.build_opener(urllib.request.ProxyHandler({}))
token_file = '/tmp/independent-zap-token'
def post(path, data):
    body = json.dumps(data).encode()
    request = urllib.request.Request(base + path, data=body, headers={'Content-Type': 'application/json'})
    with direct.open(request, timeout=30) as response:
        return json.load(response)

if sys.argv[1] == 'prepare':
    password = secrets.token_hex(12) + 'Aa1!'
    post('/api/auth/register', {'fullName': 'CI Security', 'email': 'independent-ci@example.com', 'password': password, 'phone': '0912345678'})
    subprocess.run(['docker', 'compose', '-f', 'candidate/compose.yaml', '-f', 'suite/security/independent/compose-legacy.yaml', '--env-file', '/tmp/independent-security.env', 'exec', '-T', 'postgres', 'psql', '-v', 'ON_ERROR_STOP=1', '-U', 'busbooking_user', '-d', 'busbooking_dev_fresh', '-c', "UPDATE users SET email_verified=true WHERE email='independent-ci@example.com'"], check=True, stdout=subprocess.DEVNULL)
    token = post('/api/auth/login', {'email': 'independent-ci@example.com', 'password': password})['token']
    print('::add-mask::' + token)
    fd = os.open(token_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'w') as output:
        output.write(token)
    print('Disposable USER prepared before the active scan')
elif sys.argv[1] == 'enable':
    with open(token_file) as source:
        token = source.read()
    print('::add-mask::' + token)
    params = urllib.parse.urlencode({'description': 'disposable-user', 'enabled': 'true', 'matchType': 'REQ_HEADER', 'matchRegex': 'false', 'matchString': 'Authorization', 'replacement': 'Bearer ' + token, 'urlRegex': r'^http://localhost:8086/.*'})
    with direct.open('http://127.0.0.1:8090/JSON/replacer/action/addRule/?' + params, timeout=15) as response:
        assert json.load(response).get('Result') == 'OK'
    code = subprocess.check_output(['curl', '-sS', '--noproxy', '', '-x', 'http://127.0.0.1:8090', '-o', os.devnull, '-w', '%{http_code}', base + '/api/users/me'], text=True)
    if code != '200':
        raise SystemExit('Authenticated proxy check failed: ' + code)
    print('Disposable USER authenticated through ZAP')
else:
    raise SystemExit('Expected prepare or enable')
