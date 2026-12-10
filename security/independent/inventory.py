#!/usr/bin/env python3
"""Compare legacy Semgrep-gate Java selectors with target Surefire evidence."""
import ast
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

suite = Path(sys.argv[1])
reports = Path(sys.argv[2])
results = {}
for file in sorted(reports.glob('TEST-*.xml')):
    for case in ET.parse(file).getroot().findall('testcase'):
        cls = case.get('classname', '').rsplit('.', 1)[-1].split('$')[0]
        method = case.get('name', '').split('(')[0]
        outcome = next((x for x in ('failure', 'error', 'skipped') if case.find(x) is not None), 'passed')
        results.setdefault(cls, {}).setdefault(method, []).append(outcome)
if not results:
    raise SystemExit('No Surefire testcase evidence')
module = ast.parse((suite / 'security/semgrep/run.py').read_text())
groups = {}
for node in module.body:
    if not isinstance(node, ast.Assign) or not isinstance(node.targets[0], ast.Name):
        continue
    group = node.targets[0].id
    if group not in ('TESTS', 'GATEWAY_TESTS'):
        continue
    entries = []
    for selector in ast.literal_eval(node.value):
        cls, _, spec = selector.partition('#')
        cls = cls.split('$')[0]
        for method in spec.split('+') if spec else ['*']:
            matched = results.get(cls, {})
            outcomes = [o for values in matched.values() for o in values] if method == '*' else matched.get(method, [])
            entries.append({'class': cls, 'method': method, 'observed_in_target_tests': bool(outcomes), 'outcomes': sorted(set(outcomes))})
    groups[group] = entries
if len(groups) != 2:
    raise SystemExit('Legacy test selectors missing')
output = {'note': 'Matches test class and method names in target Surefire reports; this is not proof of equivalent assertions. Wildcard entries count a class once.', 'groups': groups}
(reports / 'legacy-selector-inventory.json').write_text(json.dumps(output, indent=2) + '\n')
for name, rows in groups.items():
    print(name, sum(row['observed_in_target_tests'] for row in rows), '/', len(rows), 'legacy selectors observed')
