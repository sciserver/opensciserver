"""Black-box toy fileservice checks; only ordinary fixture credentials are used."""
import time
import unittest
import uuid
from urllib.parse import quote, urlsplit

import requests
import testutil


def denied(response):
    """The existing API sometimes wraps a specific authorization error in HTTP 500."""
    if response.status_code == 403:
        return True
    if response.status_code != 500:
        return False
    try:
        error = response.json().get('error', '')
    except (ValueError, AttributeError):
        return False
    return error in ('Missing required permissions on volume', 'Volume does not exist',
                     'Not allowed to delete user volume on behalf of another user.')


class TestToyFileservice(unittest.TestCase):
    def setUp(self):
        self.fixture = testutil.BROKER.request('GET', '/toy-fileservice')
        base = urlsplit(testutil.sciserverBase())
        endpoint = urlsplit(self.fixture['endpoint'])
        self.assertEqual((endpoint.scheme, endpoint.netloc), (base.scheme, base.netloc),
                         'Toy fileservice must be on this deployment')
        self.url = self.fixture['endpoint'].rstrip('/')
        self.users = self.fixture['users']
        self.tokens = {}
        # Redact every fixture password before making any HTTP request.
        testutil.BROKER.secrets.extend(user['password'] for user in self.users.values())
        for label, user in self.users.items():
            response = requests.post(testutil.sciserverBase() + '/login-portal/api/auth', json=user,
                                     timeout=30, allow_redirects=False)
            self.ok(response)
            token = response.text.strip()
            if token.startswith('"'):
                token = response.json()
            self.assertIsInstance(token, str)
            self.assertTrue(token)
            self.tokens[label] = token
            testutil.BROKER.secrets.append(token)
            self.addCleanup(self.logout, token)
        # Select an owner, member and outsider from the declaration, not from real usernames.
        candidates = [g for g in self.fixture['spec']['groups']
                      if g['members'] and set(self.users) - {g['owner'], *g['members']}]
        self.assertTrue(candidates, 'Need a toy group with a member and a non-member')
        group = candidates[0]
        self.owner, self.member = group['owner'], group['members'][0]
        self.outsider = sorted(set(self.users) - {group['owner'], *group['members']})[0]
        self.group = self.fixture['groups'][group['name']]['name']
        self.prefix = 'test_volume_' + uuid.uuid4().hex

    def ok(self, response):
        self.assertIn(response.status_code, (200, 201, 204),
                      f'Operation must succeed (HTTP {response.status_code})')
        return response

    def logout(self, token):
        response = requests.get(testutil.sciserverBase() + '/login-portal/logout',
                                cookies={'portalCookie': token}, timeout=20, allow_redirects=False)
        self.assertEqual(response.status_code, 302, 'Toy session cleanup failed')

    def request(self, actor, method, path, **kwargs):
        return requests.request(method, self.url + '/api/' + path,
                                headers={'X-Auth-Token': self.tokens[actor]},
                                timeout=30, allow_redirects=False, **kwargs)

    def racm(self, actor, method, path, **kwargs):
        return requests.request(method, testutil.sciserverBase() + '/racm/' + path,
                                headers={'X-Auth-Token': self.tokens[actor]},
                                timeout=30, allow_redirects=False, **kwargs)

    def path(self, owner, volume, file=None):
        parts = ['Storage', self.users[owner]['username'], volume]
        if file is not None:
            parts.append(file)
        return '/'.join(quote(part, safe='') for part in parts)

    def inventory(self, actor):
        response = self.racm(actor, 'GET', 'storem/fileservice/' + self.fixture['identifier'])
        if response.status_code == 404:
            return []
        self.ok(response)
        return [(root['name'], v['owner'], v['name'])
                for root in response.json()['rootVolumes'] for v in root.get('userVolumes', [])]

    def volume(self, owner, suffix='private'):
        name = self.prefix + '_' + suffix
        # Register cleanup before creation, including ambiguous transport failures.
        self.addCleanup(self.remove_volume, owner, name)
        self.ok(self.request(owner, 'PUT', 'volume/' + self.path(owner, name)))
        self.assertIn(('Storage', self.users[owner]['username'], name), self.inventory(owner))
        return name

    def remove_volume(self, owner, name):
        target = ('Storage', self.users[owner]['username'], name)
        if target in self.inventory(owner):
            self.ok(self.request(owner, 'DELETE', 'volume/' + self.path(owner, name)))
        self.assertNotIn(target, self.inventory(owner), 'Test volume registration must be removed')
        # Reads of the old path must not succeed after removal.
        response = self.request(owner, 'GET', 'jsontree/' + self.path(owner, name))
        self.assertTrue(denied(response) or response.status_code == 404,
                        f'Deleted volume must be absent (HTTP {response.status_code})')

    def share(self, actor, owner, volume, entity, kind, actions):
        return self.request(actor, 'PATCH', 'share/' + self.path(owner, volume),
                            json=[{'name': entity, 'type': kind, 'allowedActions': actions}])

    def write(self, actor, owner, volume, value='original', file='payload.txt'):
        return self.request(actor, 'PUT', 'file/' + self.path(owner, volume, file), data=value)

    def read(self, actor, owner, volume, value='original', file='payload.txt'):
        response = self.ok(self.request(actor, 'GET', 'file/' + self.path(owner, volume, file)))
        self.assertEqual(response.content, value.encode())

    def assertDenied(self, response):
        self.assertTrue(denied(response), f'Expected a specific authorization denial, got HTTP {response.status_code}')

    def crud(self, actor, owner, volume):
        self.ok(self.write(actor, owner, volume))
        self.read(actor, owner, volume)
        self.ok(self.write(actor, owner, volume, 'updated'))
        self.read(actor, owner, volume, 'updated')
        self.ok(self.request(actor, 'DELETE', 'data/' + self.path(owner, volume, 'payload.txt')))
        tree = self.ok(self.request(owner, 'GET', 'jsontree/' + self.path(owner, volume))).json()
        self.assertNotIn('payload.txt', str(tree), 'Successful file deletion must remove the directory entry')

    def no_crud(self, actor, owner, volume):
        self.assertDenied(self.request(actor, 'GET', 'file/' + self.path(owner, volume, 'payload.txt')))
        self.assertDenied(self.request(actor, 'GET', 'jsontree/' + self.path(owner, volume)))
        self.assertDenied(self.write(actor, owner, volume, 'forbidden', file='forbidden.txt'))
        self.assertDenied(self.write(actor, owner, volume, 'forbidden'))
        self.assertDenied(self.request(actor, 'DELETE', 'data/' + self.path(owner, volume, 'payload.txt')))
        self.read(owner, owner, volume)
        tree = self.ok(self.request(owner, 'GET', 'jsontree/' + self.path(owner, volume))).json()
        self.assertNotIn('forbidden.txt', str(tree), 'Denied creation must leave no file behind')

    def test_volume_creation(self):
        for actor in self.users:
            with self.subTest(user=actor):
                self.volume(actor, actor)
        # A separate broker account has no explicit toy-root create grant.
        info = testutil.fixtureAccount('session')
        label = '__ungranted__'
        self.users[label] = info
        self.tokens[label] = info['token']
        name = self.prefix + '_denied'
        # Register directly through RACM: a denied fileservice request can create lazy
        # default directories before checking permission. This avoids that side effect.
        response = self.racm(label, 'POST', 'storem/fileservice/' + self.fixture['identifier']
                             + '/rootVolume/Storage/userVolumes', json={
                                 'name': name, 'description': self.prefix,
                                 'relativePath': name + '/', 'owner': info['username']})
        if 200 <= response.status_code < 300:
            self.addCleanup(self.remove_registration, label, name)
        self.assertEqual(response.status_code, 403, 'RACM must enforce root create permission')

    def remove_registration(self, actor, name):
        response = self.racm(actor, 'DELETE', 'storem/fileservice/' + self.fixture['identifier']
                              + '/rootVolume/Storage/userVolume/' + self.users[actor]['username'] + '/' + name)
        self.ok(response)
        self.assertNotIn(('Storage', self.users[actor]['username'], name), self.inventory(actor))

    def test_ready(self):
        for actor in self.users:
            response = self.ok(self.racm(actor, 'GET', 'storem/fileservice/' + self.fixture['identifier']
                                         + '/rootVolume/Storage/allowedActions'))
            self.assertIn('create', response.json())

    def test_owner_crud(self):
        for actor in self.users:
            with self.subTest(user=actor):
                self.crud(actor, actor, self.volume(actor, actor))

    def test_private_isolation(self):
        for owner in self.users:
            volume = self.volume(owner, owner)
            self.ok(self.write(owner, owner, volume))
            for actor in self.users:
                if actor != owner:
                    with self.subTest(owner=owner, user=actor):
                        self.no_crud(actor, owner, volume)

    def test_group_sharing(self):
        for owner, member, outsider, group in self.group_cases():
            with self.subTest(group=group):
                volume = self.volume(owner, group)
                self.ok(self.share(owner, owner, volume, group, 'GROUP', ['read', 'write']))
                self.crud(member, owner, volume)
                self.ok(self.write(owner, owner, volume))
                self.no_crud(outsider, owner, volume)
                self.ok(self.share(owner, owner, volume, group, 'GROUP', ['read']))
                self.read_only(member, owner, volume)

    def read_only(self, actor, owner, volume):
        self.read(actor, owner, volume)
        self.ok(self.request(actor, 'GET', 'jsontree/' + self.path(owner, volume)))
        self.assertDenied(self.write(actor, owner, volume, 'forbidden', file='forbidden.txt'))
        self.assertDenied(self.write(actor, owner, volume, 'forbidden'))
        self.assertDenied(self.request(actor, 'DELETE', 'data/' + self.path(owner, volume, 'payload.txt')))
        self.read(owner, owner, volume)
        tree = self.ok(self.request(owner, 'GET', 'jsontree/' + self.path(owner, volume))).json()
        self.assertNotIn('forbidden.txt', str(tree))

    def group_cases(self):
        for group in self.fixture['spec']['groups']:
            outsiders = set(self.users) - {group['owner'], *group['members']}
            if group['members'] and outsiders:
                yield group['owner'], group['members'][0], sorted(outsiders)[0], self.fixture['groups'][group['name']]['name']

    def test_individual_sharing(self):
        users = list(self.users)
        for index, owner in enumerate(users):
            member, outsider = users[(index + 1) % len(users)], users[(index + 2) % len(users)]
            with self.subTest(owner=owner):
                volume = self.volume(owner)
                self.ok(self.share(owner, owner, volume, self.users[member]['username'],
                                   'USER', ['read', 'write']))
                self.crud(member, owner, volume)
                self.ok(self.write(owner, owner, volume))
                self.no_crud(outsider, owner, volume)
                self.ok(self.share(owner, owner, volume, self.users[member]['username'], 'USER', ['read']))
                self.read_only(member, owner, volume)

    def test_revocation(self):
        volume = self.volume(self.owner)
        self.ok(self.write(self.owner, self.owner, volume))
        # Temporary group leaves the declarative dataset's memberships unchanged.
        group_name = 'test_group_' + uuid.uuid4().hex
        self.addCleanup(self.remove_group, group_name)
        # Remove the shared volume before the temporary group; the earlier cleanup is idempotent.
        self.addCleanup(self.remove_volume, self.owner, volume)
        group = self.ok(self.racm(self.owner, 'POST', 'ugm/rest/groups', json={
            'groupName': group_name, 'description': self.prefix,
            'memberUsers': [{'role': 'MEMBER', 'status': 'INVITED',
                             'user': {'username': self.users[self.member]['username']}}]})).json()
        self.ok(self.racm(self.member, 'POST', 'ugm/rest/groups/accept', params={'groupId': group['id']}))
        self.ok(self.share(self.owner, self.owner, volume, group_name, 'GROUP', ['read', 'write']))
        self.read(self.member, self.owner, volume)
        # Independently granted read must survive removal of the group's write permission.
        self.ok(self.share(self.owner, self.owner, volume, self.users[self.member]['username'], 'USER', ['read']))
        group = self.ok(self.racm(self.owner, 'GET', 'ugm/rest/groups/' + str(group['id']))).json()
        for membership in group['memberUsers']:
            if membership['user']['username'] == self.users[self.member]['username']:
                membership['status'] = 'WITHDRAWN'
        self.ok(self.racm(self.owner, 'POST', 'ugm/rest/groups', json=group))
        self.eventually(lambda: self.assertNotIn('write', self.actions(self.member, self.owner, volume)))
        self.assertDenied(self.write(self.member, self.owner, volume, 'forbidden'))
        self.read(self.member, self.owner, volume)
        self.ok(self.share(self.owner, self.owner, volume, self.users[self.member]['username'], 'USER', []))
        self.eventually(lambda: self.assertNotIn('read', self.actions(self.member, self.owner, volume)))
        self.no_crud(self.member, self.owner, volume)

    def actions(self, actor, owner, volume):
        response = self.ok(self.racm(actor, 'GET', 'storem/fileservice/' + self.fixture['identifier']
                                     + '/rootVolume/Storage/userVolume/' + self.users[owner]['username']
                                     + '/' + volume + '/allowedActions'))
        return [row[0] for row in response.json()['rows']]

    def remove_group(self, name):
        groups = self.ok(self.racm(self.owner, 'GET', 'ugm/rest/mygroups')).json()
        # UGM returns GroupInfo entries for this user's memberships.
        for group in groups:
            if group['groupName'] == name:
                self.assertEqual(group['description'], self.prefix, 'Group ownership marker changed')
                detail = self.ok(self.racm(self.owner, 'GET', 'ugm/rest/groups/' + str(group['id']))).json()
                self.assertTrue(any(m['user']['username'] == self.users[self.owner]['username']
                                    and m['role'] == 'OWNER' for m in detail['memberUsers']),
                                'Refusing to remove a group not owned by the test user')
                self.ok(self.racm(self.owner, 'DELETE', 'ugm/rest/groups/' + str(group['id'])))
        groups = self.ok(self.racm(self.owner, 'GET', 'ugm/rest/mygroups')).json()
        self.assertFalse(any(g['groupName'] == name for g in groups), 'Temporary group cleanup failed')

    def eventually(self, check):
        for attempt in range(10):
            try:
                check()
                return
            except AssertionError:
                if attempt == 9:
                    raise
                time.sleep(1)

    def test_grant_isolation(self):
        volume = self.volume(self.owner)
        self.ok(self.write(self.owner, self.owner, volume))
        self.ok(self.share(self.owner, self.owner, volume, self.users[self.member]['username'],
                           'USER', ['read', 'write']))
        response = self.share(self.member, self.owner, volume, self.users[self.outsider]['username'],
                              'USER', ['read', 'write', 'grant'])
        # Confirm the denied grant in RACM too; the fileservice wrapper can return 500.
        self.assertFalse(200 <= response.status_code < 300, 'Recipient must not reshare')
        self.no_crud(self.outsider, self.owner, volume)
        self.assertTrue(response.status_code == 403 or response.status_code == 500
                        and 'share this user volume' in response.json().get('error', ''),
                        'Expected a specific sharing denial')
        self.assertDenied(self.request(self.member, 'DELETE', 'volume/' + self.path(self.owner, volume)))
        self.read(self.owner, self.owner, volume)

    def test_path_isolation(self):
        private = self.volume(self.owner, 'private')
        own = self.volume(self.member, 'own')
        self.ok(self.write(self.owner, self.owner, private, 'private-sentinel'))
        self.ok(self.write(self.member, self.member, own, 'own-sentinel'))
        # Bypass requests' URL normalization so the server receives the traversal attempt.
        victim = self.path(self.owner, private, 'payload.txt').split('/', 1)[1]
        traversal = self.path(self.member, own) + '/%2e%2e/%2e%2e/' + victim
        prepared = requests.Request('GET', self.url, headers={'X-Auth-Token': self.tokens[self.member]}).prepare()
        prepared.url = self.url + '/api/file/' + traversal
        with requests.Session() as session:
            response = session.send(prepared, timeout=30, allow_redirects=False)
        traversal_error = response.json().get('error') if response.status_code == 500 else None
        self.assertTrue(denied(response) or response.status_code == 400 or
                        traversal_error == 'Attempted to access a path outside of the requested volume',
                        f'Traversal must be rejected (HTTP {response.status_code})')
        for copy in (True, False):
            # Private source -> own destination; then own source -> private destination.
            for source_owner, source, destination_owner, destination in (
                    (self.owner, private, self.member, own), (self.member, own, self.owner, private)):
                response = self.request(self.member, 'PUT', 'data/' + self.path(source_owner, source, 'payload.txt'),
                                        params={'doCopy': str(copy).lower(), 'replaceExisting': 'true'}, json={
                                            'destinationRootVolume': 'Storage',
                                            'destinationOwnerName': self.users[destination_owner]['username'],
                                            'destinationUserVolume': destination, 'destinationPath': 'payload.txt'})
                self.assertDenied(response)
                self.read(self.owner, self.owner, private, 'private-sentinel')
                self.read(self.member, self.member, own, 'own-sentinel')
