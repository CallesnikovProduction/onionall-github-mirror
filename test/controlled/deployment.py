"""Explicit stock-client fixture overrides for the canonical deployment.

The generated file belongs to one isolated evidence directory. Production never
selects these stock RPC clients or the stock server; its capability requirement
is unchanged. Authors: Стефан Колесников and GPT-6.1 Sol.
"""
import argparse
import json
import os
from pathlib import Path


def stock_services(root, evidence, scenario='controlled', environment=None):
    """Reuse canonical storage/isolation; replace only legacy fixture entrypoints."""
    root, evidence = Path(root).resolve(), Path(evidence).resolve()
    if not evidence.is_relative_to(root / '.runtime'):
        raise ValueError('Fixture evidence must remain under the checkout .runtime')
    if scenario not in {'controlled', 'transport'}:
        raise ValueError('Unknown stock-client fixture scenario')
    relative = evidence.relative_to(root).as_posix()
    environment = os.environ if environment is None else environment
    user = environment.get('ONIONALL_RUNTIME_USER', '1000:1000')
    storm = environment.get('ONIONALL_STORM_IMAGE', 'onionall-storm:3.1.0-jre25-cleanup2')
    artifact = 'crawler-' + scenario + '.jar'
    runner = 'run-controlled-crawl-container.sh' if scenario == 'controlled' else 'run-tor-crawl-container.sh'
    services = {
        'frontier-init': {
            'image': 'crawlercommons/url-frontier:2.4',
            'environment': {'ONIONALL_RUNTIME_USER': user},
            'entrypoint': ['/bin/sh', '-ec',
                           'mkdir -p /crawldir/rocksdb; chown "$$ONIONALL_RUNTIME_USER" /crawldir /crawldir/rocksdb'],
        },
        'frontier': {
            'image': 'crawlercommons/url-frontier:2.4', 'user': user,
            'entrypoint': ['java', '-jar', '/home/urlfrontier/urlfrontier-service.jar',
                           'rocksdb.path=/crawldir/rocksdb'],
            'healthcheck': {'test': ['CMD', '/bin/bash', '-ec', ': > /dev/tcp/127.0.0.1/7071'],
                            'interval': '2s', 'timeout': '3s', 'start_period': '5s', 'retries': 20},
        },
        'crawler': {
            'image': storm, 'working_dir': '/workspace',
            'environment': {'ONIONALL_RUN_REL': relative},
            'volumes': [str(root) + ':/workspace:ro', str(evidence) + ':/evidence', str(evidence) + ':/state'],
            'entrypoint': ['/bin/sh', '-ec',
                           "tr -d '\\r' < /workspace/scripts/runners/" + runner
                           + ' > /tmp/crawl-container.sh; exec /bin/bash /tmp/crawl-container.sh'],
        },
        'probe': {
            'image': storm, 'working_dir': '/workspace',
            'volumes': [str(root) + ':/workspace:ro', str(evidence) + ':/evidence', str(evidence) + ':/state'],
            'entrypoint': ['java', '-cp', '/apache-storm/lib/*:/apache-storm/lib-common/*:/evidence/' + artifact,
                           'dev.onionall.brawler.' + scenario + '.FrontierProbe'],
        },
    }
    if scenario == 'controlled':
        services['fixture'] = {
            'image': 'python:3.12-slim', 'user': user,
            'command': ['python3', '-B', '/tests/fixture.py', '--log', '/evidence/requests.jsonl'],
            'volumes': [str(root / 'test/controlled') + ':/tests:ro', str(evidence) + ':/evidence'],
            'networks': ['crawler'], 'read_only': True, 'cap_drop': ['ALL'],
            'security_opt': ['no-new-privileges:true'], 'tmpfs': ['/tmp'],
            'healthcheck': {'test': ['CMD', 'python3', '-c',
                                   "import urllib.request; assert urllib.request.urlopen('http://localhost:8080/health', timeout=2).read() == b'ready'"],
                            'interval': '2s', 'timeout': '3s', 'retries': 20},
        }
    for service in services.values():
        service['pull_policy'] = environment.get('ONIONALL_PULL_POLICY', 'missing')
    return services


def configure_fixture_address(evidence, services):
    """Pin the HTTP filter to Docker's observed fixture address after startup."""
    import ipaddress
    fixtures = [service for service in services
                if service['Config']['Labels']['com.docker.compose.service'] == 'fixture']
    if len(fixtures) != 1:
        raise ValueError('Expected exactly one owned fixture')
    networks = fixtures[0]['NetworkSettings']['Networks']
    if len(networks) != 1:
        raise ValueError('Fixture must have exactly one internal network')
    address = str(ipaddress.IPv4Address(next(iter(networks.values()))['IPAddress']))
    if not ipaddress.ip_address(address).is_private:
        raise ValueError('Fixture address must be private')
    config = Path(evidence) / 'crawler-conf.yaml'
    import re
    text, count = re.subn(r'(?m)^  http\.filter\.ipaddress\.include:.*$',
                         '  http.filter.ipaddress.include: "' + address + '"', config.read_text(encoding='utf-8'))
    if count != 1:
        raise ValueError('Expected exactly one explicit fixture address filter')
    config.write_text(text, encoding='utf-8')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('run_dir', type=Path)
    parser.add_argument('--scenario', choices=['controlled', 'transport'], default='controlled')
    parser.add_argument('--fixture-inspection', type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    if args.fixture_inspection:
        configure_fixture_address(args.run_dir, json.loads(args.fixture_inspection.read_text(encoding='utf-8-sig')))
    else:
        result = {'services': stock_services(root, args.run_dir, args.scenario)}
        (args.run_dir / 'deployment.json').write_text(json.dumps(result, indent=2), encoding='utf-8')


if __name__ == '__main__':
    main()
