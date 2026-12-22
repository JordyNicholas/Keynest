"""Exercise only the disposable local Compose API; never print secret payloads."""

from disposable_accounts import seed, PASSWORD as FIXTURE_PASSWORD

import argparse
import base64
import hashlib
import json
import os
import re
import secrets
import subprocess
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


BASE = 'http://127.0.0.1:8080'
API = '/api/v1'


class SmokeFailure(Exception):
  pass


class NoRedirect(HTTPRedirectHandler):
  def redirect_request(self, req, fp, code, msg, headers, newurl):
    return None


# Keep test bearers on the loopback API even if proxy environment variables exist.
opener = build_opener(ProxyHandler({}), NoRedirect())


def check(condition, step):
  if not condition:
    raise SmokeFailure(step)


def check_security_headers(headers):
  expected = {
    'X-Content-Type-Options': 'nosniff',
    'Referrer-Policy': 'no-referrer',
    'X-Frame-Options': 'DENY',
    'Content-Security-Policy': "default-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'",
  }
  for name, value in expected.items():
    check(headers.get_all(name) == [value], 'API response security header missing or changed: ' + name)


def request(method, path, body=None, token=None, binary=False):
  headers = {'Content-Type': 'application/json'}
  if token:
    headers['Authorization'] = 'Bearer ' + token
  data = None if body is None else json.dumps(body).encode('utf-8')
  req = Request(BASE + path, data=data, headers=headers, method=method)
  try:
    with opener.open(req, timeout=5) as response:
      check_security_headers(response.headers)
      return response.status, response.headers, response.read() if binary else json.load(response)
  except HTTPError as error:
    # Error payloads can contain user data; callers need only the status.
    status = error.code
    response_headers = error.headers
    error.close()
    check_security_headers(response_headers)
    return status, response_headers, None


def expect(method, path, body=None, token=None, status=200):
  actual, headers, result = request(method, path, body, token)
  check(actual == status, method + ' ' + path.split('?')[0] + ' returned unexpected HTTP status')
  return headers, result


def wait_until_ready():
  deadline = time.monotonic() + 120
  while time.monotonic() < deadline:
    try:
      status, _, body = request('GET', '/actuator/health/readiness')
      if status == 200 and body == {'status': 'UP'}:
        return
    except (URLError, TimeoutError, OSError):
      pass
    time.sleep(1)
  raise SmokeFailure('readiness did not become UP within 120 seconds')


def check_cors(allowed_origin):
  url = BASE + API + '/vault/items'
  for origin in (allowed_origin, 'https://unlisted.example.invalid'):
    preflight = Request(url, method='OPTIONS', headers={
      'Origin': origin,
      'Access-Control-Request-Method': 'POST',
      'Access-Control-Request-Headers': 'authorization, content-type',
    })
    try:
      with opener.open(preflight, timeout=5) as response:
        check_security_headers(response.headers)
        check(origin == allowed_origin and 200 <= response.status < 300, 'unlisted CORS origin accepted')
        check(response.headers.get('Access-Control-Allow-Origin') == origin, 'CORS origin must match exactly')
        methods = response.headers.get('Access-Control-Allow-Methods', '').replace(' ', '').split(',')
        check('POST' in methods, 'CORS must allow POST')
        headers = response.headers.get('Access-Control-Allow-Headers', '').lower().replace(' ', '').split(',')
        check({'authorization', 'content-type'} <= set(headers), 'CORS must allow bearer and JSON headers')
    except HTTPError as error:
      with error:
        check_security_headers(error.headers)
        check(origin != allowed_origin and error.code == 403, 'unexpected CORS preflight rejection')
        check('Access-Control-Allow-Origin' not in error.headers, 'unlisted origin must receive no CORS grant')


SETUP_TOKEN = re.compile(r'KEYNEST SETUP TOKEN: ([A-Za-z0-9_-]{43}) ')


def setup_token(compose_file):
  """Reads the one-time setup token from the API log (ADR-0023); it is never printed."""
  deadline = time.monotonic() + 30
  while time.monotonic() < deadline:
    try:
      logs = subprocess.run(['docker', 'compose', '-f', compose_file, 'logs', '--no-color', 'manager-api'],
        check=True, capture_output=True, text=True, timeout=30).stdout
    except (OSError, subprocess.SubprocessError):
      raise SmokeFailure('could not read the API log') from None
    found = SETUP_TOKEN.findall(logs)
    if found:
      check(len(set(found)) == 1, 'a fresh installation must announce exactly one setup token')
      return found[0]
    time.sleep(1)
  raise SmokeFailure('setup token was not announced in the API log')


def first_owner_journey(compose_file, started):
  """M1 exit evidence (#399): first owner and first Vault item without editing the database."""
  _, status = expect('GET', API + '/auth/bootstrap')
  check(status == {'open': True}, 'a fresh installation must be open for first-owner setup')
  token = setup_token(compose_file)
  email = 'owner-' + secrets.token_hex(12) + '@example.invalid'
  password = 'Owner setup ' + secrets.token_urlsafe(24)
  wrong = token[:-1] + ('A' if token[-1] != 'A' else 'B')
  # Error bodies are never read (see request()); the fixed statuses and the status endpoint carry the outcome.
  expect('POST', API + '/auth/bootstrap', {'token': wrong, 'email': email, 'password': password}, status=403)
  headers, created = expect('POST', API + '/auth/bootstrap', {'token': token, 'email': email, 'password': password},
    status=201)
  check(created == {'code': 'BOOTSTRAP_OWNER_CREATED'}, 'setup must create the first owner')
  check(headers.get('Cache-Control') == 'no-store', 'setup must be no-store')
  expect('POST', API + '/auth/bootstrap', {'token': token, 'email': email, 'password': password}, status=410)
  _, closed = expect('GET', API + '/auth/bootstrap')
  check(closed == {'open': False}, 'setup status must report closed')
  _, session = expect('POST', API + '/auth/login', {'email': email, 'password': password})
  owner = session['token']
  _, me = expect('POST', API + '/auth/me', token=owner)
  check(me.get('emailVerified') is False, 'the first owner starts with an unverified email')
  _, item = expect('POST', API + '/vault/items', {'label': 'First owner item', 'generate': True}, owner)
  _, items = expect('GET', API + '/vault/items', token=owner)
  check(any(entry.get('id') == item['id'] for entry in items), 'the first Vault item must be listed')
  elapsed = time.monotonic() - started
  print('PASS: first owner created through the logged setup token and first Vault item stored on PostgreSQL '
    '%.1f s after the smoke started (stack already built and up), without editing the database' % elapsed)


def run(cors_origin, compose_file):
  started = time.monotonic()
  wait_until_ready()
  first_owner_journey(compose_file, started)
  if cors_origin:
    check_cors(cors_origin)
    print('PASS: configured CORS origin accepted and unlisted origin rejected')
  _, live = expect('GET', '/actuator/health/liveness')
  check(live == {'status': 'UP'}, 'liveness must expose only UP status')
  expect('GET', '/actuator/env', status=404)
  expect('POST', API + '/tools/seal', {'plaintext': 'demo'}, status=403)

  email = 'compose-' + secrets.token_hex(12) + '@example.invalid'
  password = FIXTURE_PASSWORD
  headers, _ = expect('POST', API + '/auth/register', {'email': email, 'password': password}, status=410)
  check(headers.get('Cache-Control') == 'no-store', 'retired registration must be no-store')
  seed(email, compose_file)
  _, registered = expect('POST', API + '/auth/login', {'email': email, 'password': password})
  token = registered['token']
  headers, logged_in = expect('POST', API + '/auth/login', {'email': email, 'password': password})
  check(headers.get('Cache-Control') == 'no-store', 'login must be no-store')
  login_token = logged_in['token']
  _, me = expect('POST', API + '/auth/me', token=login_token)
  check(me['userId'] == registered['userId'], 'login must authenticate the existing fixture account')
  check(me.get('emailVerified') is False, 'legacy fixture must not be labelled verified')

  # Both failures exercise native password work; never inspect or print bodies.
  wrong_candidate = secrets.token_urlsafe(32)
  expect('POST', API + '/auth/login', {'email': email, 'password': wrong_candidate}, status=401)
  expect('POST', API + '/auth/login', {
    'email': 'missing-' + secrets.token_hex(12) + '@example.invalid', 'password': wrong_candidate,
  }, status=401)
  print('PASS: known-wrong and unknown-account logins both return generic 401')

  _, item = expect('POST', API + '/vault/items', {'label': 'Compose smoke item', 'generate': True}, token)
  item_path = API + '/vault/items/' + item['id']
  _, items = expect('GET', API + '/vault/items', token=token)
  check(len(items) == 1 and items[0]['id'] == item['id'], 'created item must appear in owner list')
  check('password' not in items[0] and 'envelopeBytes' not in items[0], 'list must omit secret fields')

  headers, overview = expect('GET', API + '/vault/overview', token=token)
  check(headers.get('Cache-Control') == 'no-store', 'overview must be no-store')
  check(overview['counts']['total'] == 1 and overview['counts']['unset'] == 1, 'overview must count owner metadata')
  check(overview['nextExpiry'] is None and len(overview['recent']) == 1, 'overview must keep missing expiry explicit')
  headers, page = expect('POST', API + '/vault/items/search', {'query': 'COMPOSE', 'field': 'label', 'sort': 'expiry'}, token)
  check(headers.get('Cache-Control') == 'no-store', 'search must be no-store')
  check(page['totalMatches'] == 1 and page['items'][0]['id'] == item['id'], 'bounded search must return owner metadata')
  check('password' not in page['items'][0] and 'envelopeBytes' not in page['items'][0], 'search must omit secret fields')
  _, literal = expect('POST', API + '/vault/items/search', {'query': '%', 'field': 'label'}, token)
  check(literal['totalMatches'] == 0, 'search wildcards must be literal')
  expect('POST', API + '/vault/items/search', {'size': 51}, token, status=400)
  expect('GET', API + '/vault/overview', status=401)
  expect('POST', API + '/vault/items/search', {}, status=401)

  headers, revealed = expect('POST', item_path + '/reveal', token=token)
  check('no-store' in headers.get('Cache-Control', '').lower(), 'reveal must be no-store')
  check(headers.get('Pragma') == 'no-cache' and headers.get('Expires') == '0', 'reveal cache compatibility headers')
  check(isinstance(revealed['password'], str) and len(revealed['password']) > 0, 'generated secret must be readable')
  expect('GET', item_path + '/reveal', token=token, status=405)

  selection = {'destination': 'keynest', 'scope': 'selected', 'itemIds': [item['id']]}
  export_headers, preview = expect('POST', API + '/vault/exports/preview', selection, token)
  check(export_headers.get('Cache-Control') == 'no-store' and preview['itemCount'] == 1, 'export preview scope/cache boundary')
  export_request = dict(selection, snapshot=preview['snapshot'], accountPassword=password,
    backupPassphrase=secrets.token_urlsafe(32))
  export_status, export_headers, protected = request('POST', API + '/vault/exports/download', export_request, token, binary=True)
  check(export_status == 200 and protected[:10] == b'KEYNESTB\x01\x01', 'encrypted export container framing')
  check(export_headers.get('Cache-Control') == 'no-store', 'encrypted export must be no-store')
  check(revealed['password'].encode('utf-8') not in protected, 'export must not expose plaintext')
  check(int.from_bytes(protected[26:30], 'big') == len(protected) - 30, 'export container length must match')

  other_password = FIXTURE_PASSWORD
  other_email = 'compose-' + secrets.token_hex(12) + '@example.invalid'
  seed(other_email, compose_file)
  _, other = expect('POST', API + '/auth/login', {'email': other_email, 'password': other_password})
  _, other_items = expect('GET', API + '/vault/items', token=other['token'])
  check(other_items == [], 'other user must have an empty vault')
  _, other_overview = expect('GET', API + '/vault/overview', token=other['token'])
  check(other_overview['counts']['total'] == 0, 'overview must isolate owners')
  _, other_page = expect('POST', API + '/vault/items/search', {'itemId': item['id']}, other['token'])
  check(other_page['totalMatches'] == 0 and other_page['items'] == [], 'selected-item search must isolate owners')
  expect('POST', API + '/vault/exports/preview', selection, other['token'], status=404)
  expect('GET', item_path, token=other['token'], status=404)
  expect('POST', item_path + '/reveal', token=other['token'], status=404)
  expect('PUT', item_path, {'label': 'Unauthorized edit'}, other['token'], status=404)
  expect('DELETE', item_path, token=other['token'], status=404)

  restore_request = {'file': base64.b64encode(protected).decode('ascii'),
    'backupPassphrase': export_request['backupPassphrase']}
  headers, restore_preview = expect('POST', API + '/vault/restores/preview', restore_request, other['token'])
  check(headers.get('Cache-Control') == 'no-store' and restore_preview['itemCount'] == 1,
    'restore preview scope/cache boundary')
  _, before_restore = expect('GET', API + '/vault/items', token=other['token'])
  check(before_restore == [], 'restore preview must not write')
  restore_request.update(accountPassword=other_password, planId=restore_preview['planId'])
  headers, restored = expect('POST', API + '/vault/restores/apply', restore_request, other['token'])
  check(headers.get('Cache-Control') == 'no-store' and restored['restoredCount'] == 1,
    'restore apply count/cache boundary')
  expect('POST', API + '/vault/restores/apply', restore_request, other['token'], status=409)
  repeat_body = {'file': restore_request['file'], 'backupPassphrase': restore_request['backupPassphrase']}
  _, repeated = expect('POST', API + '/vault/restores/preview', repeat_body, other['token'])
  check(repeated['newItemCount'] == 0 and repeated['skippedCount'] == 1, 'repeat preview must identify identical entries')
  repeat_body.update(accountPassword=other_password, planId=repeated['planId'])
  _, skipped = expect('POST', API + '/vault/restores/apply', repeat_body, other['token'])
  check(skipped['restoredCount'] == 0 and skipped['skippedCount'] == 1, 'repeat restore must not create duplicates')
  _, restored_items = expect('GET', API + '/vault/items', token=other['token'])
  check(len(restored_items) == 1 and restored_items[0]['id'] != item['id'], 'restore must create one fresh owner identity')
  restored_path = API + '/vault/items/' + restored_items[0]['id']
  _, restored_secret = expect('POST', restored_path + '/reveal', token=other['token'])
  check(restored_secret['password'] == revealed['password'], 'restore must preserve the password')
  expect('PUT', restored_path, {'password': 'aB2#mangoC3$deF4%'}, other['token'])
  selected_review = {'file': restore_request['file'], 'backupPassphrase': restore_request['backupPassphrase'],
    'decisions': [{'sourceIndex': 0, 'action': 'update', 'targetId': restored_items[0]['id']}]}
  _, selected = expect('POST', API + '/vault/restores/preview', selected_review, other['token'])
  check(selected['newItemCount'] == 0 and selected['updatedItemCount'] == 1, 'review must bind the selected replacement')
  replacement = {'file': restore_request['file'], 'backupPassphrase': restore_request['backupPassphrase'],
    'accountPassword': other_password, 'planId': selected['planId']}
  expect('POST', API + '/vault/restores/apply', replacement, other['token'], status=400)
  _, selected = expect('POST', API + '/vault/restores/preview', selected_review, other['token'])
  replacement.update(planId=selected['planId'], confirmUpdates=True)
  _, replaced = expect('POST', API + '/vault/restores/apply', replacement, other['token'])
  check(replaced['restoredCount'] == 0 and replaced['updatedCount'] == 1, 'confirmed restore must update without adding an identity')
  _, replaced_secret = expect('POST', restored_path + '/reveal', token=other['token'])
  check(replaced_secret['password'] == revealed['password'], 'confirmed replacement must restore the exact reviewed password')
  _, after_replace = expect('GET', API + '/vault/items', token=other['token'])
  check(len(after_replace) == 1 and after_replace[0]['id'] == restored_items[0]['id'], 'replacement must preserve the existing identity')
  expect('POST', restored_path + '/reveal', token=token, status=404)
  expect('DELETE', restored_path, token=other['token'])

  _, updated = expect('PUT', item_path, {'label': 'Updated smoke item'}, token)
  check(updated['label'] == 'Updated smoke item', 'owner must be able to update metadata')
  expect('POST', API + '/vault/exports/download', export_request, token, status=409)
  _, again = expect('POST', item_path + '/reveal', token=token)
  check(again['password'] == revealed['password'], 'metadata update must preserve the secret')
  expect('DELETE', item_path, token=token)
  _, remaining = expect('GET', API + '/vault/items', token=token)
  check(remaining == [], 'owner vault must be empty after deletion')

  expect('POST', API + '/auth/logout', token=login_token)
  expect('POST', API + '/auth/me', token=login_token, status=401)
  expect('POST', API + '/auth/logout', token=token)
  expect('POST', API + '/auth/logout', token=other['token'])
  print('PASS: packaged API health, auth, vault CRUD, bounded metadata queries, encrypted export/restore, identical-entry skips, confirmed replacements, replay refusal, no-store and tenant isolation')


def keyring_restart(compose_file):
  """ADR-0026: an item sealed under a per-user data key still opens after the API restarts with its keyring volume."""
  wait_until_ready()
  email = 'compose-' + secrets.token_hex(12) + '@example.invalid'
  seed(email, compose_file)
  _, signed_in = expect('POST', API + '/auth/login', {'email': email, 'password': FIXTURE_PASSWORD})
  _, item = expect('POST', API + '/vault/items', {'label': 'Keyring restart item', 'generate': True}, signed_in['token'])
  item_path = API + '/vault/items/' + item['id']
  _, before = expect('POST', item_path + '/reveal', token=signed_in['token'])
  restarted = subprocess.run(['docker', 'compose', '-f', compose_file, 'restart', 'manager-api'],
    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False, timeout=120)
  check(restarted.returncode == 0, 'API container must restart')
  wait_until_ready()
  _, again = expect('POST', API + '/auth/login', {'email': email, 'password': FIXTURE_PASSWORD})
  _, after = expect('POST', item_path + '/reveal', token=again['token'])
  check(after['password'] == before['password'], 'item must open with the same secret after a restart')
  expect('DELETE', item_path, token=again['token'])
  expect('POST', API + '/auth/logout', token=again['token'])
  print('PASS: an item sealed with a per-user data key opens after an API restart with the keyring volume')


def digest(password):
  return hashlib.sha256(password.encode('utf-8')).hexdigest()


def seal_rollout(phase, state_path, compose_file):
  """ADR-0024 (#449): items saved by the v1 writer still open after the v2 writer, the migration and raised floors.

  The state file holds only the synthetic account address, item IDs and SHA-256 digests of the generated passwords.
  """
  wait_until_ready()
  if phase == 'v2-writer':
    email = 'compose-' + secrets.token_hex(12) + '@example.invalid'
    seed(email, compose_file)
    _, signed_in = expect('POST', API + '/auth/login', {'email': email, 'password': FIXTURE_PASSWORD})
    _, item = expect('POST', API + '/vault/items', {'label': 'Seal v2 writer item', 'generate': True}, signed_in['token'])
    _, secret = expect('POST', API + '/vault/items/' + item['id'] + '/reveal', token=signed_in['token'])
    # Item AAD v2 and v3 report a generation (ADR-0025 §3, ADR-0035 §3); a new item is sealed for generation 1.
    check(secret.get('generation') == 1, 'the v2 writer must seal a new item at an authenticated generation 1')
    expect('DELETE', API + '/vault/items/' + item['id'], token=signed_in['token'])
    expect('POST', API + '/auth/logout', token=signed_in['token'])
    print('PASS: the v2 writer seals new items on Seal v2 with an authenticated generation')
    return
  if phase == 'before':
    email = 'compose-' + secrets.token_hex(12) + '@example.invalid'
    seed(email, compose_file)
    _, signed_in = expect('POST', API + '/auth/login', {'email': email, 'password': FIXTURE_PASSWORD})
    saved = []
    for label in ('Seal rollout item 1', 'Seal rollout item 2'):
      _, item = expect('POST', API + '/vault/items', {'label': label, 'generate': True}, signed_in['token'])
      _, secret = expect('POST', API + '/vault/items/' + item['id'] + '/reveal', token=signed_in['token'])
      # Run with the plain metadata mode, as an earlier release wrote: item AAD v1, which reports no generation.
      check(secret.get('generation') is None, 'a v1 write on item AAD v1 must not report an authenticated generation')
      saved.append({'id': item['id'], 'sha256': digest(secret['password'])})
    with open(os.open(state_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), 'w', encoding='utf-8') as state:
      json.dump({'email': email, 'items': saved}, state)
    expect('POST', API + '/auth/logout', token=signed_in['token'])
    print('PASS: two items saved by the v1 writer open')
    return
  with open(state_path, encoding='utf-8') as state:
    saved = json.load(state)
  _, signed_in = expect('POST', API + '/auth/login', {'email': saved['email'], 'password': FIXTURE_PASSWORD})
  token = signed_in['token']
  for item in saved['items']:
    _, secret = expect('POST', API + '/vault/items/' + item['id'] + '/reveal', token=token)
    check(digest(secret['password']) == item['sha256'], 'a migrated item must open with the same secret')
    # The migrations rewrite the item under item AAD v3 (ADR-0035 §6), which reports the generation; each rewrite is
    # a new one, so it is past the first.
    check((secret.get('generation') or 0) >= 2, 'a migrated item must report an authenticated later generation')
  _, fresh = expect('POST', API + '/vault/items', {'label': 'Seal rollout new item', 'generate': True}, token)
  _, secret = expect('POST', API + '/vault/items/' + fresh['id'] + '/reveal', token=token)
  check(secret.get('generation') == 1, 'a new item must be sealed at an authenticated generation 1')
  expect('DELETE', API + '/vault/items/' + fresh['id'], token=token)
  expect('POST', API + '/auth/logout', token=token)
  print('PASS: items saved by the v1 writer open on Seal v2 with item AAD v3, and new items are written as v2')


if __name__ == '__main__':
  parser = argparse.ArgumentParser(description=__doc__)
  parser.add_argument('--disposable', action='store_true', required=True,
    help='confirm localhost:8080 belongs to a fresh disposable Compose project')
  parser.add_argument('--cors-origin', help='expected browser origin for a hosted Compose preflight')
  parser.add_argument('--compose-file', choices=('deploy/docker-compose.yml', 'deploy/docker-compose.hosted.yml'), default='deploy/docker-compose.yml')
  parser.add_argument('--keyring-restart', action='store_true',
    help='only check that an item still opens after the API container restarts (ADR-0026)')
  parser.add_argument('--seal-rollout', choices=('v2-writer', 'before', 'after'),
    help='only check that the v2 writer is on (v2-writer), save items with the v1 writer (before), or check them after'
    ' the Seal v2 migration (after)')
  parser.add_argument('--state', help='state file for --seal-rollout')
  args = parser.parse_args()
  if args.seal_rollout in ('before', 'after') and not args.state:
    parser.error('--seal-rollout before and after need --state')
  if args.state and args.seal_rollout not in ('before', 'after'):
    parser.error('--state is only for --seal-rollout before and after')
  try:
    if args.seal_rollout:
      seal_rollout(args.seal_rollout, args.state, args.compose_file)
    elif args.keyring_restart:
      keyring_restart(args.compose_file)
    else:
      run(args.cors_origin, args.compose_file)
  except SmokeFailure as error:
    print('FAIL: ' + str(error), file=sys.stderr)
    sys.exit(1)
  except Exception:
    # No traceback or request/response bodies in CI/support output.
    print('FAIL: unexpected smoke-test response or connection error (payload suppressed)', file=sys.stderr)
    sys.exit(1)
