"""Preserve the transport harness mount and network boundaries after consolidation."""
import importlib.util
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('transport_deployment', Path(__file__).with_name('deployment.py'))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class TransportDeploymentTest(unittest.TestCase):
    def test_stock_harness_keeps_restricted_mounts_and_separate_origin_network(self):
        with tempfile.TemporaryDirectory(dir=ROOT / '.runtime') as temporary:
            evidence = Path(temporary)
            config = module.deployment(ROOT, evidence, {'ONIONALL_RUNTIME_USER': '12345:34567'})
        services = config['services']
        for name in ('crawler', 'probe'):
            self.assertEqual('12345:34567', services[name]['user'])
            self.assertNotIn(str(ROOT) + ':/workspace:ro', services[name]['volumes'])
            self.assertFalse(any('/run/secrets/' in mount for mount in services[name]['volumes']))
        self.assertEqual(['fixture'], services['fixture']['networks'])
        self.assertEqual(['fixture', 'outbound'], services['onion']['networks'])
        self.assertTrue(config['networks']['fixture']['internal'])
        self.assertEqual(['onion-state:/onion-state'], services['tor-state-init']['volumes'])
        self.assertEqual('service_completed_successfully', services['onion']['depends_on']['tor-state-init']['condition'])
        self.assertEqual('12345:34567', services['frontier-init']['environment']['ONIONALL_RUNTIME_USER'])


if __name__ == '__main__':
    unittest.main()
