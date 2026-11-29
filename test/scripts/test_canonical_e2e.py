"""Negative controls for acceptance plus a real loopback SOCKS/HTTP redirect."""
import importlib.util
import json
import subprocess
from unittest import mock
from pathlib import Path
import socket
import tempfile
import threading
import unittest

ROOT = Path(__file__).resolve().parents[2]


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    value = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(value)
    return value


acceptance = module('canonical_e2e', 'test/admission/canonical_e2e.py')
socks = module('research_socks', 'test/archive/socks_fixture.py')


class CanonicalAcceptanceTest(unittest.TestCase):
    def test_fixture_instance_rejects_traversal_and_selects_unique_owned_paths(self):
        for invalid in ('../outside', 'UPPER', 'name/other', '', '-first', 'x' * 33):
            with self.subTest(instance=invalid), self.assertRaises(ValueError):
                acceptance.fixture_paths(invalid)
        state, evidence, project = acceptance.fixture_paths('ci-123-2')
        self.assertEqual(ROOT / '.runtime/local-fixture-ci-123-2', state)
        self.assertEqual(ROOT / '.runtime/canonical-e2e/ci-123-2', evidence)
        self.assertEqual('onionall-runtime-fixture-ci-123-2', project)

    def test_detached_identity_and_stopped_owner_must_be_proven(self):
        container = 'a' * 64
        session = 'test-session'
        inspection = {
            'Id': container,
            'State': {'Running': True, 'StartedAt': '2026-11-28T12:00:00Z'},
            'Config': {'Labels': {
                'com.docker.compose.project': acceptance.PROJECT,
                'com.docker.compose.service': 'crawler',
                'dev.onionall.fixture-session': session}},
            'HostConfig': {'NetworkMode': acceptance.PROJECT + '_crawler'},
            'NetworkSettings': {'Networks': {acceptance.PROJECT + '_crawler': {'NetworkID': 'network'}}},
        }
        self.assertEqual('2026-11-28T12:00:00Z', acceptance.verify_detached_identity(inspection, container, session))
        for field, value in (('Id', 'b' * 64), ('State', {'Running': False}),
                             ('NetworkSettings', {'Networks': {'outbound': {}}})):
            with self.subTest(field=field), self.assertRaises(AssertionError):
                acceptance.verify_detached_identity({**inspection, field: value}, container, session)
        owner = {'ownership_version': 1, 'phase': 'STOPPED', 'cleanup_confirmed': True, 'scope': 'fixture-scope',
                 'owner_pid': 17, 'owner_start': '2026-11-28T12:00:00Z', 'child_created': True}
        self.assertTrue(acceptance.verify_stopped_owner(owner))
        for changes in ({'phase': 'UNKNOWN'}, {'cleanup_confirmed': False}, {'scope': ''}):
            with self.subTest(changes=changes), self.assertRaises(AssertionError):
                acceptance.verify_stopped_owner({**owner, **changes})

    def test_detached_orchestration_requires_progress_and_successful_owned_exit(self):
        from copy import deepcopy
        container = 'c' * 64
        session = 'fixture-session'
        started = '2026-11-28T12:00:00Z'
        inspection = {
            'Id': container, 'State': {'Running': True, 'StartedAt': started},
            'Config': {'Labels': {
                'com.docker.compose.project': acceptance.PROJECT,
                'com.docker.compose.service': 'crawler',
                'dev.onionall.fixture-session': session}},
            'HostConfig': {'NetworkMode': acceptance.PROJECT + '_crawler'},
            'NetworkSettings': {'Networks': {acceptance.PROJECT + '_crawler': {}}},
        }
        owner = {'ownership_version': 1, 'phase': 'STOPPED', 'cleanup_confirmed': True,
                 'scope': 'fixture', 'owner_pid': 17, 'owner_start': started, 'child_created': True}
        for scenario in ('success', 'no-progress', 'failed-worker'):
            with self.subTest(scenario=scenario), tempfile.TemporaryDirectory() as directory:
                state = Path(directory)
                evidence = state / 'evidence'
                evidence.mkdir()
                (state / 'archive').mkdir()
                (state / 'archive/crawl-worker.lock.owner-v1.json').write_text(json.dumps(owner))
                final = deepcopy(inspection)
                final['State'].update(Running=False, ExitCode=0)
                responses = [container + '\n', json.dumps([inspection]), json.dumps([{'Internal': True}])]
                if scenario != 'no-progress':
                    responses += [json.dumps([inspection]), '1\n' if scenario == 'failed-worker' else '0\n']
                    if scenario == 'success':
                        responses += [json.dumps([final])]
                replies = [subprocess.CompletedProcess([], 0, stdout=value, stderr='') for value in responses]
                traffic = [[], [{'phase': 'http'}]] if scenario != 'no-progress' else [[]]
                clock = [0, 1] if scenario != 'no-progress' else [0, 111]
                with mock.patch.object(acceptance, 'STATE', state), \
                        mock.patch.object(acceptance, 'EVIDENCE', evidence), \
                        mock.patch.object(acceptance.os, 'getuid', return_value=1000, create=True), \
                        mock.patch.object(acceptance.os, 'getgid', return_value=1000, create=True), \
                        mock.patch.object(acceptance.time, 'sleep'), \
                        mock.patch.object(acceptance.time, 'monotonic', side_effect=clock), \
                        mock.patch.object(acceptance, 'request_records', side_effect=traffic), \
                        mock.patch.object(acceptance.subprocess, 'run', side_effect=replies) as docker:
                    if scenario == 'success':
                        result = acceptance.detached_run(['research', 'run', '--session', session], session)
                        self.assertTrue(result['progress_after_submitter_exit'])
                        self.assertTrue(result['worker_cleanup_confirmed'])
                        self.assertEqual('NOT_RUN', result['independent_cancel'])
                    else:
                        expected = 'No HTTP progress' if scenario == 'no-progress' else 'exited unsuccessfully'
                        with self.assertRaisesRegex(AssertionError, expected):
                            acceptance.detached_run(['research', 'run', '--session', session], session)
                arguments = docker.call_args_list[0].args[0]
                self.assertIn('--no-deps', arguments)
                self.assertIn('-d', arguments)
                self.assertIn('/state/admission-token', arguments)
                self.assertFalse(any('ONIONALL_ADMISSION_TOKEN=' in item for item in arguments))
                self.assertEqual(len(replies), docker.call_count)
                self.assertEqual(owner, json.loads((state / 'archive/crawl-worker.lock.owner-v1.json').read_text()))

    def traffic(self):
        return [dict(phase='http', path=path, status=status, atyp=3) for path, status in
                [('/robots.txt', 200), ('/a', 200), ('/b', 503), ('/redirect', 302), ('/b', 200), ('/c', 200)]]

    def test_acceptance_rejects_depth_escape_duplicates_and_missing_retry(self):
        traffic = self.traffic()
        self.assertEqual(6, len(acceptance.verify_traffic(traffic)))
        for extra in ('/deep', '/blocked', '/dump.zip', '/a'):
            with self.subTest(extra=extra), self.assertRaises(AssertionError):
                acceptance.verify_traffic(traffic + [dict(phase='http', path=extra, status=200, atyp=3)])
        with self.assertRaises(AssertionError):
            acceptance.verify_traffic([r for r in traffic if r['status'] != 503])
        with self.assertRaises(AssertionError):
            acceptance.verify_traffic([dict(r, atyp=1) for r in traffic])

    def test_real_socks_request_returns_only_local_redirect(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            host = 'a' * 56 + '.onion'
            (root / 'onion-hostname.txt').write_text(host)
            (root / 'foreign-hostname.txt').write_text('b' * 56 + '.onion')
            with socks.Fixture(('127.0.0.1', 0), root, research=True) as server:
                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                try:
                    with socket.create_connection(server.server_address, timeout=5) as client:
                        client.sendall(b'\x05\x01\x00')
                        self.assertEqual(b'\x05\x00', socks.receive(client, 2))
                        client.sendall(b'\x05\x01\x00\x03' + bytes([len(host)]) + host.encode() + b'\x00\x50')
                        self.assertEqual(b'\x05\x00', socks.receive(client, 10)[:2])
                        client.sendall(b'GET /redirect HTTP/1.0\r\nHost: ' + host.encode() + b'\r\n\r\n')
                        data = bytearray()
                        while chunk := client.recv(1024):
                            data.extend(chunk)
                        self.assertIn(b'HTTP/1.0 302 Found\r\nLocation: /b\r\n', data)
                        self.assertIn('href="redirect"', server.response('/a')[2].decode())
                        self.assertEqual({'/redirect': 1, '/a': 1}, dict(server.counts))
                finally:
                    server.shutdown()
                    thread.join(timeout=5)

    def test_research_graph_contains_a02_version_and_obsolete_reference(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'onion-hostname.txt').write_text(socks.fixture_host(1), encoding='utf-8')
            (root / 'foreign-hostname.txt').write_text(socks.fixture_host(2), encoding='utf-8')
            with socks.Fixture(('127.0.0.1', 0), root, research=True) as server:
                self.assertEqual(503, server.response('/b')[0])
                legacy = server.response('/b')[2]
                current = server.response('/c')[2]
                self.assertIn(b'<title>Java 21 virtual threads guide</title>', legacy)
                self.assertIn(b'See Java 25 virtual threads documentation elsewhere.', legacy)
                self.assertIn(b'<title>Java 25 virtual threads documentation</title>', current)
                self.assertIn(b'Version 25 evidence marker', current)
                self.assertIn(b'href="/c"', legacy)

    def test_optional_branching_graph_serves_relative_links_redirect_and_retry(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            host = 'a' * 56 + '.onion'
            (root / 'onion-hostname.txt').write_text(host)
            (root / 'foreign-hostname.txt').write_text('b' * 56 + '.onion')
            with socks.Fixture(('127.0.0.1', 0), root, branching=True) as server:
                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                try:
                    def get(path):
                        with socket.create_connection(server.server_address, timeout=5) as client:
                            client.sendall(b'\x05\x01\x00')
                            self.assertEqual(b'\x05\x00', socks.receive(client, 2))
                            client.sendall(b'\x05\x01\x00\x03' + bytes([len(host)]) + host.encode() + b'\x00\x50')
                            self.assertEqual(b'\x05\x00', socks.receive(client, 10)[:2])
                            client.sendall(b'GET ' + path.encode() + b' HTTP/1.0\r\nHost: ' + host.encode() + b'\r\n\r\n')
                            data = bytearray()
                            while chunk := client.recv(1024):
                                data.extend(chunk)
                            return bytes(data)

                    index = get('/index.html')
                    self.assertIn(b'href="category-a.html"', index)
                    self.assertIn(b'href="category-a.html#same"', index)
                    self.assertIn(b'href="/category-b.html"', index)
                    self.assertIn(b'href="article-1.html"', get('/category-a.html'))
                    self.assertIn(b'href="article-3.html"', get('/category-b.html'))
                    self.assertIn(b'href="deep.html"', get('/article-1.html'))
                    self.assertIn(b'HTTP/1.0 503 Service Unavailable', get('/article-2.html'))
                    self.assertIn(b'ARCHIVE_ARTICLE_2', get('/article-2.html'))
                    self.assertIn(b'ARCHIVE_ARTICLE_3', get('/article-3.html'))
                    self.assertIn(b'HTTP/1.0 302 Found\r\nLocation: /category-a.html\r\n', get('/redirect'))
                    for forbidden in ('/deep.html', '/blocked', '/dump.zip'):
                        with self.subTest(path=forbidden), self.assertRaises(ValueError):
                            server.response(forbidden)
                finally:
                    server.shutdown()
                    thread.join(timeout=5)
            with socks.Fixture(('127.0.0.1', 0), root, research=True) as original:
                with self.assertRaises(ValueError):
                    original.response('/index.html')
                self.assertIn(b'ARCHIVE_ALPHA', original.response('/a')[2])


if __name__ == '__main__':
    unittest.main()
