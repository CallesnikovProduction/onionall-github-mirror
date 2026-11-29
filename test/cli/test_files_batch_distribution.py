"""Packaged local file acquisition and 200 pinned offline objectives; never external forwarding.

Authors: Стефан Колесников, GPT-6.1 Sol.
"""
import hashlib
import json
import os
from pathlib import Path
import queue
import secrets
import shutil
import socket
import socketserver
import struct
import subprocess
import tempfile
import threading
import time
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
BUNDLE = ROOT / 'target/onionall/bin/onionall'
HOST = 'aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion'
BASE = 'http://' + HOST
EXPECTED_HASH = 'bdc9c2f4e213f9340eba7a2c44b5b94931c76583ac67a1ac9bb6d3468ebf09da'


def exact(stream, size):
    result = bytearray()
    while len(result) < size:
        part = stream.recv(size - len(result))
        if not part:
            raise EOFError('Fixture connection closed')
        result.extend(part)
    return bytes(result)


class OwnedSource(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self):
        self.requests = []
        self.failures = []
        self.body = (ROOT / 'src/test/resources/research/files/owned-document.pdf').read_bytes()
        self.text = (ROOT / 'src/test/resources/research/files/owned-notes.txt').read_bytes()
        fixture = self

        class Handler(socketserver.BaseRequestHandler):
            def handle(self):
                try:
                    stream = self.request
                    stream.settimeout(5)
                    version, count = exact(stream, 2)
                    assert version == 5
                    assert 0 in exact(stream, count)
                    stream.sendall(b'\x05\x00')
                    assert exact(stream, 4) == b'\x05\x01\x00\x03'
                    host = exact(stream, exact(stream, 1)[0]).decode('ascii')
                    port = struct.unpack('>H', exact(stream, 2))[0]
                    assert (host, port) == (HOST, 80), 'Fixture never forwards'
                    stream.sendall(b'\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x50')
                    request = bytearray()
                    while not request.endswith(b'\r\n\r\n'):
                        request.extend(exact(stream, 1))
                        assert len(request) <= 16384
                    path = bytes(request).split(b' ')[1].decode('ascii')
                    fixture.requests.append(path)
                    assert path in ('/owned.pdf', '/owned.txt')
                    body = fixture.body if path == '/owned.pdf' else fixture.text
                    mime = 'application/pdf' if path == '/owned.pdf' else 'text/plain'
                    stream.sendall((f'HTTP/1.1 200 OK\r\nContent-Type: {mime}\r\n'
                        'Content-Disposition: attachment; filename="../../outside.exe"\r\n'
                        f'Content-Length: {len(body)}\r\nConnection: close\r\n\r\n').encode() + body)
                except Exception as error:
                    fixture.failures.append(str(error))

        super().__init__(('127.0.0.1', 0), Handler)
        self.thread = threading.Thread(target=self.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.shutdown()
        self.server_close()
        self.thread.join(timeout=5)


@unittest.skipUnless(BUNDLE.is_file(), 'Build target/onionall first')
class FilesBatchDistributionTest(unittest.TestCase):
    def test_owned_file_then_durable_200_offline_objectives(self):
        launcher = ([shutil.which('bash') or 'C:/Program Files/Git/bin/bash.exe', str(BUNDLE)]
                    if os.name == 'nt' else [str(BUNDLE)])
        fixture = OwnedSource()
        commands = []
        owner = None
        owner_log = None
        with tempfile.TemporaryDirectory(prefix='onionall-files-batch-') as directory:
            root = Path(directory)
            archive = root / 'archive'
            token = root / 'capability'
            token.write_text(secrets.token_hex(32), encoding='ascii')
            token.chmod(0o600)
            base = [*launcher, '--json', '--archive-dir', str(archive)]

            def cli(*args, success=True):
                result = subprocess.run([*base, *map(str, args)], cwd=ROOT,
                    env=dict(os.environ, NO_COLOR='1'), capture_output=True, text=True, encoding='utf-8', timeout=30)
                commands.append({'operation': list(map(str, args[:2])), 'exit_code': result.returncode})
                self.assertEqual(success, result.returncode == 0, result.stdout + result.stderr)
                self.assertNotIn(token.read_text(), result.stdout + result.stderr)
                return json.loads(result.stdout)

            def start_owner():
                nonlocal owner, owner_log
                owner_log = (root / 'owner.log').open('a', encoding='utf-8')
                owner = subprocess.Popen([*base, 'owner', '--port', '0', '--token-file', str(token),
                    'serve', '--lifetime-seconds', '180'], cwd=ROOT, env=dict(os.environ, NO_COLOR='1'),
                    stdout=subprocess.PIPE, stderr=owner_log, text=True, encoding='utf-8')
                replies = queue.Queue()
                threading.Thread(target=lambda: replies.put(owner.stdout.readline()), daemon=True).start()
                ready = json.loads(replies.get(timeout=15))
                self.assertTrue(ready['owner_ready'])
                return ready['port']

            def batch(port, operation, *args, success=True):
                result = cli('research', 'batch', operation, '--port', port, '--token-file', token, *args, success=success)
                if success:
                    self.assertTrue(result['ok'])
                    self.assertEqual(1, result['value']['schema_version'])
                    return result['value']
                return result

            def objectives(port, batch_id, export=False):
                rows = []
                cursor = 0
                while True:
                    args = ['--batch', batch_id, '--cursor', cursor, '--limit', 50]
                    if export:
                        args += ['--output', root / f'export-{cursor}.json']
                    page = batch(port, 'export' if export else 'result', *args)
                    rows.extend(page['objectives'])
                    cursor = page['next_cursor']
                    if cursor is None:
                        return rows

            try:
                self.assertEqual(EXPECTED_HASH, hashlib.sha256(fixture.body).hexdigest())
                source = root / 'source.html'
                source.write_text('<html><title>Owned fixture source</title><body>Original research fixture. '
                    '<a href="/owned.pdf" type="application/pdf">Owned document</a>'
                    '<a href="/owned.txt" type="text/plain">Owned notes</a></body></html>', encoding='utf-8')
                plan = cli('crawl', 'plan', '--seed', BASE + '/index', '--depth', 2, '--max-pages', 3)['plan_id']
                cli('crawl', 'approve', plan)
                navigation = []
                for current, target in (('/index', '/catalog'), ('/catalog', '/source')):
                    html = root / (current[1:] + '.html')
                    html.write_text(f'<html><title>Owned navigation</title><a href="{target}">Next fixture page</a></html>', encoding='utf-8')
                    navigation.append(cli('archive', 'import', html, '--plan', plan, '--url', BASE + current))
                saved = cli('archive', 'import', source, '--plan', plan, '--url', BASE + '/source')
                route = cli('research', 'route', '--job', plan, '--from', navigation[0]['page_id'], '--to', saved['page_id'])
                self.assertEqual('FOUND', route['status'])
                self.assertEqual([navigation[0]['page_id'], navigation[1]['page_id'], saved['page_id']], route['page_ids'])
                self.assertEqual({row['snapshot_id'] for row in navigation + [saved]}, {row['snapshot_id'] for row in route['page_evidence']})
                discovered = cli('files', 'discover', saved['page_id'])['files']
                candidate = next(row for row in discovered if row['target_url'].endswith('/owned.pdf'))
                file_id = candidate['file_id']
                self.assertEqual([], fixture.requests)
                cli('files', 'download', file_id, '--runtime', root / 'absent.json', success=False)
                self.assertEqual([], fixture.requests)
                approval = ['files', 'approve', file_id, '--mime', 'application/pdf', '--file-max-bytes', 4096,
                    '--disk-budget', 16384, '--request-budget', 1]
                cli(*approval)
                cli(*approval)  # Numeric normalization after process restart is idempotent.
                runtime = root / 'runtime.json'
                runtime.write_text(json.dumps({'socks_host': '127.0.0.1', 'socks_port': fixture.server_address[1]}))
                published = cli('files', 'download', file_id, '--runtime', runtime)['file']
                self.assertEqual('COMPLETED', published['state'])
                self.assertTrue(published['downloaded'])
                self.assertTrue(published['content_metadata_verified'])
                self.assertEqual('application/pdf', published['content_type'])
                self.assertEqual(EXPECTED_HASH, published['sha256'])
                self.assertEqual(fixture.body, (archive / 'file-objects' / published['object']).read_bytes())
                self.assertEqual(['/owned.pdf'], fixture.requests)
                self.assertEqual(len(fixture.body), cli('files', 'read', file_id)['verified_bytes'])
                cli('files', 'download', file_id, '--runtime', runtime)
                self.assertEqual(['/owned.pdf'], fixture.requests)
                self.assertFalse((root / 'outside.exe').exists())
                text_candidate = next(row for row in discovered if row['target_url'].endswith('/owned.txt'))
                cli('files', 'approve', text_candidate['file_id'], '--mime', 'text/plain', '--file-max-bytes', 4096,
                    '--disk-budget', 16384, '--request-budget', 1)
                text_file = cli('files', 'download', text_candidate['file_id'], '--runtime', runtime)['file']
                self.assertEqual('1fbfcf6bb1330441d2977fb9f2f74bc2ec2b41386dcba70af5bee08943552354', text_file['sha256'])
                self.assertEqual(fixture.text, (archive / 'file-objects' / text_file['object']).read_bytes())
                self.assertEqual(saved['page_id'], text_file['source_page_id'])
                self.assertEqual(saved['snapshot_id'], text_file['provenance'][0]['snapshot_id'])
                cli('files', 'read', text_candidate['file_id'])
                self.assertEqual(['/owned.pdf', '/owned.txt'], fixture.requests)

                # Native CRAWLER preflight is a separate negative gate. A missing
                # installed Storm launcher is not replaced with an archive writer.
                crawler_runtime = root / 'crawler-runtime.json'
                crawler_runtime.write_text(json.dumps({'frontier_host': '127.0.0.1',
                    'frontier_port': fixture.server_address[1], 'work_directory': str(root / 'crawl-work'),
                    'storm_executable': str(root / 'not-installed-storm'),
                    'crawler_jar': str(ROOT / 'target/onionall-brawler.jar'),
                    'socks_host': '127.0.0.1', 'socks_port': fixture.server_address[1]}))
                crawler_gate = cli('crawl', 'start', '--plan', plan, '--runtime', crawler_runtime,
                    '--admission-token-file', token, success=False)
                self.assertIn('Runtime requires installed Storm executable', json.dumps(crawler_gate))
                self.assertEqual(['/owned.pdf', '/owned.txt'], fixture.requests)

                port = start_owner()
                ids = [f'fixture-{number:03}' for number in range(200)]
                manifest = {'batchId': 'owned-offline-200', 'executionProfile': 'bounded-research', 'objectives': [
                    {'id': identifier, 'query': 'Owned research fixture', 'intent': 'DOCUMENTATION_RESEARCH',
                     'requirements': {'sourceTypes': ['DOCUMENTATION'], 'extract': ['TEXT']},
                     'sourcePolicy': 'approved-sources', 'downloadPolicy': 'DISCOVER_ONLY'} for identifier in ids]}
                manifest_path = root / 'batch.json'
                manifest_path.write_text(json.dumps(manifest), encoding='utf-8')
                bindings_path = root / 'bindings.json'
                bindings = [{'id': identifier, 'page_id': saved['page_id'], 'snapshot_id': saved['snapshot_id']} for identifier in ids]
                bindings_path.write_text(json.dumps(bindings), encoding='utf-8')
                small_manifest = root / 'small-batch.json'
                small_bindings = root / 'small-bindings.json'
                small = dict(manifest, batchId='owned-offline-two', objectives=manifest['objectives'][:2])
                small_manifest.write_text(json.dumps(small), encoding='utf-8')
                small_bindings.write_text(json.dumps(bindings[:2]), encoding='utf-8')
                first = batch(port, 'submit', small_manifest, '--bindings', small_bindings, '--key', 'fixture-two')
                small_deadline = time.monotonic() + 15
                while True:
                    observed = batch(port, 'wait', '--batch', first['batch_id'], '--millis', 1000)
                    if observed['state'] in ('COMPLETED', 'FAILED', 'PAUSED'):
                        break
                    self.assertLess(time.monotonic(), small_deadline)
                self.assertEqual('COMPLETED', observed['state'])
                self.assertEqual(set(ids[:2]), {row['id'] for row in objectives(port, first['batch_id'])})
                self.assertEqual(first['batch_id'], batch(port, 'submit', small_manifest, '--bindings', small_bindings,
                    '--key', 'fixture-two')['batch_id'])
                changed = dict(small, batchId='conflicting-payload')
                small_manifest.write_text(json.dumps(changed), encoding='utf-8')
                batch(port, 'submit', small_manifest, '--bindings', small_bindings, '--key', 'fixture-two', success=False)
                accepted = batch(port, 'submit', manifest_path, '--bindings', bindings_path, '--key', 'fixture-200')
                batch_id = accepted['batch_id']
                self.assertEqual('OFFLINE_ARCHIVE_BATCH', accepted['operation'])
                self.assertFalse(accepted['acquisition_verified'])
                duplicate = batch(port, 'submit', manifest_path, '--bindings', bindings_path, '--key', 'fixture-200')
                self.assertEqual(batch_id, duplicate['batch_id'])
                # No throughput SLA is implied by 200 durable per-target commits.
                # Keep an explicit fixture budget and preserve progress observations;
                # every expected identity/evidence assertion below remains required.
                started_batch = time.monotonic()
                deadline = started_batch + 120
                progress = []
                progress_file = ROOT / '.runtime/evidence/files-batch-r100/batch-progress.json'
                progress_file.parent.mkdir(parents=True, exist_ok=True)
                while True:
                    status = batch(port, 'wait', '--batch', batch_id, '--millis', 1000)
                    progress.append({'elapsed_seconds': round(time.monotonic() - started_batch, 3),
                                     'state': status['state'], 'counts': status['counts']})
                    progress_file.write_text(json.dumps({'batch_id': batch_id, 'fixture_budget_seconds': 120,
                                                        'observations': progress}, indent=2), encoding='utf-8')
                    if status['state'] in ('COMPLETED', 'FAILED', 'CANCELLED', 'PAUSED'):
                        break
                    self.assertLess(time.monotonic(), deadline, progress[-1])
                self.assertEqual('COMPLETED', status['state'], status)
                rows = objectives(port, batch_id)
                self.assertEqual(set(ids), {row['id'] for row in rows})
                self.assertEqual(200, len(rows))
                for row in rows:
                    self.assertEqual('COMPLETED', row['state'])
                    for field in ('page_id', 'snapshot_id', 'content_hash', 'source_kind', 'job_id', 'canonical_url'):
                        self.assertEqual(saved[field], row['evidence'][field])
                exports = objectives(port, batch_id, export=True)
                self.assertEqual(set(ids), {row['id'] for row in exports})
                cli('owner', '--port', port, '--token-file', token, 'stop')
                self.assertEqual(0, owner.wait(timeout=10)); owner.stdout.close(); owner_log.close(); owner = None
                port = start_owner()
                reopened = objectives(port, batch_id)
                self.assertEqual(rows, reopened)
                self.assertEqual(['/owned.pdf', '/owned.txt'], fixture.requests)
                self.assertEqual([], fixture.failures)
                cli('owner', '--port', port, '--token-file', token, 'stop')
                self.assertEqual(0, owner.wait(timeout=10)); owner.stdout.close(); owner_log.close(); owner = None
                evidence = ROOT / '.runtime/evidence/files-batch-r100'
                evidence.mkdir(parents=True, exist_ok=True)
                retained_archive = evidence / ('packaged-archive-' + uuid.uuid4().hex)
                shutil.copytree(archive, retained_archive)  # Closed disposable H2; capability stays outside the archive.
                (evidence / 'packaged-result.json').write_text(json.dumps({'status': 'PASS', 'commands': commands,
                    'file': published, 'text_file': text_file, 'stored_route': route,
                    'source_snapshot': saved, 'batch_id': batch_id, 'objective_ids': ids,
                    'first_small_batch_id': first['batch_id'], 'first_small_batch_objectives': ids[:2],
                    'batch_progress': progress,
                    'retained_archive': str(retained_archive),
                    'crawler_gate': {'status': 'BLOCKED', 'first_unpassed_step': 'INSTALLED_STORM_RUNTIME_PREFLIGHT',
                                     'response': crawler_gate, 'fixture_requests_unchanged': True},
                    'objectives': reopened, 'requests_before_readback': 2, 'requests_after_readback_and_export': len(fixture.requests),
                    'acquisition_kind': 'FILE_DOWNLOAD_FROM_OWNED_SOCKS_FIXTURE; HTML_SOURCE_MANUAL_IMPORT; BATCH_OFFLINE_READBACK'},
                    ensure_ascii=False, indent=2), encoding='utf-8')
            finally:
                if owner is not None:
                    if owner.poll() is None:
                        try:
                            cli('owner', '--port', port, '--token-file', token, 'stop')
                            owner.wait(timeout=10)
                        except Exception:
                            owner.kill(); owner.wait(timeout=5)
                    owner.stdout.close()
                if owner_log is not None and not owner_log.closed:
                    owner_log.close()
                fixture.close()
