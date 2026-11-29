"""Canonical Compose mount contract. Container execution is unnecessary."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]


class RuntimeComposeTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which('docker'), 'Compose CLI required; Docker Engine is not needed')
    def test_compose_keeps_tmpfs_options_on_one_absolute_mount(self):
        with tempfile.TemporaryDirectory() as directory:
            environment = dict(os.environ, ONIONALL_RUNTIME_DIR=str(Path(directory) / 'local-fixture'),
                               ONIONALL_RUNTIME_USER='1000:1000')
            result = subprocess.run(['docker', 'compose', '-f', str(ROOT / 'compose.yaml'),
                                     '--profile', 'fixture', '--profile', 'tools', 'config', '--format', 'json'],
                                    env=environment, capture_output=True, text=True, timeout=20)
        self.assertEqual(0, result.returncode, result.stderr)
        services = json.loads(result.stdout)['services']
        for name in ('frontier', 'crawler', 'probe'):
            self.assertEqual(['/tmp:rw,exec,nosuid,nodev,mode=1777'], services[name]['tmpfs'], name)
            self.assertTrue(services[name]['read_only'], name)


    @unittest.skipUnless(shutil.which('docker'), 'Compose CLI required; Docker Engine is not needed')
    def test_default_configuration_needs_no_test_or_operator_variables(self):
        environment = {key: value for key, value in os.environ.items()
                       if not key.startswith(('ONIONALL_', 'M0_', 'M1_', 'M2_', 'COMPOSE_'))}
        result = subprocess.run(['docker', 'compose', '--env-file', os.devnull,
                                 '-f', str(ROOT / 'compose.yaml'), 'config', '--format', 'json'],
                                env=environment, capture_output=True, text=True, timeout=20)
        self.assertEqual(0, result.returncode, result.stderr)
        model = json.loads(result.stdout)
        self.assertEqual('onionall-runtime', model['name'])
        self.assertEqual({'frontier', 'frontier-init'}, set(model['services']))
        self.assertEqual('onionall-runtime_frontier-data', model['volumes']['frontier-data']['name'])

    @unittest.skipUnless(shutil.which('docker'), 'Compose CLI required; Docker Engine is not needed')
    def test_profiles_preserve_isolation_and_on_demand_application(self):
        result = subprocess.run(['docker', 'compose', '-f', str(ROOT / 'compose.yaml'),
                                 '--profile', 'tor', '--profile', 'fixture', '--profile', 'tools',
                                 'config', '--format', 'json'],
                                capture_output=True, text=True, timeout=20)
        self.assertEqual(0, result.returncode, result.stderr)
        model = json.loads(result.stdout)
        self.assertTrue(model['networks']['crawler']['internal'])
        for name in ('frontier', 'crawler', 'probe', 'socks-fixture'):
            service = model['services'][name]
            self.assertEqual({'crawler'}, set(service['networks']), name)
            self.assertFalse(service.get('ports'), name)
            self.assertEqual(['ALL'], service['cap_drop'], name)
            self.assertTrue(service['read_only'], name)
        self.assertEqual({'crawler', 'outbound'}, set(model['services']['tor']['networks']))
        for name in ('crawler', 'probe'):
            self.assertEqual(['tools'], model['services'][name]['profiles'])
        self.assertEqual('service_completed_successfully',
                         model['services']['frontier']['depends_on']['frontier-init']['condition'])


if __name__ == '__main__':
    unittest.main()
