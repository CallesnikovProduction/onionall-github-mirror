"""Two real packaged clients and an independently owned JVM; disposable local archive only."""
import json
import os
from pathlib import Path
import queue
import secrets
import shutil
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
BUNDLE = ROOT / 'target/onionall/bin/onionall'
URL = 'http://juhanurmihxlp77nkq76byazcldy2hlmovfu2epvl5ankdibsot4csyd.onion/'


def launcher(bundle=BUNDLE):
    if os.name == 'nt':
        bash = shutil.which('bash') or str(Path(os.environ.get('ProgramFiles', 'C:/Program Files')) / 'Git/bin/bash.exe')
        return [bash, str(bundle)]
    return [str(bundle)]


def receive(connection, length):
    result = b''
    while len(result) < length:
        part = connection.recv(length - len(result))
        if not part:
            raise EOFError('Owner closed frame')
        result += part
    return result


@unittest.skipUnless(BUNDLE.is_file(), 'Build target/onionall first')
class OwnerDistributionTest(unittest.TestCase):
    def test_exited_submitters_share_owner_and_persist_replay_across_restart(self):
        with tempfile.TemporaryDirectory(prefix='onionall-owner-') as directory:
            root = Path(directory)
            archive = root / 'archive'
            token = root / 'capability'
            token.write_text(secrets.token_hex(32), encoding='ascii')
            token.chmod(0o600)
            base = [*launcher(), '--json', '--archive-dir', str(archive)]
            commands = []

            def cli(*args, success=True):
                process = subprocess.run([*base, *map(str, args)], cwd=ROOT,
                    env=dict(os.environ, NO_COLOR='1'), capture_output=True, text=True, encoding='utf-8', timeout=20)
                commands.append(dict(operation=list(map(str, args[:2])), exit_code=process.returncode))
                self.assertEqual(success, process.returncode == 0, process.stdout + process.stderr)
                self.assertNotIn(token.read_text(), process.stdout + process.stderr)
                return json.loads(process.stdout)

            html = root / 'source.html'
            html.write_text('<html><title>Owner fixture</title><body>Persistent inert evidence.</body></html>', encoding='utf-8')
            plan = cli('crawl', 'plan', '--seed', URL, '--max-pages', '2')['plan_id']
            cli('crawl', 'approve', plan)
            saved = cli('archive', 'import', html, '--plan', plan, '--url', URL)

            def start():
                stderr = (root / 'owner-stderr.log').open('a', encoding='utf-8')
                process = subprocess.Popen([*base, 'owner', '--port', '0', '--token-file', str(token),
                    'serve', '--lifetime-seconds', '120'], cwd=ROOT, env=dict(os.environ, NO_COLOR='1'),
                    stdout=subprocess.PIPE, stderr=stderr, text=True, encoding='utf-8')
                replies = queue.Queue()
                reader = threading.Thread(target=lambda: replies.put(process.stdout.readline()), daemon=True)
                reader.start()
                try:
                    ready = json.loads(replies.get(timeout=25))
                    self.assertTrue(ready['owner_ready'])
                    return process, ready['port'], stderr
                except BaseException:
                    process.terminate(); process.wait(timeout=10); stderr.close()
                    raise

            def control(port, operation, *args, success=True):
                return cli('owner', '--port', port, '--token-file', token, operation, *args, success=success)

            def raw(port, value=None, frame=None):
                body = json.dumps(value).encode() if value is not None else frame
                with socket.create_connection(('127.0.0.1', port), timeout=5) as connection:
                    connection.sendall(struct.pack('>i', len(body)) + body)
                    length = struct.unpack('>i', receive(connection, 4))[0]
                    return json.loads(receive(connection, length))

            process, port, stderr = start()
            try:
                payload = ('--page', saved['page_id'], '--snapshot', saved['snapshot_id'])
                # Both submitters are new JVMs and have exited before status/result requests.
                first = control(port, 'submit', '--key', 'client-a', *payload)['value']
                second = control(port, 'submit', '--key', 'client-b', *payload)['value']
                self.assertNotEqual(first['task_id'], second['task_id'])
                replay = control(port, 'submit', '--key', 'client-a', *payload)['value']
                self.assertEqual(first['task_id'], replay['task_id'])
                conflict = control(port, 'submit', '--key', 'client-a', '--page', saved['page_id'],
                    '--snapshot', '00000000-0000-0000-0000-000000000000', success=False)
                self.assertFalse(conflict['ok'])
                # A submitter losing its response cannot undo acceptance or create a duplicate.
                lost = json.dumps({'auth': token.read_text(), 'op': 'submit', 'key': 'lost-ack',
                    'page_id': saved['page_id'], 'snapshot_id': saved['snapshot_id']}).encode()
                with socket.create_connection(('127.0.0.1', port), timeout=5) as disconnected:
                    disconnected.sendall(struct.pack('>i', len(lost)) + lost)
                recovered = control(port, 'submit', '--key', 'lost-ack', *payload)['value']
                self.assertEqual('COMPLETED', control(port, 'wait', '--task', recovered['task_id'])['value']['state'])
                self.assertEqual(recovered['task_id'], control(port, 'submit', '--key', 'lost-ack', *payload)['value']['task_id'])
                final = control(port, 'wait', '--task', first['task_id'])['value']
                self.assertEqual('COMPLETED', final['state'])
                before = control(port, 'result', '--task', first['task_id'])['value']
                self.assertEqual(saved['snapshot_id'], before['result']['snapshot_id'])
                self.assertEqual(saved['content_hash'], before['result']['content_hash'])
                self.assertFalse(before['crawl_completed_verified'])
                # A direct second H2 opener must fail, while owner clients remain usable.
                cli('page', 'show', saved['page_id'], success=False)
                auth = token.read_text()
                denied = [
                    {'op': 'status', 'task_id': first['task_id']},
                    {'auth': '0' * 64, 'op': 'stop'},
                    {'auth': auth, 'op': 'cancel', 'task_id': first['task_id'], 'pid': 1},
                    {'auth': auth, 'op': 'submit', 'key': 'bad', 'page_id': saved['page_id'],
                     'snapshot_id': saved['snapshot_id'], 'archive_root': str(root / 'escape')},
                    {'auth': auth, 'op': 'unknown'},
                    {'auth': auth, 'op': 'wait', 'task_id': first['task_id'], 'millis': '3000'},
                ]
                for value in denied:
                    reply = raw(port, value)
                    self.assertEqual({'ok': False, 'error': 'OWNER_REQUEST_REJECTED'}, reply)
                self.assertFalse(raw(port, frame=b'x' * 16385)['ok'])
                duplicate = ('{"auth":"' + auth + '","op":"stop","op":"status"}').encode()
                self.assertFalse(raw(port, frame=duplicate)['ok'])
                # One incomplete unauthenticated frame cannot monopolize control past its deadline.
                dripping = socket.create_connection(('127.0.0.1', port), timeout=5)
                drip_stop = threading.Event()
                def drip():
                    try:
                        dripping.sendall(struct.pack('>i', 100))
                        for _ in range(16):
                            if drip_stop.wait(.4):
                                break
                            dripping.sendall(b' ')
                    except OSError:
                        pass
                sender = threading.Thread(target=drip)
                sender.start()
                try:
                    time.sleep(.1)
                    start_wait = time.monotonic()
                    self.assertEqual('COMPLETED', control(port, 'status', '--task', first['task_id'])['value']['state'])
                    self.assertLess(time.monotonic() - start_wait, 5)
                finally:
                    drip_stop.set(); dripping.close(); sender.join(timeout=3)
                self.assertFalse((root / 'escape').exists())
                self.assertEqual(before, control(port, 'result', '--task', first['task_id'])['value'])
                control(port, 'stop')
                self.assertEqual(0, process.wait(timeout=10))
            finally:
                if process.poll() is None:
                    try:
                        control(port, 'stop'); process.wait(timeout=10)
                    finally:
                        if process.poll() is None:
                            process.terminate(); process.wait(timeout=10)
                process.stdout.close(); stderr.close()

            process, port, stderr = start()
            try:
                restored = control(port, 'result', '--task', first['task_id'])['value']
                # Startup legitimately advances registry revision/epoch; immutable evidence does not change.
                for field in ('task_id', 'page_id', 'snapshot_id', 'job_id', 'state', 'result'):
                    self.assertEqual(before[field], restored[field])
                self.assertEqual(first['task_id'], control(port, 'submit', '--key', 'client-a', *payload)['value']['task_id'])
                self.assertEqual('COMPLETED', control(port, 'status', '--task', second['task_id'])['value']['state'])
                control(port, 'stop')
                self.assertEqual(0, process.wait(timeout=10))
            finally:
                if process.poll() is None:
                    try:
                        control(port, 'stop'); process.wait(timeout=10)
                    finally:
                        if process.poll() is None:
                            process.terminate(); process.wait(timeout=10)
                process.stdout.close(); stderr.close()
            # Ordinary offline readback works again once owner relinquishes H2.
            self.assertEqual(saved['content_hash'], cli('page', 'show', saved['page_id'])['content_hash'])


if __name__ == '__main__':
    unittest.main()
