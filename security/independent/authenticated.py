#!/usr/bin/env python3
"""Prepare disposable principals and configure ZAP without disclosing credentials."""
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
    request = urllib.request.Request(base + path, data=json.dumps(data).encode(), headers={'Content-Type': 'application/json'})
    with direct.open(request, timeout=30) as response:
        return json.load(response)

def api(action, values):
    params = urllib.parse.urlencode(values)
    with direct.open('http://127.0.0.1:8090/JSON/replacer/action/' + action + '/?' + params, timeout=15) as response:
        if json.load(response).get('Result') != 'OK':
            raise RuntimeError('ZAP replacer configuration failed')

def proxy_status(path):
    return subprocess.check_output(['curl', '-sS', '--noproxy', '', '-x', 'http://127.0.0.1:8090', '-o', os.devnull, '-w', '%{http_code}', base + path], text=True)

mode = sys.argv[1]
if mode == 'prepare':
    credentials = {}
    for role in ('user', 'admin'):
        email = 'independent-' + role + '@example.com'
        password = secrets.token_hex(12) + 'Aa1!'
        post('/api/auth/register', {'fullName': 'CI Security', 'email': email, 'password': password, 'phone': '0912345678'})
        credentials[role] = (email, password)
    sql = "UPDATE users SET email_verified=true WHERE email IN ('independent-user@example.com','independent-admin@example.com'); UPDATE users SET role_id=(SELECT id FROM roles WHERE name='ADMIN') WHERE email='independent-admin@example.com';"
    subprocess.run(['docker', 'compose', '-f', 'candidate/compose.yaml', '-f', 'suite/security/independent/compose-legacy.yaml', '--env-file', '/tmp/independent-security.env', 'exec', '-T', 'postgres', 'psql', '-v', 'ON_ERROR_STOP=1', '-U', 'busbooking_user', '-d', 'busbooking_dev_fresh', '-c', sql], check=True, stdout=subprocess.DEVNULL)
    tokens = {role: post('/api/auth/login', {'email': email, 'password': password})['token'] for role, (email, password) in credentials.items()}
    for token in tokens.values():
        print('::add-mask::' + token)
    fd = os.open(token_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'w') as output:
        json.dump(tokens, output)
    print('Disposable USER and ADMIN prepared before active scans')
elif mode in ('user', 'admin'):
    with open(token_file) as source:
        tokens = json.load(source)
    for token in tokens.values():
        print('::add-mask::' + token)
    if mode == 'admin':
        api('removeRule', {'description': 'disposable-actor'})
    api('addRule', {'description': 'disposable-actor', 'enabled': 'true', 'matchType': 'REQ_HEADER', 'matchRegex': 'false', 'matchString': 'Authorization', 'replacement': 'Bearer ' + tokens[mode], 'urlRegex': r'^http://localhost:8086/.*'})
    profile = proxy_status('/api/users/me')
    admin = proxy_status('/api/admin/bookings')
    expected_admin = '200' if mode == 'admin' else '403'
    print(f'{mode.upper()} proxy checks: profile={profile}, admin bookings={admin}')
    if profile != '200' or admin != expected_admin:
        raise SystemExit('Authenticated role check failed')
else:
    raise SystemExit('Expected prepare, user, or admin')
