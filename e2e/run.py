#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
# Copyright (c) 2026 Diridium Technologies Inc.
"""End-to-end check: a released OIE engine filled on Derby, converted with the tool, then started on
PostgreSQL and checked through its API, the way an administrator would do it.

On Derby the engine gets a channel (channel.xml), messages through it, and a user. After the
conversion the same engine must start on PostgreSQL, show the same number of messages and the same
largest message id, read back three messages whole and one message's custom metadata, let the user
log in with the same password, give a new message, event and user ids past the copied ones, and log
no errors.

Usage:
  python3 -B e2e/run.py --tarball oie_unix_4_7_0.tar.gz --jar target/oie-derby-to-postgres.jar \
      --postgres-url jdbc:postgresql://127.0.0.1:5432/postgres --postgres-user postgres \
      --postgres-password test --work <a new folder>

The PostgreSQL database must be empty. Java 17 or later must be on PATH. The engine runs as a local
process on free ports, and is stopped at the end.
"""

import argparse
import http.cookiejar
import json
import os
import re
import signal
import socket
import ssl
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

CHANNEL_ID = '3d2b1f0e-6c1a-4a57-9a0e-5c3e8a1f4b21'
USER = 'e2e-user'
USER_PASSWORD = 'e2e-password-1'
MESSAGES = 12
# Each message's source map: the channel's custom metadata columns SOURCE and TYPE take these values.
SOURCE_MAP = {'mirth_source': 'e2e-source', 'mirth_type': 'e2e-type'}
METADATA = {'SOURCE': 'e2e-source', 'TYPE': 'e2e-type'}

failures = []


def check(ok, what):
    print(('PASS ' if ok else 'FAIL ') + what, flush=True)
    if not ok:
        failures.append(what)


def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def set_properties(path, values):
    """Sets each key = value line in mirth.properties, which must already have the key."""
    with open(path, encoding='utf-8') as f:
        lines = f.read().split('\n')
    for key, value in values.items():
        pattern = re.compile(r'^' + re.escape(key) + r'\s*=')
        matches = [i for i, line in enumerate(lines) if pattern.match(line)]
        if len(matches) != 1:
            sys.exit(f'{path}: expected one {key} line, found {len(matches)}')
        lines[matches[0]] = f'{key} = {value}'
    with open(path, 'w', encoding='utf-8') as f:
        f.write('\n'.join(lines))


class Engine:
    """A released engine in its own folder, run with ./oieserver."""

    def __init__(self, folder):
        self.folder = folder
        self.port = None
        self.process = None
        self.log = None

    def start(self, label):
        self.port = free_port()
        set_properties(os.path.join(self.folder, 'conf', 'mirth.properties'),
                       {'https.port': self.port, 'http.port': free_port()})
        self.log = open(os.path.join(self.folder, f'console-{label}.log'), 'w', encoding='utf-8')
        home = os.path.join(self.folder, 'home')
        os.makedirs(home, exist_ok=True)
        self.process = subprocess.Popen(['./oieserver'], cwd=self.folder, stdout=self.log, stderr=subprocess.STDOUT,
                                        env=dict(os.environ, HOME=home))
        context = ssl._create_unverified_context()
        deadline = time.time() + 300
        while time.time() < deadline:
            if self.process.poll() is not None:
                sys.exit(f'the engine stopped while starting on {label}; see {self.log.name}')
            try:
                request = urllib.request.Request(f'https://127.0.0.1:{self.port}/api/server/version',
                                                 headers={'X-Requested-With': 'OpenAPI'})
                with urllib.request.urlopen(request, context=context, timeout=5) as response:
                    if response.status == 200:
                        print(f'engine up on {label}, port {self.port}', flush=True)
                        return
            except (urllib.error.URLError, ConnectionError, TimeoutError, ssl.SSLError):
                pass
            time.sleep(2)
        sys.exit(f'the engine did not start on {label} in five minutes; see {self.log.name}')

    def stop(self):
        """Stops the engine if it is running, as it still is when it didn't start in time."""
        if self.process is not None and self.process.poll() is None:
            self.process.send_signal(signal.SIGTERM)
            try:
                self.process.wait(timeout=120)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
                # A failed check, not an exit: stop() runs in finally blocks, where an exit would replace
                # the error that got there first.
                check(False, 'the engine stops within two minutes')
        self.process = None
        if self.log is not None and not self.log.closed:
            self.log.close()


class Api:
    """The engine's REST API, logged in. It answers in XML, or in JSON where it has no XML form of the
    answer, as for the true or false that creating a channel returns (406 when only XML is accepted)."""

    def __init__(self, port, username, password):
        self.base = f'https://127.0.0.1:{port}/api'
        jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar),
                                                  urllib.request.HTTPSHandler(context=ssl._create_unverified_context()))
        self.login_status = self.call('POST', '/users/_login', urllib.parse.urlencode(
            {'username': username, 'password': password}).encode(), 'application/x-www-form-urlencoded')

    def call(self, method, path, body=None, content_type='application/xml'):
        headers = {'X-Requested-With': 'OpenAPI', 'Accept': 'application/xml, application/json;q=0.5'}
        if body is not None:
            headers['Content-Type'] = content_type
        request = urllib.request.Request(self.base + path, data=body, method=method, headers=headers)
        with self.opener.open(request, timeout=120) as response:
            return response.read().decode('utf-8')

    def number(self, path):
        text = self.call('GET', path).strip()
        if text.startswith('<'):
            return int(ET.fromstring(text).text)
        value = json.loads(text)
        return int(next(iter(value.values())) if isinstance(value, dict) else value)


def send_path():
    entries = '&'.join('sourceMapEntry=' + urllib.parse.quote(f'{key}={value}') for key, value in SOURCE_MAP.items())
    return f'/channels/{CHANNEL_ID}/messages?{entries}'


def custom_metadata(api, message_id):
    """The source connector's values for the channel's custom metadata columns."""
    message = ET.fromstring(api.call('GET', f'/channels/{CHANNEL_ID}/messages/{message_id}'))
    for connector in message.iter('connectorMessage'):
        if connector.findtext('metaDataId') == '0':
            values = {}
            for entry in connector.iterfind('metaDataMap/entry'):
                key, value = list(entry)
                values[key.text] = value.text
            return {column: values.get(column) for column in METADATA}
    return {}


def message_text(i):
    # Long enough on one message to be stored the way large content is.
    filler = 'x' * 1_000_000 if i == 5 else ''
    return f'e2e message {i} ü ✓ {filler}'


def fill(engine):
    """The Derby phase: a channel, messages, a user. Returns what PostgreSQL must show afterwards."""
    api = Api(engine.port, 'admin', 'admin')
    check('<status>SUCCESS' in api.login_status, 'admin logs in on Derby')
    with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'channel.xml'), 'rb') as f:
        api.call('POST', '/channels', f.read())
    api.call('POST', f'/channels/{CHANNEL_ID}/_deploy?returnErrors=true')
    ids = []
    for i in range(1, MESSAGES + 1):
        ids.append(int(ET.fromstring(api.call('POST', send_path(), message_text(i).encode(),
                                              'text/plain; charset=UTF-8')).text))
    api.call('POST', '/users', f'<user><username>{USER}</username><firstName>E2E</firstName></user>'.encode())
    users = ET.fromstring(api.call('GET', '/users'))
    user_id = next(u.findtext('id') for u in users.iter('user') if u.findtext('username') == USER)
    api.call('PUT', f'/users/{user_id}/password', USER_PASSWORD.encode(), 'text/plain')
    expected = {
        'count': api.number(f'/channels/{CHANNEL_ID}/messages/count'),
        'maxMessageId': api.number(f'/channels/{CHANNEL_ID}/messages/maxMessageId'),
        'maxEventId': api.number('/events/maxEventId'),
        'maxUserId': max(int(u.findtext('id')) for u in ET.fromstring(api.call('GET', '/users')).iter('user')),
        'ids': ids,
    }
    check(expected['count'] == MESSAGES, f'Derby holds the {MESSAGES} messages sent ({expected["count"]})')
    metadata = custom_metadata(api, ids[0])
    check(metadata == METADATA, f'message 1 has its custom metadata on Derby ({metadata})')
    return expected


def verify(engine, expected):
    """The PostgreSQL phase."""
    api = Api(engine.port, 'admin', 'admin')
    check('<status>SUCCESS' in api.login_status, 'admin logs in on PostgreSQL')
    user = Api(engine.port, USER, USER_PASSWORD)
    check('<status>SUCCESS' in user.login_status, f'{USER} logs in with its Derby password')
    count = api.number(f'/channels/{CHANNEL_ID}/messages/count')
    check(count == expected['count'], f'the channel shows {expected["count"]} messages ({count})')
    max_id = api.number(f'/channels/{CHANNEL_ID}/messages/maxMessageId')
    check(max_id == expected['maxMessageId'], f'the largest message id is {expected["maxMessageId"]} ({max_id})')
    for i in (1, 5, MESSAGES):
        message = api.call('GET', f'/channels/{CHANNEL_ID}/messages/{expected["ids"][i - 1]}?includeContent=true')
        raws = [c.findtext('content') for c in ET.fromstring(message).iter('raw')]
        check(message_text(i) in raws, f'message {i} reads back whole ({len(message_text(i))} characters)')
    # The engine compares the metadata columns with the channel when it deploys, and drops and adds
    # back a column whose name or type differs, which would empty it.
    metadata = custom_metadata(api, expected['ids'][0])
    check(metadata == METADATA, f'message 1 keeps its custom metadata ({metadata})')
    new_id = int(ET.fromstring(api.call('POST', send_path(), b'after the conversion',
                                        'text/plain; charset=UTF-8')).text)
    check(new_id == expected['maxMessageId'] + 1, f'a new message gets id {expected["maxMessageId"] + 1} ({new_id})')
    max_event = api.number('/events/maxEventId')
    check(max_event > expected['maxEventId'], f'new events get ids past {expected["maxEventId"]} ({max_event})')
    api.call('POST', '/users', b'<user><username>after</username></user>')
    max_user = max(int(u.findtext('id')) for u in ET.fromstring(api.call('GET', '/users')).iter('user'))
    check(max_user > expected['maxUserId'], f'a new user gets an id past {expected["maxUserId"]} ({max_user})')
    # The console log of this start, which a rolling mirth.log can't take lines away from.
    engine.log.flush()
    with open(engine.log.name, encoding='utf-8', errors='replace') as f:
        errors = [line.rstrip() for line in f if line.startswith('ERROR') or 'Exception in thread' in line]
    check(not errors, f'no errors logged on PostgreSQL ({len(errors)})')
    for line in errors[:10]:
        print('  ' + line[:300])


def main():
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    for name in ('--tarball', '--jar', '--postgres-url', '--postgres-user', '--postgres-password', '--work'):
        parser.add_argument(name, required=True)
    args = parser.parse_args()

    os.makedirs(args.work)
    with tarfile.open(args.tarball) as tar:
        tar.extractall(args.work, filter='data')
    folder = os.path.join(args.work, 'oie')
    properties = os.path.join(folder, 'conf', 'mirth.properties')
    # A test engine: no password rules, and admin's first password admin, which releases before
    # 4.7.0 use without the setting.
    with open(properties, encoding='utf-8') as f:
        keys = re.findall(r'^([a-z.]+)\s*=', f.read(), re.M)
    settings = {key: 0 for key in keys if key.startswith('password.')}
    if 'server.initialadminpassword' in keys:
        settings['server.initialadminpassword'] = 'admin'
    set_properties(properties, settings)

    engine = Engine(folder)
    try:
        engine.start('Derby')
        expected = fill(engine)
    finally:
        engine.stop()

    conversion = subprocess.run(['java', '-Xmx2g', '-jar', os.path.abspath(args.jar), '--from', 'appdata/mirthdb',
                                 '--to', args.postgres_url, '--to-user', args.postgres_user,
                                 '--to-password', args.postgres_password], cwd=folder, stdin=subprocess.DEVNULL,
                                capture_output=True, text=True)
    print(conversion.stdout + conversion.stderr, flush=True)
    check(conversion.returncode == 0, f'the tool converts the database (exit {conversion.returncode})')
    if conversion.returncode != 0:
        sys.exit(1)

    set_properties(properties, {'database': 'postgres', 'database.url': args.postgres_url,
                                'database.username': args.postgres_user, 'database.password': args.postgres_password})
    try:
        engine.start('PostgreSQL')
        verify(engine, expected)
    finally:
        engine.stop()

    print(f'{len(failures)} failed' if failures else 'all checks passed', flush=True)
    sys.exit(1 if failures else 0)


if __name__ == '__main__':
    main()
