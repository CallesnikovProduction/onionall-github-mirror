"""Independent packaged F07/J07 component trajectories over original synthetic resources.

Every CLI call is a separate process. Snapshots are honestly MANUAL_IMPORT; this
does not qualify Frontier/CRAWLER acquisition, real Tor or the complete R100 gate.
No SOCKS listener or traffic monitor is started: zero network_requests fields are
self-reported observations from the selected offline commands, not packet proof.

Authors: Стефан Колесников, GPT-6.1 Sol.
"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest
import uuid


ROOT = Path(__file__).resolve().parents[2]
BUNDLE = ROOT / 'target/onionall/bin/onionall'
RESOURCES = ROOT / 'src/test/resources/research/r100/independent'
EVIDENCE = ROOT / '.runtime/evidence/files-batch-r100'


@unittest.skipUnless(BUNDLE.is_file(), 'Build target/onionall first')
class R100DistributionTest(unittest.TestCase):
    def test_packaged_edit_evidence_and_no_answer_over_nonempty_manual_corpus(self):
        launcher = ([shutil.which('bash') or 'C:/Program Files/Git/bin/bash.exe', str(BUNDLE)]
                    if os.name == 'nt' else [str(BUNDLE)])
        expected = json.loads((RESOURCES / 'manifest.json').read_text(encoding='utf-8'))
        proof = {
            'schema_version': 1,
            'scope': 'PACKAGED_OFFLINE_R100_COMPONENT_TRAJECTORIES',
            'r100_status': 'PARTIAL',
            'harness_passed': False,
            'source_kind': 'MANUAL_IMPORT',
            'crawler_acquisition': 'NOT_RUN',
            'frontier_acquisition': 'NOT_RUN',
            'real_tor': 'NOT_RUN',
            'traffic_monitor': 'NOT_STARTED; network_requests fields are self-reported only',
            'commands': [],
            'cases': [],
            'artifacts': {},
        }
        for name in ('onionall-cli.jar', 'onionall_content.dll', 'libonionall_content.so', 'libonionall_content.dylib'):
            artifact = ROOT / 'target/onionall/lib' / name
            if artifact.is_file():
                proof['artifacts'][name] = hashlib.sha256(artifact.read_bytes()).hexdigest()
        started = time.monotonic()
        try:
            with tempfile.TemporaryDirectory(prefix='onionall-r100-packaged-') as directory:
                work = Path(directory)
                archive = work / 'archive'
                base = [*launcher, '--json', '--archive-dir', str(archive)]

                def cli(*arguments):
                    reply = subprocess.run([*base, *map(str, arguments)], cwd=ROOT,
                        env=dict(os.environ, NO_COLOR='1'), capture_output=True, text=True,
                        encoding='utf-8', timeout=30)
                    proof['commands'].append({'operation': list(map(str, arguments[:3])), 'exit_code': reply.returncode})
                    self.assertEqual(0, reply.returncode, reply.stdout + reply.stderr)
                    self.assertNotIn('\x1b', reply.stdout)
                    result = json.loads(reply.stdout)
                    self.assertIsInstance(result, dict)
                    if 'network_requests' in result:
                        self.assertEqual(0, result['network_requests'])
                    return result

                def import_source(job, url, source):
                    body = source.read_bytes()
                    saved = cli('archive', 'import', source, '--plan', job, '--url', url)
                    self.assertEqual('MANUAL_IMPORT', saved['source_kind'])
                    self.assertFalse(saved['transport_verified'])
                    self.assertEqual(hashlib.sha256(body).hexdigest(), saved['content_hash'])
                    shown = cli('page', 'show', saved['page_id'])
                    self.assertEqual(saved['snapshot_id'], shown['snapshot_id'])
                    self.assertEqual(saved['content_hash'], shown['content_hash'])
                    self.assertEqual(1, len(shown['history']))
                    storage = Path(shown['storage_location']).resolve()
                    self.assertTrue(storage.is_relative_to(archive.resolve() / 'objects'))
                    self.assertEqual(body, storage.read_bytes())
                    return saved

                def edited_case(variant_id, url, source, wanted):
                    planned = cli('research', 'thread', 'plan', url, '--max-pages', 1)
                    session = planned['session_id']
                    job = planned['seeds'][0]['job_id']
                    self.assertFalse(planned['approved'])
                    self.assertTrue(cli('research', 'approve', session)['approved'])
                    saved = import_source(job, url, source)
                    observed = cli('research', 'thread', 'show', session)
                    self.assertEqual(1, len(observed['threads']))
                    posts = observed['threads'][0]['posts']
                    self.assertEqual([row['source_post_id'] for row in wanted],
                                     [row['source_post_id'] for row in posts])
                    self.assertEqual(len(posts), len({row['post_id'] for row in posts}))
                    for row, label in zip(posts, wanted):
                        for field in ('posted_at', 'modified_at'):
                            self.assertEqual(label[field], row[field], (variant_id, label['source_post_id'], field))
                        self.assertEqual(label['modified_at_basis'], row['evidence']['modified_at_basis'])
                        self.assertNotIn('edit_history', row)
                        self.assertNotIn('prior_versions', row)
                        for source_evidence in row['provenance']:
                            self.assertEqual(saved['page_id'], source_evidence['source_page_id'])
                            self.assertEqual(saved['snapshot_id'], source_evidence['snapshot_id'])
                            self.assertEqual(job, source_evidence['job_id'])
                            self.assertEqual('MANUAL_IMPORT', source_evidence['source_kind'])
                    reopened = cli('research', 'thread', 'show', session)
                    self.assertEqual(observed['threads'], reopened['threads'])
                    listed = cli('pages', '--job', job)['pages']
                    self.assertEqual({saved['page_id']}, {row['page_id'] for row in listed})
                    self.assertEqual({saved['snapshot_id']}, {row['snapshot_id'] for row in listed})
                    self.assertEqual({saved['content_hash']}, {row['content_hash'] for row in listed})
                    proof['cases'].append({'scenario_id': 'F07', 'variant': variant_id,
                        'component_status': 'PASS', 'r100_status': 'PARTIAL', 'job_id': job,
                        'page_id': saved['page_id'], 'snapshot_id': saved['snapshot_id'],
                        'content_hash': saved['content_hash'], 'source_kind': 'MANUAL_IMPORT',
                        'ordered_source_post_ids': [row['source_post_id'] for row in posts],
                        'modified_at_by_id': {row['source_post_id']: row['modified_at'] for row in posts},
                        'separate_process_readback_equal': True})

                for variant in expected['f07']:
                    edited_case(variant['variant_id'], variant['url'], RESOURCES / variant['file'], variant['expected_posts'])

                traditional = ROOT / 'src/test/resources/research/provider-planning/forum-traditional-2.html'
                traditional_url = ('http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion'
                                   '/forum/thread?id=42&page=2')
                edited_case('existing-traditional-time-edited', traditional_url, traditional, [
                    {'source_post_id': 'p100', 'posted_at': '2026-11-20T10:00:00Z', 'modified_at': None, 'modified_at_basis': None},
                    {'source_post_id': 'p102', 'posted_at': None, 'modified_at': None, 'modified_at_basis': None},
                    {'source_post_id': 'p103', 'posted_at': '2026-11-20T10:20:00Z',
                     'modified_at': '2026-11-20T11:00:00Z', 'modified_at_basis': 'RAW_TIME_DATETIME_ATTRIBUTE'},
                    {'source_post_id': 'p104', 'posted_at': None, 'modified_at': None, 'modified_at_basis': None},
                ])

                no_answer = expected['j07']
                query = no_answer['query']
                prepared = cli('research', 'prepare', '--query', query, '--intent', 'DOCUMENTATION',
                    '--pages', 3, '--depth', 2, '--requests', 1,
                    '--source', 'ahmia=' + str(RESOURCES / no_answer['provider_file']))
                session = prepared['session_id']
                self.assertFalse(prepared['approved'])
                self.assertFalse(prepared['planned'])
                wanted_urls = set(no_answer['expected_candidate_urls'])
                self.assertTrue(wanted_urls)
                self.assertEqual(wanted_urls, {row['canonical_url'] for row in prepared['candidates']})
                self.assertTrue(all(not row['selected'] for row in prepared['candidates']))
                self.assertEqual('NO_RELEVANT_RESULT', prepared['intent_plan']['candidate_ranking']['status'])
                cli('research', 'select', session, '--all-valid')
                planned = cli('research', 'plan', '--session', session, '--depth', 2,
                              '--pages-per-seed', 1, '--global-pages', 3)
                self.assertFalse(planned['approved'])
                self.assertTrue(cli('research', 'approve', session)['approved'])
                by_url = {row['url']: row for row in no_answer['documents']}
                captured = []
                for seed in planned['seeds']:
                    url, job = seed['url'], seed['job_id']
                    saved = import_source(job, url, RESOURCES / by_url[url]['file'])
                    listed = cli('pages', '--job', job)['pages']
                    self.assertEqual([saved['page_id']], [row['page_id'] for row in listed])
                    self.assertEqual([saved['snapshot_id']], [row['snapshot_id'] for row in listed])
                    self.assertEqual([saved['content_hash']], [row['content_hash'] for row in listed])
                    answer = cli('research', 'answer', '--query', query, '--job', job,
                                 '--from', saved['page_id'], '--limit', 3)
                    self.assertEqual(no_answer['expected_answer_status'], answer['status'])
                    self.assertEqual([], answer['results'])
                    self.assertEqual([], answer['inferences'])
                    self.assertFalse(answer['acquisition_verified'])
                    captured.append({field: saved[field] for field in
                        ('page_id', 'snapshot_id', 'content_hash', 'canonical_url', 'job_id', 'source_kind')})
                self.assertEqual(wanted_urls, {row['canonical_url'] for row in captured})
                self.assertEqual(len(wanted_urls), len({row['snapshot_id'] for row in captured}))
                proof['cases'].append({'scenario_id': 'J07', 'component_status': 'PASS',
                    'r100_status': 'PARTIAL', 'prepared_session_id': session,
                    'trajectory': ['prepare', 'select', 'plan', 'approve', 'MANUAL_IMPORT', 'nonempty_identity_hash_readback', 'answer'],
                    'expected_relevant_ids': no_answer['expected_relevant_document_ids'],
                    'actual_answer_ids': [], 'snapshots': captured,
                    'missing_gate': no_answer['missing_full_pipeline_stage']})
                retained = EVIDENCE / ('r100-archive-' + uuid.uuid4().hex)
                EVIDENCE.mkdir(parents=True, exist_ok=True)
                shutil.copytree(archive, retained)  # Every CLI already closed its H2 connection.
                proof['retained_archive'] = str(retained)
                proof['harness_passed'] = True
        except Exception as error:
            proof['failure'] = type(error).__name__ + ': ' + str(error)
            raise
        finally:
            proof['elapsed_seconds'] = round(time.monotonic() - started, 3)
            EVIDENCE.mkdir(parents=True, exist_ok=True)
            output = EVIDENCE / 'packaged-r100.json'
            if output.exists():
                shutil.copy2(output, EVIDENCE / ('packaged-r100-previous-' + uuid.uuid4().hex + '.json'))
            output.write_text(json.dumps(proof, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
            print('Packaged R100 component evidence: ' + str(output))


if __name__ == '__main__':
    unittest.main()
