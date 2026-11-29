"""Isolated stock-client transport overrides over the canonical Compose services.

Only the explicitly invoked acceptance runner starts official Tor/onion services.
Local recovery/archive/product controls start their selected internal services.
Authors: Стефан Колесников and GPT-6.1 Sol.
"""
import importlib.util
from pathlib import Path


def deployment(root, evidence, environment):
    root, evidence = Path(root).resolve(), Path(evidence).resolve()
    source = root / 'test/controlled/deployment.py'
    spec = importlib.util.spec_from_file_location('controlled_deployment', source)
    common = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(common)
    services = common.stock_services(root, evidence, 'transport', environment=environment)
    user = environment['ONIONALL_RUNTIME_USER']
    storm = environment.get('ONIONALL_STORM_IMAGE', 'onionall-storm:3.1.0-jre25-cleanup2')
    for name in ('frontier', 'crawler', 'probe'):
        services[name]['user'] = user
    for name in ('crawler', 'probe'):
        services[name]['image'] = storm
    services['frontier-init']['environment']['ONIONALL_RUNTIME_USER'] = user
    relative = evidence.relative_to(root).as_posix()
    services['crawler']['volumes'] = [
        str(evidence) + ':/workspace/' + relative + ':ro',
        str(root / 'crawler-conf.yaml') + ':/workspace/crawler-conf.yaml:ro',
        str(root / 'scripts/runners/run-tor-crawl-container.sh') + ':/workspace/scripts/runners/run-tor-crawl-container.sh:ro',
        str(root / 'test/transport/network_probe.py') + ':/workspace/test/transport/network_probe.py:ro',
        str(evidence) + ':/evidence', str(evidence) + ':/state',
    ]
    services['probe']['volumes'] = [str(evidence) + ':/evidence', str(evidence) + ':/state']
    services['tor-state-init'] = {
        'image': 'onionall-brawler-tor:0.4.9.11-obfs4-deb12u1',
        'environment': {'ONIONALL_RUNTIME_USER': user},
        'entrypoint': ['python3', '/usr/local/lib/tor-state-init.py'],
        'volumes': ['onion-state:/onion-state'],
    }
    services['fixture'] = {
        'image': 'python:3.12-slim', 'user': user,
        'entrypoint': ['python3', '-B', '/tests/fixture.py', '--log', '/evidence/requests.jsonl'],
        'volumes': [str(root / 'test/transport/fixture.py') + ':/tests/fixture.py:ro', str(evidence) + ':/evidence'],
        'networks': ['fixture'], 'read_only': True, 'cap_drop': ['ALL'],
        'security_opt': ['no-new-privileges:true'], 'tmpfs': ['/tmp'],
        'healthcheck': {'test': ['CMD', 'python3', '-c',
            "import urllib.request; assert urllib.request.urlopen('http://localhost:8080/health', timeout=2).read() == b'ready'"],
            'interval': '2s', 'timeout': '3s', 'retries': 20},
    }
    services['onion'] = {
        'profiles': ['tor'], 'platform': 'linux/amd64',
        'image': 'onionall-brawler-tor:0.4.9.11-obfs4-deb12u1',
        'build': {'context': str(root), 'dockerfile': 'docker/tor/Dockerfile'},
        'user': user, 'command': ['-f', '/etc/tor/torrc.onion'],
        'volumes': ['onion-state:/var/lib/tor',
            '${ONIONALL_BRIDGES_FILE:-./.secrets/tor/bridges.conf}:/run/secrets/tor-bridges:ro'],
        'networks': ['fixture', 'outbound'], 'cap_drop': ['ALL'],
        'security_opt': ['no-new-privileges:true'], 'read_only': True, 'tmpfs': ['/tmp'],
        'depends_on': {'tor-state-init': {'condition': 'service_completed_successfully'},
            'fixture': {'condition': 'service_healthy'}}, 'stop_grace_period': '30s',
    }
    return {'services': services, 'volumes': {'onion-state': {}}, 'networks': {'fixture': {'internal': True}}}
