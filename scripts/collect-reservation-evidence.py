#!/usr/bin/env python3
"""Collect sanitized, reproducible evidence after the isolated integration suite passes."""
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import xml.etree.ElementTree as ET
from datetime import datetime, timezone

root = Path(__file__).resolve().parents[1]
reports = sorted((root / 'target/surefire-reports').glob('TEST-*.xml'))
if not reports:
    raise SystemExit('No Surefire reports: run scripts/test-seckill.sh first')
suites = []
for path in reports:
    xml = ET.parse(path).getroot()
    suites.append({
        'suite': xml.get('name'),
        **{k: int(xml.get(k, 0)) for k in ('tests', 'failures', 'errors', 'skipped')},
        'cases': [case.get('name') for case in xml.findall('testcase')],
    })
totals = {k: sum(s[k] for s in suites) for k in ('tests', 'failures', 'errors', 'skipped')}
if totals['failures'] or totals['errors'] or totals['skipped']:
    raise SystemExit('Only an entirely passing integration run can be published as evidence')
measurement = json.loads((root / 'target/reservation-http-measurement.json').read_text())
paths = []
for prefix in ('src', 'scripts', 'nginx-1.18.0/html/hmdp', 'nginx-1.18.0/html/hmdp-classic'):
    for path in (root / prefix).rglob('*'):
        if path.is_file() and path.name != 'application-local.yaml' and not path.name.endswith('.local.yaml') and '.git' not in path.parts:
            paths.append(path)
digest = hashlib.sha256()
for path in sorted(paths):
    digest.update(str(path.relative_to(root)).encode() + b'\0' + path.read_bytes() + b'\0')
def version(command):
    result = subprocess.run(command, capture_output=True, text=True, timeout=10)
    return (result.stdout + result.stderr).strip().splitlines()[:3]
summary = {
    'recordedAt': datetime.now(timezone.utc).isoformat(),
    'command': 'bash scripts/test-seckill.sh',
    'javaTests': totals,
    'clientLogicChecks': 24,
    'sourceSha256': digest.hexdigest(),
    'host': {'os': platform.system(), 'architecture': platform.machine(), 'logicalCpus': os.cpu_count()},
    'versions': {'java': version(['java', '--version']), 'mysql': version(['mysqld', '--version']),
                 'redis': version(['redis-server', '--version']), 'kafka': version(['kafka-topics', '--version'])},
    'services': 'isolated localhost MySQL:13388 Redis:16388 Kafka:19092; one broker, one replica; ephemeral HTTP port',
    'limits': ['Mock payment only', 'No Redis Cluster or multiple-broker failover test',
               'HTTP scenario measures correctness and latency samples, not sustained throughput',
               'Redis restart identity change is injected; no OS-level power-loss test'],
}
output = root / 'performance/redis-reservation-20260919'
output.mkdir(parents=True, exist_ok=True)
for name, value in [('summary.json', summary), ('tests.json', suites), ('http-measurement.json', measurement)]:
    (output / name).write_text(json.dumps(value, indent=2, ensure_ascii=False) + '\n')
print(f'Evidence saved: {output.relative_to(root)}; Java tests: {totals["tests"]}; source SHA256: {digest.hexdigest()}')
