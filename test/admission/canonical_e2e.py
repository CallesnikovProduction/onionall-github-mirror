"""Durable research session over internal SOCKS, with export and recreation readback.

Only an empty canonical fixture archive is accepted. No fabricated catalog rows,
no direct scheduler mutations, no public network and no volume deletion.
@author Стефан Колесников
@author GPT-6 Astra
"""
from collections import Counter
import argparse
import os
import time
import hashlib
import json
import re
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
STATE = ROOT / '.runtime/local-fixture'
EVIDENCE = ROOT / '.runtime/canonical-e2e'
PROJECT = 'onionall-runtime-fixture'
OPTIONS = ['--fixture']


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def fixture_paths(instance):
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,31}', instance):
        raise ValueError('Require a lowercase fixture instance of 1..32 characters')
    return (ROOT / ('.runtime/local-fixture-' + instance),
            ROOT / '.runtime/canonical-e2e' / instance,
            'onionall-runtime-fixture-' + instance)


def verify_detached_identity(observed, identity, session):
    require(re.fullmatch(r'[0-9a-f]{64}', identity), 'Invalid detached container identity')
    require(observed.get('Id') == identity, 'Detached container identity changed')
    labels = observed.get('Config', {}).get('Labels', {}) or {}
    require(labels.get('com.docker.compose.project') == PROJECT
            and labels.get('com.docker.compose.service') == 'crawler'
            and labels.get('dev.onionall.fixture-session') == session,
            'Detached container ownership labels mismatch')
    state = observed.get('State', {})
    require(state.get('Running') is True and state.get('StartedAt'), 'Owned detached crawler is not running')
    networks = observed.get('NetworkSettings', {}).get('Networks', {})
    require(set(networks) == {PROJECT + '_crawler'}, 'Detached crawler has unexpected network access')
    require(observed.get('HostConfig', {}).get('NetworkMode') == PROJECT + '_crawler',
            'Detached crawler has unexpected network mode')
    return state['StartedAt']


def verify_stopped_owner(owner):
    # Evidence only. This does not authorize reuse in another process namespace.
    require(owner.get('ownership_version') == 1 and owner.get('phase') == 'STOPPED'
            and owner.get('cleanup_confirmed') is True and owner.get('scope')
            and owner.get('owner_start') and owner.get('child_created') is True
            and isinstance(owner.get('owner_pid'), int) and owner['owner_pid'] > 0,
            'Worker cleanup or process identity is unproven')
    return True


def detached_run(arguments, session):
    env = dict(os.environ, ONIONALL_RUNTIME_DIR=str(STATE),
               ONIONALL_RUNTIME_USER=str(os.getuid()) + ':' + str(os.getgid()))
    invocation = ['docker', 'compose', '-p', PROJECT, '-f', str(ROOT / 'compose.yaml'),
                  '--profile', 'fixture', 'run', '-d', '--no-deps',
                  '--name', PROJECT + '-research-' + session,
                  '--label', 'dev.onionall.fixture-session=' + session, 'crawler',
                  *arguments, '--runtime', '/state/runtime.json',
                  '--admission-token-file', '/state/admission-token']
    submit = subprocess.run(invocation, cwd=ROOT, env=env, capture_output=True, text=True, timeout=40)
    (EVIDENCE / 'detached-submit.log').write_text(submit.stdout + submit.stderr, encoding='utf-8')
    require(submit.returncode == 0, 'Detached submitter failed')
    identity = submit.stdout.strip()
    require(re.fullmatch(r'[0-9a-f]{64}', identity), 'Submitter did not return one container ID')

    def inspect():
        raw = subprocess.run(['docker', 'inspect', identity], capture_output=True, text=True,
                             check=True, timeout=15).stdout
        values = json.loads(raw)
        require(len(values) == 1, 'Ambiguous detached container')
        return values[0]

    started = verify_detached_identity(inspect(), identity, session)
    network = json.loads(subprocess.run(
        ['docker', 'network', 'inspect', PROJECT + '_crawler'],
        capture_output=True, text=True, check=True, timeout=15).stdout)
    require(len(network) == 1 and network[0]['Internal'] is True, 'Fixture network is not internal')
    before = len([r for r in request_records() if r['phase'] == 'http'])
    deadline = time.monotonic() + 110
    after = before
    while after <= before and time.monotonic() < deadline:
        time.sleep(0.25)
        verify_detached_identity(inspect(), identity, session)
        after = len([r for r in request_records() if r['phase'] == 'http'])
    require(after > before, 'No HTTP progress after the submitter exited')
    waited = subprocess.run(['docker', 'wait', identity], capture_output=True, text=True, timeout=390)
    require(waited.returncode == 0 and waited.stdout.strip() == '0', 'Detached crawler exited unsuccessfully')
    final = inspect()
    require(final['Id'] == identity and final['State']['Running'] is False
            and final['State']['ExitCode'] == 0 and final['State']['StartedAt'] == started,
            'Detached crawler final identity or exit mismatch')
    marker = STATE / 'archive/crawl-worker.lock.owner-v1.json'
    require(marker.is_file() and not marker.is_symlink() and marker.stat().st_size <= 16384,
            'Ownership marker is missing or invalid')
    owner = json.loads(marker.read_text(encoding='utf-8'))
    verify_stopped_owner(owner)
    return dict(submitter_exited=True, progress_after_submitter_exit=True,
                container_id=identity, exit_code=0, worker_cleanup_confirmed=True,
                service_restart='NOT_RUN', independent_cancel='NOT_RUN', concurrent_status='NOT_RUN')


def command(arguments, name, success=True, timeout=60):
    result = subprocess.run([str(ROOT / 'onionall'), *OPTIONS, *arguments], cwd=ROOT,
                            capture_output=True, text=True, timeout=timeout)
    # Private raw evidence stays ignored; the CI upload contains only result.json.
    (EVIDENCE / (name + '.log')).write_text(result.stdout + result.stderr, encoding='utf-8')
    require((result.returncode == 0) == success, name + ': unexpected command exit')
    return result.stdout


def cli(arguments, name, **options):
    return json.loads(command(['cli', *arguments], name, **options))


def container_ids(service=None):
    args = ['docker', 'ps', '-q', '--filter', 'label=com.docker.compose.project=' + PROJECT]
    if service is not None:
        args += ['--filter', 'label=com.docker.compose.service=' + service]
    return subprocess.run(args, capture_output=True, text=True, check=True, timeout=15).stdout.split()


def container_id(service):
    ids = container_ids(service)
    require(len(ids) == 1, 'Expected exactly one owned ' + service)
    return ids[0]


def read_archive(job, host, suffix):
    rows = cli(['pages', '--job', job], 'pages-' + suffix)['pages']
    expected = {'http://' + host + path: depth for path, depth in (('/a', 0), ('/b', 1), ('/c', 2))}
    require({r['canonical_url']: r['depth'] for r in rows} == expected, 'Depth 0/1/2 archive mismatch')
    require(len(rows) == 3, 'Duplicate archived page')
    details, edges = [], []
    for row in rows:
        page = cli(['page', 'show', row['page_id']], 'page-' + suffix + '-' + row['page_id'])
        require(page['job_id'] == job and page['source_kind'] == 'CRAWLER'
                and page['http_status'] == 200 and page['fetched_at'], 'Missing actual fetch provenance')
        require(len(page['history']) == 1 and 'ARCHIVE_' in page['text'], 'Duplicate snapshot or missing text')
        location = Path(page['storage_location'])
        require(location.parent == Path('/state/archive/objects'), 'Unexpected object location')
        body = (STATE / 'archive/objects' / location.name).read_bytes()
        require(hashlib.sha256(body).hexdigest() == page['content_hash']
                and len(body) == page['content_size'] and b'ARCHIVE_' in body, 'Invalid stored HTML object')
        for edge in page['links']:
            require(edge['job_id'] == job and edge['source_page_id'] == page['page_id']
                    and edge['source_url'] == page['canonical_url'] and edge['source_host'] == host
                    and edge['discovered_at'], 'Missing graph provenance')
            edges.append(edge)
        details.append(page)
    require(any(e['source_url'].endswith('/a') and e['target_url'].endswith('/b')
                and e['target_page_id'] for e in edges), 'Missing resolved A -> B edge')
    require(any(e['source_url'].endswith('/b') and e['target_url'].endswith('/c')
                and e['target_page_id'] for e in edges), 'Missing resolved B -> C edge')
    for path, disposition in (('/deep', 'DEPTH_REJECTED'), ('/escape', 'SCOPE_REJECTED')):
        require(any(e['target_url'].endswith(path) and e['disposition'] == disposition
                    and e['target_page_id'] is None for e in edges), 'Missing ' + disposition)
    require(any(e['target_url'].endswith('/dump.zip') and e['target_page_id'] is None
                for e in edges), 'File candidate provenance absent')
    require(len(cli(['search-local', 'ARCHIVE_GAMMA', '--job', job], 'search-' + suffix)['results']) == 1,
            'Local archive search failed')
    research = cli(['research', 'results', job], 'research-' + suffix)
    require(research['pages'] == rows and research['status']['authoritative_readback_current'],
            'Research result does not reflect current persisted data')
    require(len(research['file_candidates']) == 1 and research['binary_downloads'] == 0,
            'File-link candidate missing or binary download claimed')
    require(research['metrics']['listed_html_bytes'] == sum(row['content_size'] for row in rows)
            and research['metrics']['fetch_attempts'] is None, 'Research metrics are not actual observations')
    require(cli(['research', 'links', job], 'links-' + suffix)['links'] == research['links'],
            'Public graph readback disagrees with research results')
    local = cli(['research', 'search', '--query', 'http://' + host + '/c', '--job', job, '--host', host],
                'research-search-' + suffix)
    require(len(local['results']) == 1 and local['results'][0]['depth'] == 2 and local['network_requests'] == 0,
            'Research URL/job/host search failed')
    return dict(pages=rows, details=details, edges=edges)


def verify_versioned_research(job, host, archive, suffix):
    """R100 A02 counts a fetched fixture only when ranking and source evidence agree."""
    query = 'Java 25 virtual threads documentation'
    base = 'http://' + host
    legacy, expected = base + '/b', base + '/c'
    literal = cli(['search-local', query, '--job', job], 'a02-literal-' + suffix)['results']
    require(len(literal) == 2 and {row['canonical_url'] for row in literal} == {legacy, expected},
            'A02 fixture did not exercise an incidental reference in the obsolete edition')
    search = cli(['research', 'search', '--query', query, '--job', job, '--host', host, '--limit', '1'],
                 'a02-version-' + suffix)
    hits = search['results']
    require(search['search_mode'] == 'jvm-release' and search['network_requests'] == 0
            and not search['may_be_truncated'] and len(hits) == 1,
            'A02 version selection or its result scope is incorrect')
    hit = hits[0]
    require(hit['canonical_url'] == expected and hit['match']['jvm_release'] == 25
            and 'title' in hit['match']['version_evidence'] and hit['match']['topic_evidence'] == 'title',
            'A02 accepted the wrong edition or lost its justification')
    original = next(page for page in archive['details'] if page['canonical_url'] == expected)
    require(hit['source_kind'] == 'CRAWLER' and hit['job_id'] == job and hit['http_status'] == 200
            and hit['fetched_at'] and hit['snapshot_id'] == original['snapshot_id']
            and hit['content_hash'] == original['content_hash'], 'A02 result lacks fetched source evidence')
    doc = cli(['research', 'document', hit['page_id'], '--snapshot', hit['snapshot_id']],
              'a02-document-' + suffix)
    require(all(doc[key] == hit[key] for key in
                ('page_id', 'canonical_url', 'job_id', 'snapshot_id', 'content_hash', 'source_kind', 'fetched_at'))
            and doc['network_requests'] == 0 and not doc['body_truncated']
            and 'Version 25 evidence marker' in doc['body_markdown'],
            'A02 document projection does not match the captured evidence')
    return dict(scenario_id='A02', status='PASS', source_kind=hit['source_kind'],
                literal_matches=len(literal), selected_matches=len(hits), requested_release=25,
                snapshot_id=hit['snapshot_id'], content_hash=hit['content_hash'])


def read_session(session, job, archive, suffix):
    observation = cli(['research', 'status', session], 'session-' + suffix)
    saved = observation['session']
    require(observation['session_id'] == session and saved['session_id'] == session
            and saved['approved'] and saved['approved_at'], 'Lost approved research session')
    seeds = saved['seeds']
    require(len(seeds) == 1 and seeds[0]['job_id'] == job and seeds[0]['execution_state'] == 'ATTEMPTED'
            and seeds[0]['last_worker_exit_code'] == 0, 'Missing persisted child execution')
    require(observation['scheduler_readback_current'] and len(observation['per_seed']) == 1
            and observation['per_seed'][0]['job_id'] == job
            and observation['per_seed'][0]['status']['authoritative_readback_current'],
            'Missing authenticated research scheduler readback')
    require(observation['pages'] == archive['pages'] and observation['links'] == archive['edges']
            and observation['acquisition_status'] == 'DATA_ACQUIRED', 'Session lost archived page or graph evidence')
    require(observation['metrics']['seeds_attempted'] == 1 and observation['metrics']['completed'] is None
            and observation['session_status'] != 'COMPLETED', 'Session manufactured completion')
    return {key: saved[key] for key in
            ('approved_at', 'depth', 'pages_per_seed', 'global_page_budget', 'candidates', 'seeds')}


def export_payload(session, suffix, fmt, filename, count):
    destination = 'research-export-' + suffix + '-' + fmt
    summary = cli(['research', 'export', session, '--format', fmt, '--output', '/state/' + destination],
                  'export-' + suffix + '-' + fmt)
    require(summary['session_id'] == session and summary['format'] == fmt
            and summary['pages_exported'] == count and summary['network_requests'] == 0
            and summary['output_file'] == '/state/' + destination + '/' + filename,
            'Research export summary differs from the requested scope')
    payload = (STATE / destination / filename).read_bytes()
    require(summary['bytes'] == len(payload) and summary['sha256'] == hashlib.sha256(payload).hexdigest(),
            'Research export bytes differ from their reported integrity')
    return payload


def verify_json_export(document, session, details):
    require(document['session_id'] == session and document['export_version'] == 1,
            'Export has wrong research identity or format')
    expected = {page['page_id']: page for page in details}
    rows = document['pages']
    require(len(rows) == len(expected) and {row['page_id'] for row in rows} == set(expected),
            'Export omitted or duplicated archived pages')
    for row in rows:
        original = expected[row['page_id']]
        require(row['session_id'] == session and row['job_id'] == original['job_id']
                and row['source_url'] == original['canonical_url']
                and row['fetched_at'] == original['fetched_at'], 'Export lost wrapper provenance')
        page = row['page']
        require(all(page[key] == original[key] for key in
                    ('page_id', 'job_id', 'canonical_url', 'snapshot_id', 'content_hash',
                     'source_kind', 'fetched_at', 'http_status')), 'Export lost archive snapshot provenance')


def verify_exports(session, archive, suffix):
    details = archive['details']
    payload = export_payload(session, suffix, 'json', 'research.json', len(details))
    verify_json_export(json.loads(payload), session, details)

    markdown = export_payload(session, suffix, 'markdown', 'research.md', len(details)).decode('utf-8')
    # Fixture URLs and text markers contain only this subset of escaped punctuation.
    visible = re.sub(r'\\([:/._])', r'\1', markdown)
    require(all(page['canonical_url'] in visible for page in details)
            and all('ARCHIVE_' + marker in visible for marker in ('ALPHA', 'BETA', 'GAMMA')),
            'Markdown export omitted source URLs or captured content')


def request_records():
    return [json.loads(line) for line in (STATE / 'archive-requests.jsonl').read_text().splitlines()]


def verify_traffic(records):
    http = [row for row in records if row['phase'] == 'http']
    require(Counter(row['path'] for row in http) == Counter(
        {'/robots.txt': 1, '/a': 1, '/b': 2, '/c': 1, '/redirect': 1}), 'Unexpected HTTP traffic')
    require([r['status'] for r in http if r['path'] == '/b'] == [503, 200], 'Retry was not observed')
    require([r['status'] for r in http if r['path'] == '/redirect'] == [302], 'Redirect not fetched')
    require(all(row['atyp'] == 3 for row in http), 'Remote name resolution contract violated')
    return http


def run(detached=False):
    EVIDENCE.mkdir(parents=True, exist_ok=False)
    result = dict(passed=False, transport='INTERNAL_SOCKS_HTTP_FIXTURE', real_tor='NOT_RUN',
                  crawl_completed_verified=False, fixture_project=PROJECT,
                  detached_execution='NOT_RUN')
    try:
        require(not (STATE / 'archive').exists() and not (STATE / 'execution').exists(),
                'Refusing existing archive/execution; use a fresh checkout, never delete user state')
        proxy = cli(['config', 'proxy', 'set', '--type', 'socks5', '--host', 'socks-fixture', '--port', '9050'], 'proxy-set')
        require(proxy['host'] == 'socks-fixture' and proxy['direct_fallback'] is False, 'Wrong configured proxy')
        doctor = cli(['system', 'doctor'], 'doctor')
        require(doctor['socks5_negotiation'] == 'READY' and doctor['tor_bootstrap'] == 'NOT_CHECKED',
                'Configured proxy not checked honestly')
        host = (STATE / 'onion-hostname.txt').read_text().strip()
        seed_url = 'http://' + host + '/a'
        imported = cli(['research', 'import', '--seed', seed_url, '--label', 'Canonical synthetic research'],
                       'research-import')
        session = imported['session_id']
        result['research_session_id'] = session
        candidates = imported['candidates']
        require(imported['provider'] == 'manual' and imported['network_requests'] == 0
                and len(candidates) == 1 and candidates[0]['canonical_url'] == seed_url
                and not candidates[0]['selected'] and not imported['approved'],
                'Imported candidate was not an unapproved local seed')
        selected = cli(['research', 'select', session, '--all-valid'], 'research-select')
        require(len(selected['candidates']) == 1 and selected['candidates'][0]['selected']
                and not selected['approved'], 'Selection did not preserve explicit approval')
        plan = cli(['research', 'plan', '--session', session, '--depth', '2', '--pages-per-seed', '20',
                    '--global-pages', '20'], 'research-plan')
        require(plan['depth'] == 2 and plan['pages_per_seed'] == 20 and plan['global_page_budget'] == 20
                and len(plan['seeds']) == 1 and plan['seeds'][0]['url'] == seed_url,
                'Stored research scope differs from fixture budget')
        job = plan['seeds'][0]['job_id']
        result['job_id'] = job
        run_session = ['research', 'run', '--session', session, '--total-seconds', '360',
                       '--slice-seconds', '120', '--request-timeout-ms', '2000']
        refused = cli(run_session, 'unapproved', success=False)
        require('approval' in json.dumps(refused).lower(), 'Unapproved start refused for unrelated cause')
        require(not cli(['crawl', 'show', job], 'unapproved-plan')['approved']
                and not (STATE / 'execution' / job).exists(), 'Unapproved start changed child execution state')
        approved = cli(['research', 'approve', session], 'research-approve')
        require(approved['approved'] and approved['approved_at']
                and cli(['crawl', 'show', job], 'approved-plan')['approved'], 'Explicit approval not persisted')
        if detached:
            result['detached_execution'] = detached_run(run_session, session)
        else:
            cli(run_session, 'start', timeout=360)
        start = json.loads((STATE / 'execution' / job / 'execution.json').read_text())
        require(start['admission'] == 'COMMITTED' and start['worker_exit_code'] == 0,
                'Admission/worker execution failed')
        require(start['crawl_completed_verified'] is False, 'Worker exit manufactured completion')
        status = cli(['crawl', 'status', job], 'status')
        require(status['authoritative_readback_current'], 'No current Frontier readback')
        require(status['authoritative_admission']['reserved_count'] == 5, 'Unexpected durable quota')
        require(status['counts']['pending'] == 0 and status['counts']['held'] == 0,
                'Due work/leases remain after bounded crawl')
        require(status['completion'] != 'COMPLETE', 'Unknown terminal provenance reported as complete')
        for category in ('FETCH_ERROR', 'ROBOTS_DENIED', 'REDIRECTION'):
            require(any(r['category'] == category for r in status['failure_records']), 'Missing ' + category)
        before = read_archive(job, host, 'before')
        before_session = read_session(session, job, before, 'before')
        before_a02 = verify_versioned_research(job, host, before, 'before')
        verify_exports(session, before, 'before')
        http = verify_traffic(request_records())
        config = json.loads((STATE / 'execution' / job / 'crawler-conf.json').read_text())['config']
        require(config['fetcher.threads.number'] <= 4 and config['fetcher.threads.per.queue'] == 1,
                'Concurrency ceiling exceeded')
        ids = {name: container_id(name) for name in ('frontier', 'socks-fixture')}
        command(['down'], 'down', timeout=180)
        require(not container_ids(), 'Fixture containers remained active after stop')
        command(['up'], 'recreated-up', timeout=200)
        require(all(container_id(name) != old for name, old in ids.items()), 'Containers were not recreated')
        require(cli(['config', 'proxy', 'show'], 'proxy-restored')['host'] == proxy['host'], 'Proxy setting lost')
        after = read_archive(job, host, 'after')
        require(before == after, 'Archive or graph changed after container recreation')
        after_session = read_session(session, job, after, 'after')
        require(before_session == after_session, 'Research approval, candidates or child scope changed')
        verify_exports(session, after, 'after')
        require(verify_versioned_research(job, host, after, 'after') == before_a02,
                'A02 version evidence changed after container recreation')
        require(verify_traffic(request_records()) == http, 'Restart and readback caused extra HTTP')
        restored = cli(['crawl', 'status', job], 'restored-status')
        require(restored['authoritative_readback_current'], 'Restored Frontier unavailable')
        require(restored['authoritative_admission'] == status['authoritative_admission'], 'Admission changed')
        require(restored['counts'] == status['counts'], 'Frontier scheduling counts changed')
        require(restored['next_attempt_at'] == status['next_attempt_at'], 'Retry/refetch date changed')
        result.update(passed=True, archived_pages=3, depths=[0, 1, 2], graph_edges=len(before['edges']),
                      frontier_reservations=5, http_requests=len(http), retry_statuses=[503, 200],
                      redirect_status=302, archive_readback=True, containers_recreated=True,
                      frontier_persistence=True, archive_persistence=True, graph_persistence=True,
                      research_input='MANUAL_SYNTHETIC_SEED', provider_discovery='NOT_RUN',
                      research_session_persistence=True, research_exports_verified=['json', 'markdown'],
                      no_fixture_containers_after_stop=True, no_http_on_restart_readback=True,
                      r100_a02=before_a02,
                      job_state=restored['job_state'], completion=restored['completion'],
                      scheduler_counts=restored['counts'], effective_concurrency=1)
    except Exception as error:
        result['blocker'] = type(error).__name__ + ': ' + str(error)
    finally:
        # Только имена исключений: исходные Storm-логи могут содержать capability.
        exceptions = Counter()
        for log in (STATE / 'execution').glob('*/worker.log'):
            exceptions.update(re.findall(r'\b[\w.$]+(?:Exception|Error)\b',
                                        log.read_text(encoding='utf-8', errors='replace')[-262144:]))
        result['worker_exception_types'] = dict(exceptions.most_common(12))
        (EVIDENCE / 'result.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
        print(json.dumps(result, indent=2), flush=True)
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance', help='Unique fixture instance shared with ./onionall')
    parser.add_argument('--detached', action='store_true', help='Observe owned work after submitter exit')
    args = parser.parse_args()
    if args.instance is not None:
        try:
            STATE, EVIDENCE, PROJECT = fixture_paths(args.instance)
        except ValueError as error:
            parser.error(str(error))
        OPTIONS += ['--instance', args.instance]
    if args.detached and args.instance is None:
        parser.error('--detached requires a fresh named --instance')
    sys.exit(run(args.detached))
