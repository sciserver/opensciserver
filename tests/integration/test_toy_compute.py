"""The runner owns claims/reporting; a narrow broker probe handles privileged observations/cleanup."""
import time
import unittest

import testutil


class TestToyCompute(unittest.TestCase):
    def test_ready(self):
        fixture = testutil.BROKER.request('GET', '/toy-compute')
        self.assertGreater(fixture['domainId'], 0)
        self.assertTrue(fixture['generation'])
        self.assertNotIn('apiToken', fixture)
        self.assertNotIn('password', fixture)

    def test_lifecycle(self):
        deadline = time.monotonic() + 250
        while time.monotonic() < deadline:
            result = testutil.BROKER.request('POST', '/toy-compute/probe')
            probe = result.get('probe', {})
            if probe.get('state') == 'finished':
                self.assertEqual(probe.get('outcome'), 'passed', probe.get('detail', 'No probe detail'))
                return
            time.sleep(2)
        self.fail('Compute lifecycle/cleanup did not finish; inspect saved compute state and namespace events. '
                  'The service continues expiry cleanup and retains ownership.')
