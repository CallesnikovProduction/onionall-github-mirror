"""Packaged offline thematic preparation; source text grants no execution/approval.

Set ONIONALL_R200_TOPICS_CSV to the exact owner-supplied 18_R200_TOPICS.csv for
the real local conversion. It stays outside Git. The synthetic test is portable.
The owned loopback counter observes only the configured SOCKS boundary; it is
not a host-wide packet monitor. No live provider/source is contacted.

Authors: Стефан Колесников, GPT-6.1 Sol.
"""
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import socket
import socketserver
import subprocess
import tempfile
import threading
import unittest
import uuid


ROOT = Path(__file__).resolve().parents[2]
BUNDLE = ROOT / 'target/onionall/bin/onionall'
EVIDENCE = ROOT / '.runtime/evidence/c200-profile-r200'
ORIGINAL = Path(os.environ['ONIONALL_R200_TOPICS_CSV']) if os.environ.get('ONIONALL_R200_TOPICS_CSV') else None
EXPECTED_OWNER_HASH = '221ae76e166f9bbffb68393091b81cf6bdc4cab98be5ad22577defeee9b6268a'


def digest(value):
    return hashlib.sha256(value).hexdigest()


class ConnectionCounter(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self):
        self.count = 0
        self.lock = threading.Lock()
        self.accepted = threading.Event()
        counter = self

        class Handler(socketserver.BaseRequestHandler):
            def handle(self):
                with counter.lock:
                    counter.count += 1
                counter.accepted.set()

        super().__init__(('127.0.0.1', 0), Handler)
        self.thread = threading.Thread(target=self.serve_forever, daemon=True)
        self.thread.start()

    def positive_control_and_reset(self):
        with socket.create_connection(self.server_address, timeout=2):
            pass
        if not self.accepted.wait(timeout=2):
            raise AssertionError('Owned counter positive control did not register')
        with self.lock:
            if self.count != 1:
                raise AssertionError('Unexpected positive-control count')
            self.count = 0

    def close(self):
        self.shutdown()
        self.server_close()
        self.thread.join(timeout=3)


def synthetic_csv():
    output = io.StringIO(newline='')
    writer = csv.writer(output)
    writer.writerow(['objective_id', 'theme', 'query', 'intent', 'expected_evidence', 'source_policy', 'download_policy'])
    for number in range(1, 201):
        intent = ('DOCUMENTATION' if number <= 64 else 'PUBLIC_DISCUSSION' if number <= 148
                  else 'COMPARATIVE' if number <= 180 else 'PROJECT' if number <= 190 else 'BOOK_PUBLICATION')
        writer.writerow([f'TR200-{number:03}', f'Synthetic theme {(number - 1) // 10}',
            f'How should fixture {number} preserve "quotes", Unicode Ω?', intent,
            f'Literal source evidence criterion {number}', 'EXPLICIT_APPROVED_PUBLIC_READ_ONLY', 'DISCOVER_ONLY'])
    return output.getvalue().encode('utf-8')


@unittest.skipUnless(BUNDLE.is_file(), 'Build the packaged CLI first')
class R200CampaignDistributionTest(unittest.TestCase):
    def test_synthetic_campaign_without_archive_or_runtime(self):
        self.exercise(synthetic_csv(), 'synthetic', None)

    @unittest.skipUnless(ORIGINAL is not None and ORIGINAL.is_file(),
                         'Set ONIONALL_R200_TOPICS_CSV to the exact external 18_R200_TOPICS.csv')
    def test_original_owner_csv_is_prepared_without_execution_or_overwriting_prior_r200(self):
        self.assertEqual('18_R200_TOPICS.csv', ORIGINAL.name)
        raw = ORIGINAL.read_bytes()
        self.assertEqual(EXPECTED_OWNER_HASH, digest(raw))
        self.exercise(raw, 'owner-original', ORIGINAL)
        self.assertEqual(raw, ORIGINAL.read_bytes())

    def exercise(self, raw, label, original_path):
        launcher = ([shutil.which('bash') or 'C:/Program Files/Git/bin/bash.exe', str(BUNDLE)]
                    if os.name == 'nt' else [str(BUNDLE)])
        previous_paths = [ROOT / 'docs/research/r200/objectives.json', ROOT / 'docs/research/r200/rubric.json']
        old = {path: path.read_bytes() for path in previous_paths}
        counter = ConnectionCounter()
        counter.positive_control_and_reset()
        proof = {'schema_version': 1, 'input_kind': label, 'input_sha256': digest(raw),
                 'harness_passed': False, 'live_execution': 'NOT_RUN_NO_EXACT_APPROVED_SOURCES',
                 'counter_scope': 'CONFIGURED_OWNED_LOOPBACK_SOCKS_ONLY_NOT_GLOBAL_TRAFFIC_MONITOR',
                 'counter_positive_control_connections': 1, 'commands': []}
        try:
            with tempfile.TemporaryDirectory(prefix='onionall-tr200-prepare-') as directory:
                work = Path(directory)
                source = original_path or work / '18_R200_TOPICS.csv'
                if original_path is None:
                    source.write_bytes(raw)
                archive = work / 'archive-is-a-regular-file'
                archive.write_text('MUST_NOT_OPEN_ARCHIVE', encoding='utf-8')
                runtime = work / 'runtime.json'
                runtime.write_text('MUST_NOT_PARSE_RUNTIME', encoding='utf-8')
                before = {path.name: path.read_bytes() for path in work.iterdir() if path.is_file()}
                base = [*launcher, '--json', '--archive-dir', str(archive), '--socks-port', str(counter.server_address[1])]
                env = dict(os.environ, NO_COLOR='1', XDG_DATA_HOME=str(work / 'data'), XDG_STATE_HOME=str(work / 'state'))

                def cli(*args, success=True):
                    reply = subprocess.run([*base, *map(str, args)], cwd=ROOT, env=env,
                        capture_output=True, text=True, encoding='utf-8', timeout=30)
                    proof['commands'].append({'operation': list(map(str, args[:3])), 'exit_code': reply.returncode})
                    self.assertEqual(success, reply.returncode == 0, reply.stdout + reply.stderr)
                    self.assertNotIn('\x1b', reply.stdout)
                    return json.loads(reply.stdout)

                prepared = cli('research', 'campaign', 'prepare', source, '--campaign-id', 'thematic-tr200-owner-proposal')
                self.assertEqual('PARTIAL', prepared['stage_a_status'])
                self.assertEqual('VALID', prepared['batch_schema_status'])
                self.assertEqual(148, prepared['native_intake_objectives'])
                self.assertEqual(52, prepared['narrowed_objectives'])
                self.assertFalse(prepared['semantics_full_supported'])
                self.assertTrue(prepared['dry_run'])
                self.assertEqual('NOT_STARTED', prepared['execution'])
                self.assertEqual('NOT_GRANTED', prepared['source_approval'])
                self.assertEqual(digest(raw), prepared['input_sha256'])
                self.assertEqual(200, prepared['objective_count'])
                self.assertEqual(20, len(prepared['themes']))
                self.assertEqual({10}, set(prepared['themes'].values()))
                self.assertFalse(prepared['aggregate_budget_approved'])
                self.assertFalse(prepared['automatic_partitioning'])
                self.assertEqual('NOT_EXPRESSIBLE_WITH_CURRENT_MAX_100', prepared['shared_budget_validation'])
                for field in ('network_requests', 'crawl_starts', 'download_requests', 'persistent_writes', 'live_objectives_executed'):
                    self.assertEqual(0, prepared[field])
                original_rows = list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'), newline='')))
                self.assertEqual([row['objective_id'] for row in original_rows], [row['id'] for row in prepared['manifest']['objectives']])
                self.assertEqual([row['query'] for row in original_rows], [row['query'] for row in prepared['manifest']['objectives']])
                self.assertEqual([row['expected_evidence'] for row in original_rows], [row['expected_evidence'] for row in prepared['rubric']['objectives']])
                self.assertEqual(52, sum(not row['semantics_full_supported'] for row in prepared['rubric']['objectives']))
                EVIDENCE.mkdir(parents=True, exist_ok=True)
                prefix = 'tr200' if original_path is not None else 'synthetic-tr200'
                manifest_path = EVIDENCE / (prefix + '-manifest.json')
                manifest_path.write_text(json.dumps(prepared['manifest'], ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
                (EVIDENCE / (prefix + '-rubric.json')).write_text(json.dumps(prepared['rubric'], ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
                (EVIDENCE / (prefix + '-preparation.json')).write_text(json.dumps(prepared, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
                validated = cli('research', 'batch', 'validate', manifest_path)
                self.assertTrue(validated['valid'])
                self.assertEqual(200, validated['objective_count'])
                self.assertEqual([row['objective_id'] for row in original_rows], validated['objective_ids'])
                self.assertEqual(0, validated['network_requests'])
                self.assertEqual(0, validated['persistent_writes'])
                legacy = cli('research', 'batch', 'validate', previous_paths[0])
                self.assertTrue(legacy['valid'])
                self.assertEqual(200, legacy['objective_count'])
                self.assertEqual([row['id'] for row in json.loads(old[previous_paths[0]])['objectives']], legacy['objective_ids'])
                self.assertEqual(0, legacy['network_requests'])
                self.assertEqual(0, legacy['persistent_writes'])
                self.assertEqual('NOT_GRANTED', legacy['source_approval'])
                rejected = cli('research', 'campaign', 'prepare', source, '--campaign-id', 'technical-research-r200', success=False)
                self.assertIsInstance(rejected, dict)
                self.assertEqual(before, {path.name: path.read_bytes() for path in work.iterdir() if path.is_file()})
                self.assertEqual(len(before), len(list(work.iterdir())))
                for path, contents in old.items():
                    self.assertEqual(contents, path.read_bytes())
                self.assertEqual(raw, source.read_bytes())
                self.assertEqual(0, counter.count)
                proof.update(harness_passed=True, stage_a_status='PARTIAL', batch_schema_status='VALID',
                    native_intake_objectives=148, narrowed_objectives=52, product_socks_connections=counter.count,
                    original_r200_stage_a_current_validation='PASS',
                    unchanged_prior_inputs={path.name: digest(contents) for path, contents in old.items()},
                    no_archive_or_runtime_mutation=True, manifest_sha256=digest(manifest_path.read_bytes()))
        except Exception as error:
            proof['failure'] = type(error).__name__ + ': ' + str(error)
            raise
        finally:
            counter.close()
            EVIDENCE.mkdir(parents=True, exist_ok=True)
            output = EVIDENCE / ('packaged-campaign-' + label + '.json')
            if output.exists():
                shutil.copy2(output, EVIDENCE / ('packaged-campaign-' + label + '-previous-' + uuid.uuid4().hex + '.json'))
            output.write_text(json.dumps(proof, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    unittest.main()
