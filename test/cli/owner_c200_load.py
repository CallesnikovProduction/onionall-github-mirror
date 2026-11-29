"""Bounded real-owner load harness; MANUAL_IMPORT pinned readback, never crawler load.

Fresh closed-corpus copies isolate lifetime task caps. Requested levels above the
32-record cap are saturation probes, not claimed active/accepted C200 sessions.
Authors: Стефан Колесников, GPT-6.1 Sol.
"""
import argparse
import calendar
import concurrent.futures
import hashlib
import json
import math
import os
from pathlib import Path
import queue
import re
import secrets
import shutil
import socket
import struct
import subprocess
import threading
import time
import uuid

ROOT = Path(__file__).resolve().parents[2]
EVIDENCE = ROOT / '.runtime/evidence/c200-profile-r200'
LEVELS = (1, 4, 8, 16, 32, 64, 100, 128, 200)
TERMINAL = {'COMPLETED', 'FAILED', 'CANCELLED', 'PAUSED'}
CORPUS_BASE = 'http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/corpus/'


def percentiles(values):
    ordered = sorted(values)
    return {f'p{p}': ordered[max(0, math.ceil(len(ordered) * p / 100) - 1)] if ordered else None for p in (50, 95, 99)}


def saturation(rows):
    rejected = any(row.get('outcome') == 'REJECTED' for row in rows)
    accepted = sum('task_id' in row for row in rows)
    return rejected and accepted == 32, rejected and accepted < 32


def check_arrival_origin(rows, setup_finished_ns):
    if any(row.get('scheduled_ns', setup_finished_ns) < setup_finished_ns for row in rows):
        raise AssertionError('OPEN_LOOP_SCHEDULE_PREDATES_SETUP')


def instant_nanos(value):
    match = re.fullmatch(r'(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d{1,9}))?Z', value or '')
    if not match:
        return None
    return calendar.timegm(time.strptime(match[1], '%Y-%m-%dT%H:%M:%S')) * 10**9 + int((match[2] or '').ljust(9, '0'))


def active_interval_peak(events):
    endpoints = []
    for event in events:
        start, end = instant_nanos(event.get('started_at')), instant_nanos(event.get('finished_at'))
        if start is not None and end is not None and end > start:
            endpoints.extend(((start, 1), (end, -1)))
    active = maximum = 0
    for _, delta in sorted(endpoints):
        active += delta; maximum = max(maximum, active)
    return maximum if endpoints else None


def enrich_run(run):
    """Read only stopped archives after all measured owners have exited."""
    library = ROOT / 'target/onionall/lib' / ('onionall_content.dll' if os.name == 'nt' else 'libonionall_content.so')
    command = [java_command(), '--enable-native-access=ALL-UNNAMED', '-Xmx512m', '-Donionall.content.library=' + str(library),
               '-cp', str(ROOT / 'target/onionall/lib/*'), str(ROOT / 'test/cli/C200ArchiveFixture.java'), '--events', str(run)]
    with (run / 'events-readback.log').open('w', encoding='utf-8') as log:
        subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, timeout=180, check=True)
    summary = json.loads((run / 'summary.json').read_text(encoding='utf-8'))
    summary['corpus_selection'] = 'DETERMINISTIC_SEQUENTIAL_GENERATOR_AND_EVENLY_SPACED_SAMPLES_NO_PRNG'
    summary.pop('seed', None)
    if 'client_clock' not in summary:
        legacy = time.get_clock_info('monotonic')
        summary['client_clock'] = {'clock': 'monotonic_ns', 'implementation': legacy.implementation,
                                   'resolution_seconds': legacy.resolution, 'legacy_quantized_measurements': True}
    summary['measured_bundle_sha256'] = {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in
        (ROOT / 'target/onionall/lib/onionall-cli.jar', library) if path.is_file()}
    cases = {}
    for result in run.glob('c*/result.json'):
        value = json.loads(result.read_text(encoding='utf-8'))
        events = json.loads(result.with_name('events.json').read_text(encoding='utf-8'))
        metrics = json.loads(result.with_name('metrics.json').read_text(encoding='utf-8'))
        records = json.loads(result.with_name('requests.json').read_text(encoding='utf-8'))
        by_id = {event['task_id']: event for event in events}
        for record in records:
            if record.get('task_id') in by_id:
                record.update({key: by_id[record['task_id']].get(key) for key in ('accepted_at', 'started_at', 'finished_at')})
        value['persisted_active_interval_peak'] = active_interval_peak(events)
        value['concurrency_time_basis'] = 'PERSISTED_OWNER_INSTANT_NANOSECONDS_NOT_100MS_METRICS_SAMPLES'
        value['workload_shape'] = 'BOUNDED_OPEN_LOOP_ARRIVALS' if value['mode'] == 'open' else 'BOUNDED_CLOSED_LOOP_BURST_ONE_TASK_PER_CLIENT'
        for source, target in [('cpu_nanos', 'sampled_cpu_delta_nanos'), ('gc_count', 'sampled_gc_count_delta'), ('gc_millis', 'sampled_gc_millis_delta')]:
            readings = [metric[source] for metric in metrics if isinstance(metric.get(source), int) and metric[source] >= 0]
            value[target] = max(0, readings[-1] - readings[0]) if readings else None
        value['heap_peak_bytes'] = max((metric.get('heap_used_bytes', 0) for metric in metrics), default=None)
        value['metrics_delta_window'] = 'FIRST_TO_LAST_100MS_SAMPLE_MAY_OMIT_START_OR_TAIL'
        value['client_clock'] = summary['client_clock']
        value['limitations'] += ['Closed mode is bounded burst, not sustained closed-loop throughput',
                                 'Separate smoke warmup primes host caches only; each measured owner is a fresh JVM',
                                 'Persisted interval high-water assumes no wall-clock regression during one owner lifetime']
        value['limitations'] = list(dict.fromkeys(value['limitations']))
        result.write_text(json.dumps(value, indent=2), encoding='utf-8')
        result.with_name('requests.json').write_text(json.dumps(records, indent=2), encoding='utf-8')
        cases[(value['corpus_requested'], value['mode'], value['requested_level'], int(result.parent.name.rsplit('-r', 1)[1]))] = value
    for index, old in enumerate(summary['cases']):
        if 'accepted' not in old:
            continue
        # Warmup is the only repeat zero; remaining cases are ordered by repeat.
        key_prefix = (old['corpus_requested'], old['mode'], old['requested_level'])
        matching = [key for key in cases if key[:3] == key_prefix and ((key[3] == 0) == bool(old.get('warmup')))]
        for key in sorted(matching):
            candidate = cases[key]
            if candidate.get('_used'):
                continue
            summary['cases'][index] = {k: v for k, v in candidate.items() if k != '_used'} | ({'warmup': True} if old.get('warmup') else {})
            candidate['_used'] = True
            break
    (run / 'summary.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')


def receive(sock, size):
    value = bytearray()
    while len(value) < size:
        part = sock.recv(size - len(value))
        if not part:
            raise EOFError('Owner response incomplete')
        value.extend(part)
    return bytes(value)


def rpc(port, token, payload):
    body = json.dumps({'auth': token, **payload}, separators=(',', ':')).encode()
    if len(body) > 384 * 1024:
        raise ValueError('Request limit exceeded')
    with socket.create_connection(('127.0.0.1', port), timeout=5) as sock:
        sock.sendall(struct.pack('>i', len(body)) + body)
        size = struct.unpack('>i', receive(sock, 4))[0]
        if not 1 <= size <= 131072:
            raise ValueError('Response limit violated')
        return json.loads(receive(sock, size))


def clone_archive(source, destination):
    # H2 must be copied, NEVER hard-linked: each case writes its own database.
    def copy(path, target):
        if Path(path).parent.name == 'objects':
            os.link(path, target)
        else:
            shutil.copy2(path, target)
        return target
    shutil.copytree(source, destination, copy_function=copy)


def verify_corpus_manifest(archive, metadata):
    """Independent post-close byte verification, not another archive writer."""
    if not metadata.get('documents_manifest'):
        return {'all_hash_manifest_verified': False, 'reason': 'LEGACY_TEMPLATE_WITHOUT_FULL_HASH_MANIFEST'}
    if metadata['documents_manifest'] != 'document-hashes.json':
        raise ValueError('Unexpected fixture manifest name')
    encoded = (archive.parent / 'document-hashes.json').read_bytes()
    if hashlib.sha256(encoded).hexdigest() != metadata['documents_manifest_sha256']:
        raise AssertionError('Fixture manifest digest mismatch')
    documents = json.loads(encoded)
    if len(documents) != metadata['imported_documents'] or len(documents) != metadata['requested_documents']:
        raise AssertionError('Fixture manifest count mismatch')
    total = 0
    hashes = set()
    identities = {key: set() for key in ('page_id', 'snapshot_id', 'source_url')}
    jobs = set()
    for index, row in enumerate(documents):
        digest = row['content_hash']
        if row['index'] != index or not re.fullmatch('[a-f0-9]{64}', digest):
            raise AssertionError('Fixture manifest identity invalid')
        for key in ('page_id', 'snapshot_id', 'job_id'):
            if str(uuid.UUID(row[key])) != row[key]:
                raise AssertionError('Fixture UUID identity invalid')
        if row['source_url'] != CORPUS_BASE + str(index):
            raise AssertionError('Fixture source URL mismatch')
        for key, seen in identities.items():
            if row[key] in seen:
                raise AssertionError('Fixture duplicate ' + key)
            seen.add(row[key])
        jobs.add(row['job_id'])
        path = archive / 'objects' / (digest + '.html')
        if path.is_symlink() or not path.is_file() or not 1 <= path.stat().st_size <= 131072:
            raise AssertionError('Fixture blob type/size invalid')
        body = path.read_bytes()
        if hashlib.sha256(body).hexdigest() != digest:
            raise AssertionError('Fixture blob digest mismatch')
        hashes.add(digest); total += len(body)
    return {'all_hash_manifest_verified': True, 'documents_verified': len(documents),
            'unique_hashes_verified': len(hashes), 'source_bytes_verified': total,
            'unique_page_ids': len(identities['page_id']), 'unique_snapshot_ids': len(identities['snapshot_id']),
            'unique_source_urls': len(identities['source_url']), 'unique_job_ids': len(jobs),
            'manifest_sha256': metadata['documents_manifest_sha256']}


def java_command():
    home = os.environ.get('JAVA_HOME')
    java = Path(home) / 'bin' / ('java.exe' if os.name == 'nt' else 'java') if home else Path(shutil.which('java') or 'java')
    return str(java)


def rss_bytes(pid):
    if os.name == 'nt':
        import ctypes
        from ctypes import wintypes
        class Counters(ctypes.Structure):
            _fields_ = [('cb', wintypes.DWORD), ('PageFaultCount', wintypes.DWORD)] + [(name, ctypes.c_size_t) for name in
                ('PeakWorkingSetSize', 'WorkingSetSize', 'QuotaPeakPagedPoolUsage', 'QuotaPagedPoolUsage',
                 'QuotaPeakNonPagedPoolUsage', 'QuotaNonPagedPoolUsage', 'PagefileUsage', 'PeakPagefileUsage')]
        kernel = ctypes.WinDLL('kernel32', use_last_error=True)
        kernel.OpenProcess.restype = wintypes.HANDLE
        kernel.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        handle = kernel.OpenProcess(0x0400 | 0x0010, False, pid)
        if not handle:
            return None
        try:
            data = Counters(); data.cb = ctypes.sizeof(data)
            query_memory = ctypes.WinDLL('psapi').GetProcessMemoryInfo
            query_memory.argtypes = [wintypes.HANDLE, ctypes.POINTER(Counters), wintypes.DWORD]
            query_memory.restype = wintypes.BOOL
            return int(data.WorkingSetSize) if query_memory(handle, ctypes.byref(data), data.cb) else None
        finally:
            kernel.CloseHandle.argtypes = [wintypes.HANDLE]; kernel.CloseHandle(handle)
    try:
        values = Path(f'/proc/{pid}/status').read_text().splitlines()
        return int(next(line for line in values if line.startswith('VmRSS:')).split()[1]) * 1024
    except (OSError, StopIteration):
        return None


def corpus(run, count, chunk_size=0):
    state = run / f'corpus-{count}'; state.mkdir()
    archive, index = state / 'archive', state / 'index.json'
    library = ROOT / 'target/onionall/lib' / ('onionall_content.dll' if os.name == 'nt' else 'libonionall_content.so')
    command = [java_command(), '--enable-native-access=ALL-UNNAMED', '-Xmx512m',
               '-Donionall.content.library=' + str(library), '-cp', str(ROOT / 'target/onionall/lib/*'),
               str(ROOT / 'test/cli/C200ArchiveFixture.java'), str(archive), str(count), str(index), str(chunk_size)]
    with (state / 'prepare.log').open('w', encoding='utf-8') as log:
        result = subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, timeout=1800)
    metadata = json.loads(index.read_text(encoding='utf-8')) if index.is_file() else {'complete': False, 'stop_reason': 'PREPARE_FAILED'}
    return archive, metadata | {'prepare_exit': result.returncode}


def start_owner(state, archive, workers, jfr_name):
    bundle = ROOT / 'target/onionall/bin/onionall'
    launcher = ([shutil.which('bash') or 'C:/Program Files/Git/bin/bash.exe', str(bundle)] if os.name == 'nt' else [str(bundle)])
    token = state / 'capability'; token.write_text(secrets.token_hex(32), encoding='ascii'); token.chmod(0o600)
    environment = dict(os.environ, NO_COLOR='1')
    options = environment.get('JAVA_TOOL_OPTIONS', '') + ' -Xmx512m'
    prefix = os.environ.get('ONIONALL_C200_JFR')
    jfr = None
    if prefix:
        jfr = Path(prefix + '-' + jfr_name + '.jfr').resolve()
        if ROOT.joinpath('.runtime').resolve() not in jfr.parents:
            raise ValueError('JFR output must stay under ignored .runtime')
        jfr.parent.mkdir(parents=True, exist_ok=True)
        options += ' -Xlog:jfr*=warning "-XX:StartFlightRecording=settings=profile,dumponexit=true,filename=' + jfr.as_posix() + '"'
    environment['JAVA_TOOL_OPTIONS'] = options
    stderr = (state / 'owner.stderr.log').open('w', encoding='utf-8')
    # Retain the exact planned endpoint for authenticated cleanup even if startup
    # diagnostics prevent readiness parsing. Port contention fails closed.
    with socket.socket() as reservation:
        reservation.bind(('127.0.0.1', 0)); planned_port = reservation.getsockname()[1]
    process = subprocess.Popen([*launcher, '--json', '--archive-dir', str(archive), 'owner', '--port', str(planned_port),
        '--token-file', str(token), 'serve', '--workers', str(workers), '--lifetime-seconds', '180'],
        cwd=ROOT, env=environment, stdout=subprocess.PIPE, stderr=stderr, text=True, encoding='utf-8')
    replies = queue.Queue()
    def startup_reader():
        with (state / 'owner.stdout.log').open('w', encoding='utf-8') as log:
            for number, line in enumerate(process.stdout):
                log.write(line); log.flush()
                if number > 32 or len(line) > 8192:
                    replies.put(None); return
                if line.lstrip().startswith('{'):
                    try: replies.put(json.loads(line))
                    except json.JSONDecodeError: replies.put(None)
                    return
                if not jfr:
                    replies.put(None); return
            replies.put(None)
    threading.Thread(target=startup_reader, daemon=True).start()
    try:
        ready = replies.get(timeout=30)
        if not isinstance(ready, dict) or not ready.get('owner_ready') or ready.get('port') != planned_port:
            raise RuntimeError('Owner readiness rejected')
        return process, stderr, ready['port'], token.read_text(), str(jfr) if jfr else None
    except BaseException:
        if process.poll() is None:
            try:
                rpc(planned_port, token.read_text(), {'op': 'stop'}); process.wait(timeout=10)
            except Exception:
                if process.poll() is None:
                    process.terminate(); process.wait(timeout=10)
        process.stdout.close(); stderr.close()
        raise


def run_case(run, template, samples, count, mode, level, repeat, workers, arrival_hz):
    label = f'c{count}-{mode}-l{level}-r{repeat}'
    state = run / label; state.mkdir()
    archive = state / 'archive'; clone_archive(template, archive)
    process, stderr, port, token, jfr = start_owner(state, archive, workers, label)
    stop, monitor_stop = threading.Event(), threading.Event()
    rows, snapshots, faults = [], [], []
    exit_code = None
    lock = threading.Lock()
    setup_started_ns = time.perf_counter_ns()
    start_disk = sum(path.stat().st_size for path in archive.rglob('*') if path.is_file())

    def monitor():
        while not monitor_stop.is_set():
            try:
                metrics = rpc(port, token, {'op': 'metrics'})
                if metrics.get('ok'):
                    value = metrics['value'] | {'observed_ns': time.perf_counter_ns(), 'rss_bytes': rss_bytes(metrics['value']['owner_pid'])}
                    snapshots.append(value)
                    if value.get('heap_used_bytes', 0) > 448 * 1024 * 1024 or value.get('live_threads', 0) > 256:
                        faults.append('RESOURCE_THRESHOLD'); stop.set()
            except Exception as error:
                faults.append('METRICS_' + type(error).__name__)
            monitor_stop.wait(.1)

    monitoring = threading.Thread(target=monitor, daemon=True); monitoring.start()

    def task(number):
        scheduled = origin + int(number * 1e9 / arrival_hz) if mode == 'open' else time.perf_counter_ns()
        if mode == 'open':
            stop.wait(max(0, (scheduled - time.perf_counter_ns()) / 1e9))
        if stop.is_set():
            return {'number': number, 'outcome': 'NOT_SENT_SAFE_STOP', 'scheduled_ns': scheduled}
        sample = samples[number % len(samples)]
        sent = time.perf_counter_ns()
        row = {'number': number, 'scheduled_ns': scheduled, 'sent_ns': sent, 'arrival_lateness_ns': max(0, sent - scheduled)}
        try:
            reply = rpc(port, token, {'op': 'submit', 'key': f'case-{number}', 'page_id': sample['page_id'], 'snapshot_id': sample['snapshot_id']})
            row['ack_ns'] = time.perf_counter_ns()
            if not reply.get('ok'):
                row['outcome'] = 'REJECTED'; stop.set(); return row
            accepted = reply['value']; row['task_id'] = accepted['task_id']
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                view = rpc(port, token, {'op': 'result', 'task_id': row['task_id']})
                if not view.get('ok'):
                    raise AssertionError('ACCEPTED_ID_LOST')
                value = view['value']
                if value['state'] in TERMINAL:
                    row['state'] = value['state']; row['queue_wait_nanos'] = value.get('queue_wait_nanos')
                    if value['state'] == 'COMPLETED':
                        evidence = value['result']
                        if any(evidence.get(field) != sample[field] for field in ('page_id', 'snapshot_id', 'job_id', 'content_hash')):
                            raise AssertionError('EVIDENCE_IDENTITY_MISMATCH')
                        if sample['marker'] not in json.dumps(evidence, ensure_ascii=False):
                            raise AssertionError('EXPECTED_CONTENT_MISSING')
                        row['outcome'] = 'CORRECT'
                    else:
                        row['outcome'] = value['state']
                    return row
                time.sleep(.005)  # Fixed measured polling cadence, never a fixture state transition.
            row['outcome'] = 'TIMEOUT'; faults.append('ACCEPTED_TASK_TIMEOUT'); stop.set()
        except Exception as error:
            row['outcome'] = 'ERROR'; row['error_type'] = type(error).__name__
            faults.append(str(error) if isinstance(error, AssertionError) else type(error).__name__); stop.set()
        finally:
            row['finished_ns'] = time.perf_counter_ns()
            row['end_to_end_ns'] = row['finished_ns'] - sent
            row['scheduled_to_finish_ns'] = row['finished_ns'] - scheduled
        return row

    # Filesystem inventory/metrics setup must not backdate open-loop arrivals.
    setup_finished_ns = time.perf_counter_ns()
    origin = time.perf_counter_ns()
    try:
        concurrency = min(level, 32)
        with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as clients:
            for result in clients.map(task, range(level)):
                rows.append(result)
        if mode == 'open':
            try: check_arrival_origin(rows, setup_finished_ns)
            except AssertionError as failure: faults.append(str(failure))
        # Every accepted identity must still exist after the load; failed/rejected work is never hidden.
        for row in rows:
            if 'task_id' in row and not rpc(port, token, {'op': 'status', 'task_id': row['task_id']}).get('ok'):
                faults.append('ACCEPTED_ID_LOST_AFTER_LOAD')
        monitor_stop.set(); monitoring.join(timeout=6)
        if monitoring.is_alive():
            faults.append('METRICS_MONITOR_DID_NOT_STOP')
        stopped = rpc(port, token, {'op': 'stop'})
        if not stopped.get('ok'):
            faults.append('STOP_REJECTED')
        exit_code = process.wait(timeout=10)
        if exit_code != 0:
            faults.append('OWNER_NONZERO_EXIT')
    finally:
        monitor_stop.set(); monitoring.join(timeout=6)
        if process.poll() is None:
            try:
                rpc(port, token, {'op': 'stop'}); process.wait(timeout=10)
            except Exception:
                if process.poll() is None:
                    process.terminate(); process.wait(timeout=10)
        process.stdout.close(); stderr.close()
    outcomes = {name: sum(row.get('outcome') == name for row in rows) for name in sorted({row.get('outcome') for row in rows})}
    capacity_reached, premature_rejection = saturation(rows)
    if premature_rejection:
        faults.append('UNEXPECTED_REJECTION_BELOW_RECORD_CAP')
    sent = [row for row in rows if 'sent_ns' in row]
    elapsed = (max((row.get('finished_ns', origin) for row in rows), default=origin) - origin) / 1e9
    summary = {'corpus_requested': count, 'mode': mode, 'requested_level': level, 'client_threads': concurrency,
        'worker_limit': workers, 'retention_task_cap': 32, 'source_kind': 'MANUAL_IMPORT', 'network_requests': 0,
        'outcomes': outcomes, 'accepted': sum('task_id' in row for row in rows), 'sent': len(sent),
        'correct': outcomes.get('CORRECT', 0), 'elapsed_seconds': elapsed,
        'workload_origin_ns': origin, 'setup_finished_ns': setup_finished_ns,
        'setup_duration_ns': setup_finished_ns - setup_started_ns, 'workload_origin_basis': 'AFTER_DISK_INVENTORY_AND_MONITOR_SETUP',
        'correct_per_second': outcomes.get('CORRECT', 0) / elapsed if elapsed else None,
        'end_to_end_ns': percentiles([row['end_to_end_ns'] for row in sent]),
        'scheduled_to_finish_ns': percentiles([row['scheduled_to_finish_ns'] for row in sent]),
        'arrival_lateness_ns': percentiles([row['arrival_lateness_ns'] for row in sent]),
        'queue_wait_nanos': percentiles([row['queue_wait_nanos'] for row in rows if row.get('queue_wait_nanos') is not None]),
        'observed_active_peak': max((m.get('active_workers', 0) for m in snapshots), default=None),
        'observed_queue_peak': max((m.get('queued_work', 0) for m in snapshots), default=None),
        'rss_peak_bytes': max((m['rss_bytes'] for m in snapshots if m['rss_bytes'] is not None), default=None),
        'disk_growth_bytes': sum(path.stat().st_size for path in archive.rglob('*') if path.is_file()) - start_disk,
        'faults': faults, 'safe_saturation': capacity_reached and not faults, 'jfr': jfr,
        'owner_exit_code': exit_code,
        'limitations': ['Offline readback only; no crawler/Frontier/network concurrency',
                        'At most 32 retained tasks; levels beyond cap measure rejection, not 200 accepted sessions',
                        'Metrics polling overhead included; clients use same authenticated IPC as packaged CLI',
                        '32 deterministic samples spread across corpus; fresh JVM, OS caches are not flushed',
                        'No active-file/mixed acquisition load; see separate packaged two-session control']}
    (state / 'result.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
    (state / 'requests.json').write_text(json.dumps(rows, indent=2), encoding='utf-8')
    (state / 'metrics.json').write_text(json.dumps(snapshots, indent=2), encoding='utf-8')
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--corpora', default='100', help='Comma-separated 100,1000,10000; larger preparations are explicit opt-in')
    parser.add_argument('--levels', default=','.join(map(str, LEVELS)))
    parser.add_argument('--modes', default='closed,open')
    parser.add_argument('--repeats', type=int, default=3)
    parser.add_argument('--workers', type=int, default=2)
    parser.add_argument('--arrival-hz', type=float, default=20)
    parser.add_argument('--enrich-run', type=Path, help='Post-read persisted timestamps from an already stopped completed run')
    parser.add_argument('--prepare-chunk-size', type=int, choices=(0, 1000), default=0)
    parser.add_argument('--prepare-only', action='store_true')
    parser.add_argument('--reuse-corpus', type=Path, help='Index of an already prepared, stopped owned corpus under evidence')
    args = parser.parse_args()
    if args.enrich_run:
        enrich_run(args.enrich_run.resolve()); return 0
    counts, levels, modes = [int(x) for x in args.corpora.split(',')], [int(x) for x in args.levels.split(',')], args.modes.split(',')
    if not(set(counts) <= {100, 1000, 10000} and set(levels) <= set(LEVELS) and set(modes) <= {'closed', 'open'} and
           1 <= args.repeats <= 3 and 1 <= args.workers <= 4 and 0 < args.arrival_hz <= 100):
        parser.error('Use bounded declared corpora/levels/modes/repeats/workers/rate')
    run = EVIDENCE / ('load-' + str(uuid.uuid4())); run.mkdir(parents=True)
    summary = {'scope': 'BOUNDED_PINNED_ARCHIVE_OWNER_LOAD',
               'corpus_selection': 'DETERMINISTIC_SEQUENTIAL_GENERATOR_AND_EVENLY_SPACED_SAMPLES_NO_PRNG', 'cases': [], 'corpora': [],
               'machine': {'os': os.name, 'cpu_count': os.cpu_count(), 'free_disk_bytes': shutil.disk_usage(run).free},
               'thresholds': {'owner_xmx_bytes': 512 * 1024 * 1024, 'heap_stop_bytes': 448 * 1024 * 1024, 'thread_stop': 256}}
    clock = time.get_clock_info('perf_counter')
    summary['client_clock'] = {'implementation': clock.implementation, 'resolution_seconds': clock.resolution, 'clock': 'perf_counter_ns'}
    try:
        for count in counts:
            if shutil.disk_usage(run).free < 2 * 1024**3:
                summary['stop_reason'] = 'DISK_HEADROOM'; return 2
            if args.reuse_corpus:
                index = args.reuse_corpus.resolve()
                if EVIDENCE.resolve() not in index.parents or len(counts) != 1:
                    raise ValueError('Reuse only one own retained corpus under evidence')
                metadata = json.loads(index.read_text(encoding='utf-8'))
                if metadata.get('requested_documents') != count:
                    raise ValueError('Corpus size mismatch')
                template = index.parent / 'archive'
                metadata['reused_index'] = str(index)
            else:
                template, metadata = corpus(run, count, args.prepare_chunk_size)
            summary['corpora'].append(metadata)
            if not metadata.get('complete'):
                summary['stop_reason'] = 'CORPUS_PREPARATION_BOUND'; return 2
            metadata['postclose_verification'] = verify_corpus_manifest(template, metadata)
            if args.prepare_only:
                continue
            library = ROOT / 'target/onionall/lib' / ('onionall_content.dll' if os.name == 'nt' else 'libonionall_content.so')
            verification = run / ('corpus-' + str(count) + '-catalog-verification.json')
            command = [java_command(), '--enable-native-access=ALL-UNNAMED', '-Xmx512m', '-Donionall.content.library=' + str(library),
                       '-cp', str(ROOT / 'target/onionall/lib/*'), str(ROOT / 'test/cli/C200ArchiveFixture.java'),
                       '--verify-catalog', str(index if args.reuse_corpus else template.parent / 'index.json')]
            verified = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, encoding='utf-8', timeout=180, check=True)
            verification.write_text(verified.stdout, encoding='utf-8')
            metadata['postclose_catalog_verification'] = json.loads(verified.stdout)
            warmup = run_case(run, template, metadata['samples'], count, 'closed', 1, 0, args.workers, args.arrival_hz)
            warmup['warmup'] = True; summary['cases'].append(warmup)
            for mode in modes:
                saturated = False
                for level in levels:
                    if saturated:
                        summary['cases'].append({'corpus_requested': count, 'mode': mode, 'requested_level': level,
                                                 'status': 'NOT_RUN_SAFE_SATURATION'}); continue
                    for repeat in range(1, args.repeats + 1):
                        result = run_case(run, template, metadata['samples'], count, mode, level, repeat, args.workers, args.arrival_hz)
                        summary['cases'].append(result)
                        print(json.dumps({'case': len(summary['cases']), 'mode': mode, 'level': level,
                                          'accepted': result['accepted'], 'outcomes': result['outcomes']}), flush=True)
                        if result['faults']:
                            summary['stop_reason'] = 'CORRECTNESS_OR_RESOURCE_FAILURE'; return 1
                        if result['safe_saturation']:
                            saturated = True; break
        return 0
    finally:
        (run / 'summary.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
        print('C200 load evidence:', run, flush=True)


if __name__ == '__main__':
    raise SystemExit(main())
