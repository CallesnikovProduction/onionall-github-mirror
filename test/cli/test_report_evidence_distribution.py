"""Reopen exact archive versions after a fixture update through the packaged CLI.

Only an owned loopback SOCKS fixture answers the launcher's fixed host. Archive
imports remain MANUAL_IMPORT. Report extracts concern archived source data only.
Authors: Стефан Колесников, GPT-6.1 Sol.
"""
import concurrent.futures
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import queue
import secrets
if __package__:
    from .test_owner_distribution import launcher
else:
    from test_owner_distribution import launcher
import subprocess
import sys
import time
import threading
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'test/archive'))
from socks_fixture import Fixture
BUNDLE = Path(os.environ.get('ONIONALL_REPORT_TEST_BUNDLE', ROOT / 'target/onionall/bin/onionall'))
HOST = 'juhanurmihxlp77nkq76byazcldy2hlmovfu2epvl5ankdibsot4csyd.onion'
BASE = 'http://' + HOST
QUOTE = 'Редакция Ω сохраняет исходный снимок.'
NEW = 'Редакция два использует другие данные.'
FENCE = chr(96) * 4


def save(path, obj):
    path.write_text(json.dumps(obj, ensure_ascii=False, indent=2), encoding='utf-8')


class Pages(Fixture):
    def __init__(self, directory):
        (directory / 'onion-hostname.txt').write_text(HOST)
        (directory / 'foreign-hostname.txt').write_text('unused.invalid')
        self.pages = {}
        super().__init__(('127.0.0.1', 0), directory)

    def response(self, path):
        with self.lock:
            self.counts[path] += 1
            mime = 'text/plain' if path == '/notes.txt' else 'text/html; charset=UTF-8'
            return 200, mime, self.pages[path]


@unittest.skipUnless(BUNDLE.is_file(), 'Build the packaged CLI first')
class ReportEvidenceDistributionTest(unittest.TestCase):
    def test_original_result_survives_source_update(self):
        directory = ROOT / '.runtime/evidence/reports-final' / ('demo-' + str(uuid.uuid4()))
        directory.mkdir(parents=True)
        print('REPORT_FIXTURE=' + str(directory), flush=True)
        archive = directory / 'archive'
        source = Pages(directory)
        server = threading.Thread(target=source.serve_forever, daemon=True)
        server.start()
        commands = []
        quote_file = directory / 'quote.txt'
        quote_file.write_bytes(QUOTE.encode('utf-8'))
        token = directory / 'owner.secret'
        token.write_text(secrets.token_hex(32), encoding='ascii')
        token.chmod(0o600)

        def base(bundle=BUNDLE, store=archive):
            return launcher(bundle) + ['--json', '--archive-dir', str(store), '--socks-port', str(source.server_address[1])]

        def cli(*args, success=True, bundle=BUNDLE, store=archive):
            cmd = base(bundle, store) + list(map(str, args))
            started = time.perf_counter_ns()
            reply = subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8', timeout=40)
            if args[:2] == ('research', 'export') and '--format' in args and 'evidence' in args:
                commands.append({'export': Path(str(args[args.index('--output') + 1])).name,
                                 'started_ns': started, 'finished_ns': time.perf_counter_ns()})
            commands.append({'operation': list(map(str, args[:2])), 'exit_code': reply.returncode})
            self.assertEqual(success, reply.returncode == 0, reply.stderr + reply.stdout[:1400])
            return json.loads(reply.stdout) if success else None

        def collect(job, path, body, name):
            source.pages[path] = body.encode()
            sample = directory / name
            cli('fetch', BASE + path, '--output', sample)
            self.assertEqual(source.pages[path], sample.read_bytes())
            return cli('archive', 'import', sample, '--plan', job, '--url', BASE + path)

        def approved(label):
            sid = cli('research', 'import', '--seed', BASE + '/index', '--label', label)['session_id']
            cli('research', 'select', sid, '--all-valid')
            plan = cli('research', 'plan', '--session', sid, '--depth', 1, '--pages-per-seed', 4, '--global-pages', 4)
            cli('research', 'approve', sid)
            return sid, plan['seeds'][0]['job_id']

        @contextmanager
        def owner():
            cmd = base() + ['owner', '--port', '0', '--token-file', str(token), 'serve', '--lifetime-seconds', '120']
            with (directory / 'owner.log').open('ab') as log, subprocess.Popen(
                    cmd, stdout=subprocess.PIPE, stderr=log, text=True, encoding='utf-8') as proc:
                ready = queue.Queue()
                threading.Thread(target=lambda: ready.put(proc.stdout.readline()), daemon=True).start()
                port = json.loads(ready.get(timeout=20))['port']
                def batch(operation, *args):
                    return cli('research', 'batch', operation, '--port', port, '--token-file', token, *args)['value']
                try:
                    yield batch
                finally:
                    cli('owner', '--port', port, '--token-file', token, 'stop')
                    self.assertEqual(0, proc.wait(timeout=15))

        def pins(sid, filename):
            result = cli('research', 'pages', sid)
            save(directory / filename, result)
            return directory / filename

        def export(sid, reference, destination, *options):
            return cli('research', 'export', sid, '--format', 'evidence', '--pinned-result', reference,
                       '--quote-file', quote_file, '--output', directory / destination, *options)

        try:
            session, job = approved('Original Ω')
            index_html = ('<html><title>Index</title><body><a href="/article">Article</a><a href="/reply">Reply</a>'
                          '<a href="/notes.txt" type="text/plain">Archive notes</a></body></html>')
            original_html = ('<html><title>Reference</title><body><p>🧭 ' + QUOTE + '</p><pre><code>'
                             + FENCE + '\n&lt;img src="/never"&gt;\n' + FENCE + '</code></pre><p>'
                             + 'Long Ω text. ' * 90 + '</p><img src="/never"></body></html>')
            index = collect(job, '/index', index_html, 'index-v1.html')
            saved = collect(job, '/article', original_html, 'article-v1.html')
            dissent = collect(job, '/reply', '<html><p>Редакция Ω не сохраняет исходный снимок.</p></html>', 'reply.html')
            reference = pins(session, 'pins.json')
            source.pages['/notes.txt'] = b'Owned report attachment.\n'
            note_id = cli('files', 'discover', index['page_id'])['files'][0]['file_id']
            self.assertEqual(0, source.counts['/notes.txt'])
            cli('files', 'approve', note_id, '--mime', 'text/plain', '--file-max-bytes', 256, '--disk-budget', 512, '--request-budget', 1)
            save(directory / 'file-runtime.json', {'socks_host': '127.0.0.1', 'socks_port': source.server_address[1]})
            note = cli('files', 'download', note_id, '--runtime', directory / 'file-runtime.json')['file']
            self.assertEqual(hashlib.sha256(source.pages['/notes.txt']).hexdigest(), note['sha256'])
            self.assertEqual(len(source.pages['/notes.txt']), cli('files', 'read', note_id)['verified_bytes'])
            self.assertEqual(1, source.counts['/notes.txt'])
            stored_route = cli('research', 'route', '--job', job, '--from', index['page_id'], '--to', saved['page_id'])
            self.assertEqual('FOUND', stored_route['status'])
            save(directory / 'original-route.json', stored_route)
            objective = {'id': 'fixture-article', 'query': 'Original archive reference', 'intent': 'DOCUMENTATION_RESEARCH',
                         'requirements': {'sourceTypes': ['DOCUMENTATION'], 'extract': ['TEXT']},
                         'sourcePolicy': 'approved-sources', 'downloadPolicy': 'DISCOVER_ONLY'}
            save(directory / 'manifest.json', {'batchId': 'evidence-demo', 'executionProfile': 'bounded-research',
                 'objectives': [objective, dict(objective, id='fixture-repeat')]})
            save(directory / 'bindings.json', [{'id': row, 'page_id': saved['page_id'], 'snapshot_id': saved['snapshot_id']}
                 for row in ('fixture-article', 'fixture-repeat')])
            with owner() as batch:
                bid = batch('submit', directory / 'manifest.json', '--bindings', directory / 'bindings.json',
                            '--key', 'original')['batch_id']
                for _ in range(12):
                    if batch('wait', '--batch', bid, '--millis', 1000)['state'] == 'COMPLETED':
                        break
                self.assertEqual('COMPLETED', batch('result', '--batch', bid)['state'])
            replaced = collect(job, '/article', '<html><title>Version 2</title><p>' + NEW + '</p></html>', 'article-v2.html')
            changed_index = collect(job, '/index', '<html><p>Index without the old link</p></html>', 'index-v2.html')
            self.assertEqual(saved['page_id'], replaced['page_id'])
            self.assertNotEqual(saved['snapshot_id'], replaced['snapshot_id'])
            before = dict(source.counts)
            expected = dict(session_id=session, batch_id=bid, job_id=job, quote=QUOTE, index=index, original=saved,
                            replacement=replaced, changed_index=changed_index, dissent=dissent, requests_before=before,
                            attachment={'file_id': note_id, 'sha256': note['sha256'], 'bytes': len(source.pages['/notes.txt'])})
            save(directory / 'expectations.json', expected)
            legacy = cli('research', 'export', session, '--format', 'json', '--output', directory / 'latest')
            current = json.loads(Path(legacy['output_file']).read_bytes())
            self.assertIn(NEW, json.dumps(current, ensure_ascii=False))
            export(session, reference, 'session-export')
            pages_dir = directory / 'session-export/sessions' / session
            rows = [json.loads(line) for line in (pages_dir / 'evidence.jsonl').read_bytes().splitlines()]
            manifest = json.loads((pages_dir / 'files-manifest.json').read_bytes())
            candidate, = manifest['files']
            self.assertEqual(1, manifest['downloads_observed'])
            self.assertEqual((BASE + '/notes.txt', index['snapshot_id'], index['content_hash'], 2),
                             (candidate['target_url'], candidate['snapshot_id'], candidate['content_hash'], candidate['locator']['anchor_ordinal']))
            self.assertEqual(('COMPLETED', True, note['sha256'], note_id),
                             tuple(candidate['file_lifecycle'][key] for key in ('state','operator_approved','recorded_sha256','file_id')))
            exact = next(row for row in rows if row['kind'] == 'EXACT_QUOTE')
            self.assertEqual((QUOTE, saved['snapshot_id'], saved['content_hash']), (exact['text'], exact['snapshot_id'], exact['content_hash']))
            conflicts = json.loads((pages_dir / 'result.json').read_bytes())['conflicts']
            contrary = next(r for r in rows if r['snapshot_id'] == dissent['snapshot_id'])
            self.assertTrue(any(set(pair['findings']) == {exact['finding_id'], contrary['finding_id']}
                                and not pair['truth_determined'] for pair in conflicts))
            self.assertEqual([index['page_id'], saved['page_id']], exact['route']['page_ids'])
            self.assertEqual([index['snapshot_id']], [edge['snapshot_id'] for edge in exact['route']['path']])
            self.assertEqual(saved['content_hash'], hashlib.sha256((archive / 'objects' / (saved['content_hash'] + '.html')).read_bytes()).hexdigest())
            historical = cli('page', 'show', exact['page_id'], '--snapshot', exact['snapshot_id'])
            self.assertEqual(exact['content_hash'], historical['content_hash'])
            self.assertIn(QUOTE, historical['text'])
            self.assertNotIn(NEW, historical['text'])
            with owner() as batch:
                batch('export', '--batch', bid, '--format', 'evidence', '--output', directory / 'batch-export')
            batch_rows = [json.loads(line) for line in (directory / 'batch-export/sessions' / bid / 'evidence.jsonl').read_bytes().splitlines()]
            self.assertEqual(['fixture-article', 'fixture-repeat'], [r['objective_id'] for r in batch_rows])
            self.assertTrue(all(r['snapshot_id'] == saved['snapshot_id'] and QUOTE in r['text'] for r in batch_rows))
            self.assertTrue(batch_rows[0]['truncated'])
            self.assertTrue(batch_rows[1]['duplicate_of'])
            self.assertEqual(before, dict(source.counts))
            with owner() as batch:
                batch('export', '--batch', bid, '--format', 'evidence', '--limit', 1, '--output', directory / 'batch-restarted')
            for path in (directory / 'batch-export').rglob('*'):
                if path.is_file():
                    self.assertEqual(path.read_bytes(), (directory / 'batch-restarted' / path.relative_to(directory / 'batch-export')).read_bytes())
            second, second_job = approved('Second Ω')
            cli('archive', 'import', directory / 'index-v1.html', '--plan', second_job, '--url', BASE + '/index')
            other_pins = pins(second, 'second-pins.json')
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                futures = [pool.submit(export, session, reference, 'restarted'), pool.submit(export, second, other_pins, 'second')]
                for future in futures:
                    future.result(timeout=45)
            windows = {item['export']: item for item in commands if 'export' in item}
            self.assertLess(max(windows[n]['started_ns'] for n in ('restarted', 'second')),
                            min(windows[n]['finished_ns'] for n in ('restarted', 'second')))
            for path in pages_dir.iterdir():
                self.assertEqual(path.read_bytes(), (directory / 'restarted/sessions' / session / path.name).read_bytes(), path.name)
            # Untrusted local references grant no cross-session authority and cannot supply report text.
            forged = json.loads(reference.read_bytes())
            forged['session_id'] = second
            save(directory / 'wrong-job.json', forged)
            cli('research','export',second,'--format','evidence','--pinned-result',directory / 'wrong-job.json',
                '--output',directory / 'foreign',success=False)
            self.assertFalse((directory / 'foreign').exists())
            self.assertEqual(before, dict(source.counts))
            expected.update(requests_after=dict(source.counts), other_session=second, completed=True)
            save(directory / 'expectations.json', expected)
        finally:
            token.unlink(missing_ok=True)
            save(directory / 'commands.json', commands)
            source.shutdown()
            source.server_close()
            server.join(timeout=5)
