"""Bounded deployment/ownership controls; runtime acceptance uses real containers."""
import json
import contextlib
import io
from pathlib import Path
import subprocess
import tempfile
import unittest

from deployment import configure_fixture_address, stock_services
from startup import run


class DeploymentTest(unittest.TestCase):
    def test_override_requires_owned_evidence_and_known_scenario(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.assertRaises(ValueError, stock_services, root, root / 'elsewhere')
            self.assertRaises(ValueError, stock_services, root, root / '.runtime/fresh', 'unknown')

    def test_selected_owner_image_and_only_transport_roles(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            services = stock_services(root, root / '.runtime/fresh', 'transport',
                                      {'ONIONALL_RUNTIME_USER': '12345:34567',
                                       'ONIONALL_STORM_IMAGE': 'owned-fixture',
                                       'ONIONALL_PULL_POLICY': 'never'})
            self.assertEqual({'frontier-init', 'frontier', 'crawler', 'probe'}, set(services))
            self.assertEqual('12345:34567', services['frontier']['user'])
            self.assertEqual('owned-fixture', services['crawler']['image'])
            self.assertTrue(all(s['pull_policy'] == 'never' for s in services.values()))
            self.assertIn('dev.onionall.brawler.transport.FrontierProbe', services['probe']['entrypoint'])

    def test_observed_fixture_address_pins_exact_filter_and_rejects_ambiguous_network(self):
        with tempfile.TemporaryDirectory() as directory:
            evidence = Path(directory)
            config = evidence / 'crawler-conf.yaml'
            config.write_text('config:\n  http.filter.ipaddress.include: "127.0.0.1"\n')
            fixture = {'Config': {'Labels': {'com.docker.compose.service': 'fixture'}},
                       'NetworkSettings': {'Networks': {'owned_crawler': {'IPAddress': '172.22.0.7'}}}}
            configure_fixture_address(evidence, [fixture])
            self.assertIn('"172.22.0.7"', config.read_text())
            fixture['NetworkSettings']['Networks']['other'] = {'IPAddress': '172.23.0.7'}
            self.assertRaises(ValueError, configure_fixture_address, evidence, [fixture])


class StartupFailureTest(unittest.TestCase):
    def test_missing_artifact_cannot_invoke_compose_or_initialize_state_volume(self):
        with tempfile.TemporaryDirectory() as directory:
            calls = []
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(1, run(Path(directory), lambda *args, **kwargs: calls.append(args)))
            self.assertEqual([], calls)

    def test_startup_failure_survives_cleanup_failure_and_retains_data(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for artifact in ('target/onionall-brawler.jar', 'target/onionall/bin/onionall',
                             'target/onionall/lib/onionall-cli.jar',
                             'frontier-server/target/urlfrontier-admission.jar'):
                path = root / artifact
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b'owned fixture')
            calls = []

            def execute(args, **kwargs):
                calls.append(args)
                return subprocess.CompletedProcess(args, 42 if 'up' in args else 43 if 'down' in args else 0,
                                                   stdout='')

            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(42, run(root, execute))
            self.assertTrue(any('down' in args for args in calls))
            self.assertFalse(any('-v' in args or 'prune' in args for args in calls))
            results = list((root / '.runtime/startup').glob('*/result.json'))
            result = json.loads(results[0].read_text())
            self.assertIn('startup failed (exit 42)', result['blocker'])
            self.assertIn('shutdown failed (exit 43)', result['cleanup_blocker'])
            self.assertTrue((results[0].parent / 'admission-token').is_file())


if __name__ == '__main__':
    unittest.main()
