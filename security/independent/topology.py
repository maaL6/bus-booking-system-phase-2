#!/usr/bin/env python3
"""Record deployment facts; absence of an in-repository gateway is not proof of external exposure."""
import json
from pathlib import Path

root = Path('candidate')
compose = (root / 'compose.yaml').read_text()
settings = (root / 'src/main/resources/application.properties').read_text()
security = (root / 'src/main/java/com/example/busbooking/security/SecurityConfig.java').read_text()
facts = {
    'gateway_module_in_target': (root / 'gateway').is_dir(),
    'compose_publishes_backend_8086_to_8085': '"8086:8085"' in compose,
    'compose_publishes_postgresql_5435_to_5432': '"5435:5432"' in compose,
    'compose_publishes_mailpit_8026_to_8025': '"8026:8025"' in compose,
    'compose_enables_dev_profile': 'SPRING_PROFILES_ACTIVE: dev' in compose,
    'application_declares_ssl_enabled': any(line.strip().startswith('server.ssl.enabled=') and line.strip().endswith('true') for line in settings.splitlines()),
    'backend_installs_auth_rate_filter': 'new AuthRateLimitFilter' in security,
    'backend_default_deny': 'access.anyRequest().denyAll()' in security,
}
report = {'facts': facts, 'scope': 'Repository Compose and backend configuration only. External proxies, TLS termination, network restrictions, and production deployment were not inspected.',
          'sources': ['compose.yaml', 'src/main/resources/application.properties', 'src/main/java/com/example/busbooking/security/SecurityConfig.java'],
          'risks': ['Without an independently configured TLS terminator, published HTTP traffic including credentials can be intercepted.', 'Directly published database and Mailpit ports may expose test services unless network access is restricted.', 'An external gateway may provide additional controls, but cannot be assumed or assessed from this commit.']}
Path('independent-evidence').mkdir(exist_ok=True)
Path('independent-evidence/topology.json').write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps(report, indent=2))
