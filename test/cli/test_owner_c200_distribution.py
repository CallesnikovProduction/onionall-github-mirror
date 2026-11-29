"""C200 small correctness: two packaged clients, one H2 owner, held owned SOCKS file.

No request is forwarded. Fast evidence is MANUAL_IMPORT and file work is explicitly
approved before owner startup. This is not C200 crawler, Linux or real-Tor acceptance.
Authors: Стефан Колесников, GPT-6.1 Sol.
"""
import hashlib
import json
import os
from pathlib import Path
import queue
import secrets
import select
import shutil
import socket
import socketserver
import struct
import subprocess
import threading
import time
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
BUNDLE = ROOT / 'target/onionall/bin/onionall'
HOST = 'aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion'
BASE = 'http://' + HOST


def exact(stream, size):
    value = bytearray()
    while len(value) < size:
        part = stream.recv(size - len(value))
        if not part:
            raise EOFError('Owned connection closed')
        value.extend(part)
    return bytes(value)


class HeldFileSource(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self):
        self.started = threading.Event()
        self.disconnected = threading.Event()
        self.release = threading.Event()
        self.requests = []
        self.failures = []
        self.sent_body_bytes = 0
        self.body = (ROOT / 'src/test/resources/research/files/owned-document.pdf').read_bytes()
        fixture = self

        class Handler(socketserver.BaseRequestHandler):
            def handle(self):
                stream = self.request
                try:
                    stream.settimeout(5)
                    version, count = exact(stream, 2)
                    assert version == 5 and 0 in exact(stream, count)
                    stream.sendall(b'\x05\x00')
                    assert exact(stream, 4) == b'\x05\x01\x00\x03'
                    host = exact(stream, exact(stream, 1)[0]).decode('ascii')
                    port = struct.unpack('>H', exact(stream, 2))[0]
                    assert (host, port) == (HOST, 80), 'Synthetic SOCKS never forwards'
                    stream.sendall(b'\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x50')
                    request = bytearray()
                    while not request.endswith(b'\r\n\r\n'):
                        request.extend(exact(stream, 1))
                        assert len(request) <= 16384
                    path = bytes(request).split(b' ')[1].decode('ascii')
                    fixture.requests.append(path)
                    if path == '/fast-owned.pdf':
                        stream.sendall((f'HTTP/1.1 200 OK\r\nContent-Type: application/pdf\r\n'
                                        f'Content-Length: {len(fixture.body)}\r\nConnection: close\r\n\r\n').encode()
                                       + fixture.body)
                        return
                    assert path == '/slow-owned.pdf'
                    stream.sendall((f'HTTP/1.1 200 OK\r\nContent-Type: application/pdf\r\n'
                                    f'Content-Length: {len(fixture.body)}\r\nConnection: close\r\n\r\n').encode()
                                   + fixture.body[:9])
                    fixture.sent_body_bytes = 9
                    fixture.started.set()
                    deadline = time.monotonic() + 20
                    while not fixture.release.is_set() and time.monotonic() < deadline:
                        readable, _, _ = select.select([stream], [], [], .1)
                        if readable:
                            if stream.recv(1) == b'':
                                fixture.disconnected.set()
                                return
                            raise AssertionError('Unexpected client bytes after bounded GET')
                    if fixture.release.is_set():
                        stream.sendall(fixture.body[9:])
                        fixture.sent_body_bytes = len(fixture.body)
                    else:
                        raise AssertionError('Owned slow fixture deadline exceeded')
                except (ConnectionResetError, BrokenPipeError):
                    fixture.disconnected.set()
                except Exception as error:
                    fixture.failures.append(type(error).__name__ + ': ' + str(error))

        super().__init__(('127.0.0.1', 0), Handler)
        self.thread = threading.Thread(target=self.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.release.set()
        self.shutdown()
        self.server_close()
        self.thread.join(timeout=5)
        if self.thread.is_alive():
            raise AssertionError('Owned source did not stop')


@unittest.skipUnless(BUNDLE.is_file(), 'Build target/onionall first')
class OwnerC200DistributionTest(unittest.TestCase):
    def test_slow_preapproved_file_does_not_block_fast_snapshot_and_active_cancel_closes_call(self):
        self.exercise_two_sessions(crash=False)

    @unittest.skipUnless(os.name == 'nt', 'Windows process-handle crash probe; Linux requires its own observed run')
    def test_owned_jvm_crash_preserves_fast_evidence_and_pauses_active_file_without_refetch(self):
        self.exercise_two_sessions(crash=True)

    def exercise_two_sessions(self, crash):
        state = ROOT / '.runtime/evidence/c200-profile-r200' / ('packaged-two-session-' + str(uuid.uuid4()))
        state.mkdir(parents=True)
        archive = state / 'archive'
        token = state / 'capability'
        token.write_text(secrets.token_hex(32), encoding='ascii')
        token.chmod(0o600)
        launcher = ([shutil.which('bash') or 'C:/Program Files/Git/bin/bash.exe', str(BUNDLE)]
                    if os.name == 'nt' else [str(BUNDLE)])
        base = [*launcher, '--json', '--archive-dir', str(archive)]
        environment = dict(os.environ, NO_COLOR='1')
        commands = []
        owner = None
        owner_stderr = None
        fixture = HeldFileSource()
        proof = {'scope': 'PACKAGED_OWNER_OFFLINE_DOCUMENT_AND_PREAPPROVED_FILE',
                 'real_tor': 'NOT_RUN', 'crawler': 'NOT_RUN', 'commands': commands, 'passed': False}

        def owned_jvm_handle(pid, expected_birth=None, terminate=False):
            # PID comes from this authenticated owner's metrics. Capture its birth
            # before work; escalation rechecks birth and signals the same OS handle.
            import ctypes
            from ctypes import wintypes
            kernel = ctypes.WinDLL('kernel32', use_last_error=True)
            kernel.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
            kernel.OpenProcess.restype = wintypes.HANDLE
            kernel.QueryFullProcessImageNameW.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)]
            kernel.GetProcessTimes.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)] * 4
            kernel.TerminateProcess.argtypes = [wintypes.HANDLE, wintypes.UINT]
            kernel.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
            kernel.GetExitCodeProcess.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
            kernel.CloseHandle.argtypes = [wintypes.HANDLE]
            handle = kernel.OpenProcess(0x1000 | 0x100000 | (1 if terminate else 0), False, pid)
            self.assertTrue(handle, 'Cannot observe own JVM handle')
            try:
                path = ctypes.create_unicode_buffer(32768)
                length = wintypes.DWORD(len(path))
                self.assertTrue(kernel.QueryFullProcessImageNameW(handle, 0, path, ctypes.byref(length)))
                expected_java = Path(environment['JAVA_HOME']) / 'bin/java.exe'
                self.assertEqual(os.path.normcase(str(expected_java.resolve())), os.path.normcase(str(Path(path.value).resolve())))
                times = [wintypes.FILETIME() for _ in range(4)]
                self.assertTrue(kernel.GetProcessTimes(handle, *[ctypes.byref(value) for value in times]))
                birth = (times[0].dwHighDateTime << 32) | times[0].dwLowDateTime
                if expected_birth is not None:
                    self.assertEqual(expected_birth, birth, 'Own JVM PID birth changed; do not signal')
                if terminate:
                    self.assertTrue(kernel.TerminateProcess(handle, 97))
                    self.assertEqual(0, kernel.WaitForSingleObject(handle, 10000))
                    code = wintypes.DWORD()
                    self.assertTrue(kernel.GetExitCodeProcess(handle, ctypes.byref(code)))
                    self.assertEqual(97, code.value)
                return birth
            finally:
                kernel.CloseHandle(handle)

        def cli(*args, success=True):
            started = time.monotonic_ns()
            process = subprocess.run([*base, *map(str, args)], cwd=ROOT, env=environment,
                                     capture_output=True, text=True, encoding='utf-8', timeout=20)
            commands.append({'operation': list(map(str, args[:2])), 'exit_code': process.returncode,
                             'elapsed_nanos': time.monotonic_ns() - started})
            self.assertNotIn(token.read_text(), process.stdout + process.stderr)
            self.assertEqual(success, process.returncode == 0, process.stdout + process.stderr)
            self.assertNotIn('\x1b', process.stdout)
            return json.loads(process.stdout)

        def start_owner():
            nonlocal owner, owner_stderr
            owner_stderr = (state / ('owner-' + str(uuid.uuid4()) + '.stderr.log')).open('w', encoding='utf-8')
            owner = subprocess.Popen([*base, 'owner', '--port', '0', '--token-file', str(token), 'serve',
                                      '--workers', '2', '--file-runtime', str(runtime), '--lifetime-seconds', '120'],
                                     cwd=ROOT, env=environment, stdout=subprocess.PIPE, stderr=owner_stderr,
                                     text=True, encoding='utf-8')
            replies = queue.Queue()
            threading.Thread(target=lambda: replies.put(owner.stdout.readline()), daemon=True).start()
            ready = json.loads(replies.get(timeout=25))
            self.assertTrue(ready['owner_ready'])
            return ready['port']

        def control(port, operation, *args):
            return cli('owner', '--port', port, '--token-file', token, operation, *args)['value']

        def raw(port, value, lost_ack=False):
            body = json.dumps({'auth': token.read_text(), **value}).encode()
            with socket.create_connection(('127.0.0.1', port), timeout=5) as connection:
                connection.sendall(struct.pack('>i', len(body)) + body)
                if lost_ack:
                    return None
                size = struct.unpack('>i', exact(connection, 4))[0]
                self.assertTrue(1 <= size <= 131072)
                reply = json.loads(exact(connection, size))
                self.assertTrue(reply['ok'], reply)
                return reply['value']

        def stop_owner(port):
            nonlocal owner, owner_stderr
            control(port, 'stop')
            self.assertEqual(0, owner.wait(timeout=10))
            owner.stdout.close()
            owner_stderr.close()
            owner = None
            owner_stderr = None

        try:
            runtime = state / 'file-runtime.json'
            runtime.write_text(json.dumps({'socks_host': '127.0.0.1', 'socks_port': fixture.server_address[1]}), encoding='utf-8')
            sources = []
            for name, html in [('slow-source', '<html><title>Approved slow file source</title><a href="/slow-owned.pdf" type="application/pdf">Owned bytes</a><a href="/fast-owned.pdf" type="application/pdf">Permit reuse control</a></html>'),
                               ('fast', '<html><title>Fast independent evidence</title><body>C200_FAST_ONLY Ω.</body></html>')]:
                path = state / (name + '.html')
                content = html.encode('utf-8')
                path.write_bytes(content)
                plan = cli('crawl', 'plan', '--seed', BASE + '/' + name, '--depth', '0', '--max-pages', '1')['plan_id']
                cli('crawl', 'approve', plan)
                saved = cli('archive', 'import', path, '--plan', plan, '--url', BASE + '/' + name)
                self.assertEqual('MANUAL_IMPORT', saved['source_kind'])
                self.assertEqual(hashlib.sha256(content).hexdigest(), saved['content_hash'])
                sources.append(saved)
            slow_source, fast_source = sources
            discovered = cli('files', 'discover', slow_source['page_id'])['files']
            by_url = {item['target_url']: item['file_id'] for item in discovered}
            self.assertEqual({BASE + '/slow-owned.pdf', BASE + '/fast-owned.pdf'}, set(by_url))
            file_id, fast_file_id = by_url[BASE + '/slow-owned.pdf'], by_url[BASE + '/fast-owned.pdf']
            for candidate in [file_id, fast_file_id]:
                cli('files', 'approve', candidate, '--mime', 'application/pdf', '--file-max-bytes', '4096',
                    '--disk-budget', '16384', '--request-budget', '1')
            self.assertEqual([], fixture.requests)

            port = start_owner()
            first_pid = raw(port, {'op': 'metrics'})['owner_pid']
            first_birth = owned_jvm_handle(first_pid) if crash else None
            slow = control(port, 'file-submit', '--key', 'slow-owned-file', '--file', file_id)
            slow_id = slow['task_id']
            self.assertTrue(fixture.started.wait(5), 'Owner file task never reached owned source')
            self.assertEqual('RUNNING', raw(port, {'op': 'status', 'task_id': slow_id})['state'])
            fast = control(port, 'submit', '--key', 'fast-independent', '--page', fast_source['page_id'],
                           '--snapshot', fast_source['snapshot_id'])
            fast_id = fast['task_id']
            self.assertEqual('COMPLETED', control(port, 'wait', '--task', fast_id)['state'])
            evidence = control(port, 'result', '--task', fast_id)['result']
            self.assertEqual(fast_source['content_hash'], evidence['content_hash'])
            self.assertEqual(fast_source['snapshot_id'], evidence['snapshot_id'])
            self.assertNotIn('/slow-source', json.dumps(evidence))
            self.assertEqual('RUNNING', raw(port, {'op': 'status', 'task_id': slow_id})['state'])
            metrics = raw(port, {'op': 'metrics'})
            self.assertEqual(2, metrics['configured_workers'])
            self.assertEqual(0, metrics['physical_crawler_workers'])
            self.assertLessEqual(metrics['active_workers'], 2)
            self.assertGreaterEqual(metrics['active_workers'], 1)
            proof['metrics_while_file_active'] = metrics

            if crash:
                owned_jvm_handle(first_pid, first_birth, terminate=True)
                self.assertNotEqual(0, owner.wait(timeout=10))
                owner.stdout.close(); owner_stderr.close()
                owner = None; owner_stderr = None
                self.assertTrue(fixture.disconnected.wait(3), 'OS did not close crashed JVM socket')
                self.assertEqual([], list((archive / 'file-objects').glob('*.bin')))
                port = start_owner()
                restarted = raw(port, {'op': 'metrics'})
                self.assertNotEqual(first_pid, restarted['owner_pid'])
                paused = control(port, 'status', '--task', slow_id)
                self.assertEqual('PAUSED', paused['state'])
                self.assertEqual('OWNER_RESTART_UNKNOWN', paused['reason'])
                self.assertEqual(evidence, control(port, 'result', '--task', fast_id)['result'])
                self.assertEqual(['/slow-owned.pdf'], fixture.requests)
                self.assertEqual(0, restarted['active_workers'])
                self.assertEqual('CANCELLED', control(port, 'cancel', '--task', slow_id)['state'])
                stop_owner(port)
                stored_file = cli('files', 'status', file_id)['file']
                self.assertEqual('CANCELLED', stored_file['state'])
                self.assertEqual(1, stored_file['requests'])
                self.assertEqual([], list((archive / 'file-objects').glob('*.bin')))
                proof['crash'] = {'owner_pid': first_pid, 'creation_filetime': first_birth, 'exit_status': 97,
                                  'restarted_owner_pid': restarted['owner_pid'], 'active_task_after_restart': paused}
                proof['scope'] += '_OWNED_JVM_CRASH'
                proof['passed'] = True
                return

            before_cancel = time.monotonic()
            self.assertEqual('CANCELLED', control(port, 'cancel', '--task', slow_id)['state'])
            self.assertLess(time.monotonic() - before_cancel, 5, 'Control cancellation exceeded bounded client contract')
            self.assertTrue(fixture.disconnected.wait(3), 'Cancellation did not close the active network call')
            self.assertFalse(fixture.release.is_set())
            self.assertEqual(9, fixture.sent_body_bytes)
            self.assertEqual(['/slow-owned.pdf'], fixture.requests)
            self.assertEqual([], fixture.failures)
            self.assertEqual('CANCELLED', control(port, 'status', '--task', slow_id)['state'])
            self.assertEqual([], list((archive / 'file-objects').glob('*.bin')))

            # Prove release of the actual file permit with another approved transfer,
            # not merely an executor count. It must publish exactly one known blob.
            following = control(port, 'file-submit', '--key', 'permit-after-cancel', '--file', fast_file_id)
            following_id = following['task_id']
            self.assertEqual('COMPLETED', control(port, 'wait', '--task', following_id)['state'])
            following_result = control(port, 'result', '--task', following_id)['result']
            self.assertEqual(hashlib.sha256(fixture.body).hexdigest(), following_result['file']['sha256'])
            published = list((archive / 'file-objects').glob('*.bin'))
            self.assertEqual(1, len(published))
            self.assertEqual(fixture.body, published[0].read_bytes())
            self.assertEqual(['/slow-owned.pdf', '/fast-owned.pdf'], fixture.requests)
            proof['file_permit_reused'] = {'task_id': following_id, 'file_id': fast_file_id,
                                         'sha256': following_result['file']['sha256'], 'published_objects': 1}

            lost_payload = {'op': 'submit', 'key': 'lost-ack-independent', 'page_id': fast_source['page_id'],
                            'snapshot_id': fast_source['snapshot_id']}
            raw(port, lost_payload, lost_ack=True)
            recovered = control(port, 'submit', '--key', lost_payload['key'], '--page', fast_source['page_id'],
                                '--snapshot', fast_source['snapshot_id'])
            self.assertEqual('COMPLETED', control(port, 'wait', '--task', recovered['task_id'])['state'])
            self.assertEqual(1, control(port, 'status', '--task', recovered['task_id'])['attempt'])
            proof['stable_ids'] = {'fast': fast_id, 'cancelled_file': slow_id, 'lost_ack': recovered['task_id'],
                                   'permit_reuse_file': following_id}
            stop_owner(port)
            self.assertEqual('CANCELLED', cli('files', 'status', file_id)['file']['state'])
            readback = cli('files', 'read', fast_file_id)
            self.assertTrue(readback['offline_readback'])
            self.assertEqual(len(fixture.body), readback['verified_bytes'])
            self.assertEqual(hashlib.sha256(fixture.body).hexdigest(), readback['file']['sha256'])
            port = start_owner()
            restored = control(port, 'result', '--task', fast_id)
            self.assertEqual(evidence, restored['result'])
            self.assertEqual('CANCELLED', control(port, 'status', '--task', slow_id)['state'])
            replay = control(port, 'submit', '--key', lost_payload['key'], '--page', fast_source['page_id'],
                             '--snapshot', fast_source['snapshot_id'])
            self.assertEqual(recovered['task_id'], replay['task_id'])
            self.assertEqual(1, replay['attempt'], 'Lost ACK/restart must not publish a second attempt')
            self.assertEqual(following_result, control(port, 'result', '--task', following_id)['result'])
            self.assertEqual(['/slow-owned.pdf', '/fast-owned.pdf'], fixture.requests, 'Restart/readback unexpectedly acquired data')
            self.assertEqual(1, len(list((archive / 'file-objects').glob('*.bin'))))
            stop_owner(port)
            proof['passed'] = True
        finally:
            if owner is not None:
                # Only the Popen-owned process is stopped; no process-name or arbitrary PID lookup.
                if owner.poll() is None:
                    try:
                        cli('owner', '--port', port, '--token-file', token, 'stop')
                        owner.wait(timeout=10)
                    except Exception:
                        if owner.poll() is None:
                            owner.terminate()
                            owner.wait(timeout=10)
                owner.stdout.close()
            if owner_stderr is not None:
                owner_stderr.close()
            fixture.close()
            proof['source_requests'] = fixture.requests
            proof['source_failures'] = fixture.failures
            (state / 'result.json').write_text(json.dumps(proof, ensure_ascii=False, indent=2), encoding='utf-8')
            print('C200 packaged two-session evidence:', state)


if __name__ == '__main__':
    unittest.main()
