"""Protect suite selection, negative assertions and cleanup without a live deployment."""
import contextlib
import io
import json
import os
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import broker
import runner
import test_toy_fileservice as toy


class ToyFileserviceChecks(unittest.TestCase):
    def test_overwrite_is_explicit_and_creation_keeps_collision_detection(self):
        case = toy.TestToyFileservice()
        case.users = {'a': {'username': 'test_user_a'}}
        case.request = Mock()
        case.write('a', 'a', 'volume')
        self.assertEqual(case.request.call_args.kwargs['params'], {'quiet': 'false'})
        case.write('a', 'a', 'volume', 'updated', overwrite=True)
        self.assertEqual(case.request.call_args.kwargs['params'], {'quiet': 'true'})
        self.assertEqual(case.request.call_args.kwargs['data'], 'updated')

    def test_traversal_accepts_only_the_specific_containment_error(self):
        reason = 'Attempted to access a path outside of the requested volume'
        for error, expected in (
                (reason, True), ("Error when getting file 'Storage/a/volume/../../b/file'. " + reason, True),
                ('Database unavailable', False), ('Unrelated failure: ' + reason, False),
                ("Error when getting file 'file'. " + reason + ': database failed', False), (None, False)):
            self.assertEqual(toy.traversal_denied(Mock(status_code=500, json=lambda: {'error': error})), expected)
        self.assertFalse(toy.traversal_denied(Mock(status_code=500, json=Mock(side_effect=ValueError))))
        self.assertFalse(toy.traversal_denied(Mock(status_code=200)))

    def test_readiness_and_inventory_use_the_public_fileservice_api(self):
        case = toy.TestToyFileservice()
        case.users = {'a': {'username': 'test_user_a'}}
        case.request = Mock(return_value=Mock(status_code=200, json=lambda: {'rootVolumes': [{
            'name': 'Storage', 'allowedActions': ['create'], 'userVolumes': [{
                'owner': 'test_user_a', 'name': 'volume', 'allowedActions': ['read', 'write']}]}]}))
        case.racm = Mock(side_effect=AssertionError('Internal contents API must not be used'))
        case.test_ready()
        self.assertEqual(case.inventory('a'), [('Storage', 'test_user_a', 'volume')])
        self.assertEqual(case.actions('a', 'a', 'volume'), ['read', 'write'])
        self.assertEqual(case.actions('a', 'a', 'missing'), [])
        case.racm.assert_not_called()
        self.assertTrue(all(call.args == ('a', 'GET', 'volumes') for call in case.request.call_args_list))

    def test_legacy_long_names_fail_with_reset_instructions_before_querying_permissions(self):
        case = toy.TestToyFileservice()
        case.users = {'a': {'username': 'test_user_' + 'a' * 32}}
        case.request = Mock()
        with self.assertRaisesRegex(AssertionError, 'remove toy storage, depopulate'):
            case.test_ready()
        case.request.assert_not_called()

    def test_root_denial_is_a_fixed_broker_probe_not_a_missing_service_token(self):
        case = toy.TestToyFileservice()
        case.users = {'a': {'username': 'test_user_a'}}
        case.volume = Mock()
        fake = Mock()
        fake.request.return_value = {'denied': True, 'httpStatus': 403, 'registrationAbsent': True}
        with patch.object(toy.testutil, 'BROKER', fake), patch.object(toy.testutil, 'fixtureAccount'):
            case.test_volume_creation()
            fake.request.assert_called_once_with('POST', '/toy-root-create-check')
            fake.request.return_value['denied'] = False
            with self.assertRaises(AssertionError):
                case.test_volume_creation()

    def test_only_specific_authorization_errors_count_as_denial(self):
        for code, error, expected in (
                (403, '', True), (500, 'Missing required permissions on volume', True),
                (500, 'Volume does not exist', True), (500, 'Database unavailable', False),
                (500, 'Something mentions permissions', False), (401, '', False), (302, '', False),
                (404, '', False), (200, '', False)):
            self.assertEqual(toy.denied(Mock(status_code=code, json=lambda: {'error': error})), expected)

    def test_suite_is_explicit_and_individual_selection_includes_readiness(self):
        with patch.dict(os.environ, {}, clear=True), contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(runner.main(['--plan', '--suite', 'fileservice']), 0)
        plan = json.loads(output.getvalue())
        self.assertEqual(len(plan['requested']), 9)
        self.assertTrue(all(t['id'].startswith('toy-fileservice.') for t in plan['tests']))
        selected = runner.resolve(runner.load_catalog(), ['toy-fileservice.private-isolation'])
        self.assertEqual([t['id'] for t in selected['tests']],
                         ['toy-fileservice.ready', 'toy-fileservice.private-isolation'])
        with patch.dict(os.environ, {}, clear=True), contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(runner.main(['--plan']), 0)
        self.assertFalse(any(t['id'].startswith('toy-fileservice.') for t in json.loads(output.getvalue())['tests']))

    def test_readiness_failure_blocks_all_mutating_checks(self):
        ids = [t['id'] for t in runner.load_catalog()['tests'] if t['id'].startswith('toy-fileservice.')]
        with contextlib.redirect_stderr(io.StringIO()):
            result = runner.run_plan(runner.resolve(runner.load_catalog(), ids),
                                     executor=lambda test: ('failed', 'fixture not ready'))
        self.assertEqual(result[0]['status'], 'failed')
        self.assertTrue(all(t['status'] == 'blocked' for t in result[1:]))

    def test_volume_cleanup_survives_ambiguous_creation_failure(self):
        volumes = set()
        case = toy.TestToyFileservice('test_owner_crud')

        def setup():
            case.users = {'a': {'username': 'test_user_a'}}
            case.prefix = 'unique_test'
            case.inventory = lambda actor: list(volumes)

            def request(actor, method, path):
                target = ('Storage', 'test_user_a', 'unique_test_a')
                if method == 'PUT':
                    volumes.add(target)
                    raise TimeoutError('response lost after creation')
                if method == 'DELETE':
                    volumes.remove(target)
                    return Mock(status_code=200)
                return Mock(status_code=500, json=lambda: {'error': 'Volume does not exist'})
            case.request = request
        case.setUp = setup
        result = unittest.TestResult()
        case.run(result)
        self.assertEqual(len(result.errors), 1)
        self.assertIn('response lost', result.errors[0][1])
        self.assertFalse(volumes, 'Cleanup must discover and remove an ambiguously created volume')

    def test_denied_write_cannot_pass_if_original_contents_changed(self):
        case = toy.TestToyFileservice()
        case.users = {'owner': {'username': 'owner'}, 'other': {'username': 'other'}}
        case.request = lambda *args, **kwargs: Mock(status_code=403)
        case.write = lambda *args, **kwargs: Mock(status_code=403)
        case.read = Mock(side_effect=AssertionError('contents changed'))
        with self.assertRaisesRegex(AssertionError, 'contents changed'):
            case.no_crud('other', 'owner', 'volume')

    def test_cli_requests_explicit_toy_capability_only_when_selected(self):
        token_file = Mock()
        token_file.read_text.return_value = 'admin-session'
        response = Mock(status_code=201)
        response.json.return_value = {'runId': '12345678-1234-1234-1234-123456789012', 'token': 'capability'}
        with patch.object(broker, 'Path', return_value=token_file), patch('requests.post', return_value=response) as post:
            instance = broker.Broker.connect('http://example.org/test-service', 'token-file', toy=True)
        self.assertTrue(post.call_args.args[0].endswith('/api/broker/toy-runs'))
        self.assertEqual(post.call_args.kwargs['headers'], {'X-Auth-Token': 'admin-session'})
        self.assertEqual(instance.token, 'capability')
