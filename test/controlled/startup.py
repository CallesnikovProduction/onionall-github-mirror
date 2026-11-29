"""Isolated empty-store canonical Frontier/CLI startup; no crawl or volume deletion.

Authors: Стефан Колесников and GPT-6.1 Sol.
"""
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import uuid

ROOT = Path(__file__).resolve().parents[2]


class CommandFailure(RuntimeError):
    def __init__(self, name, code):
        super().__init__(name + ' failed (exit ' + str(code) + ')')
        self.code = code


def run(root=ROOT, execute=subprocess.run):
    project = 'onionall-startup-' + uuid.uuid4().hex[:12]
    state = root / '.runtime/startup' / project
    state.mkdir(parents=True, exist_ok=False)
    token = state / 'admission-token'
    token.write_text(secrets.token_hex(32), encoding='ascii')
    token.chmod(0o600)
    user = '1000:1000' if os.name == 'nt' else str(os.getuid()) + ':' + str(os.getgid())
    environment = dict(os.environ, ONIONALL_RUNTIME_DIR=str(state),
                       ONIONALL_RUNTIME_USER=os.environ.get('ONIONALL_RUNTIME_USER', user))
    compose = ['docker', 'compose', '-p', project, '-f', str(root / 'compose.yaml')]
    result = dict(passed=False, project=project, empty_initial_store=False,
                  volume_retained=False, containers_removed=False,
                  crawl='NOT RUN; startup smoke only')

    def command(args, name, timeout=150):
        with (state / (name + '.log')).open('w', encoding='utf-8') as output:
            outcome = execute(args, cwd=root, env=environment, stdout=output,
                              stderr=subprocess.STDOUT, timeout=timeout)
        if outcome.returncode:
            raise CommandFailure(name, outcome.returncode)

    started = False
    try:
        for artifact in ('target/onionall-brawler.jar', 'target/onionall/bin/onionall',
                         'target/onionall/lib/onionall-cli.jar',
                         'frontier-server/target/urlfrontier-admission.jar'):
            path = root / artifact
            if not path.is_file() or not path.stat().st_size:
                raise RuntimeError('Build paired application/CLI/Frontier first; missing ' + artifact)
        command(['docker', 'info'], 'docker-info', 20)
        command(compose + ['config', '--quiet'], 'config')
        volumes = execute(['docker', 'volume', 'ls', '--filter', 'name=^' + project + '_frontier-data$',
                           '--format', '{{.Name}}'], cwd=root, env=environment,
                          capture_output=True, text=True, timeout=20)
        if volumes.returncode or volumes.stdout.strip():
            raise RuntimeError('Fresh startup project volume identity could not be established')
        result['empty_initial_store'] = True
        started = True
        command(compose + ['up', '-d', '--wait', '--wait-timeout', '120', 'frontier'], 'startup')
        command(compose + ['run', '--rm', '--no-deps', 'probe', 'frontier', 'frontier',
                          '7071', '/state/admission-token'], 'authenticated-readiness')
        command(compose + ['run', '--rm', '--no-deps', 'crawler', '--help'], 'crawler-cli')
        command(compose + ['run', '--rm', '--no-deps', '--entrypoint', 'storm',
                          'crawler', 'version'], 'storm-startup')
        command(compose + ['up', '-d', '--wait', '--wait-timeout', '120', 'frontier'], 'repeated-startup')
        command(compose + ['stop', '--timeout', '120', 'frontier'], 'frontier-stop')
        command(compose + ['rm', '-f', 'frontier'], 'frontier-container-remove')
        command(compose + ['up', '-d', '--wait', '--wait-timeout', '120', 'frontier'], 'recreated-startup')
        command(compose + ['run', '--rm', '--no-deps', 'probe', 'frontier', 'frontier',
                          '7071', '/state/admission-token'], 'recreated-readiness')
        result['passed'] = True
    except (Exception, KeyboardInterrupt) as error:
        result['blocker'] = str(error) or type(error).__name__
        result['exit_code'] = getattr(error, 'code', 130 if isinstance(error, KeyboardInterrupt) else 1)
    finally:
        if started:
            try:
                command(compose + ['logs', '--no-color'], 'services')
                frontier = execute(compose + ['ps', '-aq', 'frontier'], cwd=root, env=environment,
                                   capture_output=True, text=True, timeout=20)
                ids = frontier.stdout.split()
                if frontier.returncode or any(not re.fullmatch(r'[0-9a-f]{12,64}', item) for item in ids):
                    raise RuntimeError('Frontier diagnostic identity unavailable')
                if ids:
                    command(['docker', 'inspect', '--format', '{{json .State.Health}}', *ids], 'frontier-health')
            except Exception as error:
                result['diagnostic_error'] = str(error)
                result['passed'] = False
            try:
                for service in ('crawler', 'probe'):
                    owned = execute(['docker', 'ps', '-q', '--filter',
                                     'label=com.docker.compose.project=' + project, '--filter',
                                     'label=com.docker.compose.service=' + service],
                                    cwd=root, env=environment, capture_output=True, text=True, timeout=20)
                    ids = owned.stdout.split()
                    if owned.returncode or any(not re.fullmatch(r'[0-9a-f]{12,64}', item) for item in ids):
                        raise RuntimeError('Owned ' + service + ' process identity unavailable; shutdown retained for inspection')
                    if ids:
                        command(['docker', 'stop', '--time', '120', *ids], service + '-stop')
                command(compose + ['down', '--timeout', '120'], 'shutdown')
                remaining = execute(['docker', 'ps', '-aq', '--filter',
                                     'label=com.docker.compose.project=' + project],
                                    cwd=root, env=environment, capture_output=True, text=True, timeout=20)
                result['containers_removed'] = remaining.returncode == 0 and not remaining.stdout.strip()
                command(['docker', 'volume', 'inspect', project + '_frontier-data'], 'retained-volume')
                result['volume_retained'] = True
                result['passed'] &= result['containers_removed']
            except Exception as error:
                result['passed'] = False
                result['cleanup_blocker'] = str(error)
        (state / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    print(json.dumps(result, indent=2))
    return 0 if result['passed'] else result.get('exit_code', 1)


if __name__ == '__main__':
    def interrupted(signum, frame):
        raise KeyboardInterrupt()
    signal.signal(signal.SIGTERM, interrupted)
    raise SystemExit(run())
