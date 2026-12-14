"""Compute selection, failure propagation and the image's fixed workload contract."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import runner
import test_toy_compute as toy


class ToyComputeChecks(unittest.TestCase):
    def test_suite_and_dependencies_are_explicit(self):
        with patch.dict(os.environ, {}, clear=True), contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(runner.main(['--plan', '--suite', 'compute']), 0)
        self.assertEqual(json.loads(out.getvalue())['requested'], ['toy-compute.ready', 'toy-compute.lifecycle'])
        plan = runner.resolve(runner.load_catalog(), ['toy-compute.lifecycle'])
        self.assertEqual([test['id'] for test in plan['tests']], ['toy-compute.ready', 'toy-compute.lifecycle'])
        with patch.dict(os.environ, {}, clear=True), contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(runner.main(['--plan']), 0)
        self.assertFalse(any(test['id'].startswith('toy-') for test in json.loads(out.getvalue())['tests']))

    def test_lifecycle_requires_finished_cleanup_and_passed_outcome(self):
        broker = Mock()
        broker.request.side_effect = [
            {'probe': {'state': 'cleaning', 'outcome': 'passed'}},
            {'probe': {'state': 'finished', 'outcome': 'passed'}}]
        with patch.object(toy.testutil, 'BROKER', broker), patch.object(toy.time, 'sleep'):
            toy.TestToyCompute().test_lifecycle()
        self.assertEqual(broker.request.call_count, 2)
        broker.request.side_effect = None
        broker.request.return_value = {'probe': {'state': 'finished', 'outcome': 'failed', 'detail': 'wrong result'}}
        with patch.object(toy.testutil, 'BROKER', broker):
            with self.assertRaisesRegex(AssertionError, 'wrong result'):
                toy.TestToyCompute().test_lifecycle()

    def test_workload_only_reports_fixed_result_and_username(self):
        path = Path(__file__).resolve().parents[1] / 'toydata/compute/image/probe.py'
        spec = importlib.util.spec_from_file_location('toy_probe', path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with patch.dict(os.environ, {'SCISERVER_USER_NAME': 'test_user_example', 'TOKEN': 'do-not-reflect'}):
            self.assertEqual(module.response(), {'contract': 'toy-compute-v1', 'result': 55,
                                                 'username': 'test_user_example'})
