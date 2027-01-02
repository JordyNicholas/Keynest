import contextlib
import csv
import importlib.util
import io
import json
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

spec = importlib.util.spec_from_file_location('success_test',
  Path(__file__).resolve().parents[1] / 'policy_help_success_test.py')
success_test = importlib.util.module_from_spec(spec)
spec.loader.exec_module(success_test)

KEY = 'synthetic-provider-key-1234'
PASSWORD = 'SyntheticMaster!42'
ERRORS = json.loads(success_test.ERRORS.read_text(encoding='utf-8'))['errors']
TEXTS = json.loads(success_test.TEXTS.read_text(encoding='utf-8'))['texts']


class FakeKeynest(BaseHTTPRequestHandler):
  """A Keynest API that answers the expected rules for every text but text 2, which it says it couldn't read."""
  seen = []
  # What the error route answers instead of the expected rules, by the error's number.
  wrong = {}
  reads_errors = True

  def log_message(self, *args):
    pass

  def reply(self, status, body):
    raw = json.dumps(body).encode()
    self.send_response(status)
    self.send_header('Content-Type', 'application/json')
    self.send_header('Content-Length', str(len(raw)))
    self.end_headers()
    self.wfile.write(raw)

  def do_GET(self):
    FakeKeynest.seen.append(('GET', self.path, dict(self.headers), None))
    self.reply(200, {'mode': 'default', 'aiRulesError': FakeKeynest.reads_errors, 'aiProviders': [
      {'id': 'gemini', 'name': 'Google Gemini', 'model': 'gemini-test'}, {'id': 'openai', 'name': 'OpenAI'},
      {'id': 'custom-home', 'name': 'Home', 'model': 'small', 'needsKey': False}]})

  def do_POST(self):
    body = json.loads(self.rfile.read(int(self.headers['Content-Length'])) or b'{}')
    FakeKeynest.seen.append(('POST', self.path, dict(self.headers), body))
    if self.path == '/api/v1/auth/login':
      self.reply(200, {'token': 'synthetic-bearer'} if body.get('password') == PASSWORD else {})
      if body.get('password') != PASSWORD:
        return
    elif self.path == '/api/v1/auth/logout':
      self.reply(204, {})
    elif self.path == '/api/v1/ai/rules/read-error':
      error = next(e for e in ERRORS if e['text'] == body['text'])
      rules = FakeKeynest.wrong.get(error['n'], error['expected'])
      self.reply(200, {'found': False, 'reason': 'NO_RULES'} if rules is None
        else {'found': False, 'reason': 'UNREADABLE'} if rules == 'UNREADABLE'
        else {'found': True, 'rules': rules, 'stated': {}})
    elif self.path == '/api/v1/ai/rules/suggest':
      text = next(t for t in TEXTS if t['text'] == body['text'])
      if text['n'] == 2:
        self.reply(200, {'found': False, 'reason': 'UNREADABLE'})
      elif text.get('also'):
        self.reply(200, {'found': True, 'rules': text['also'][-1], 'converted': {}})
      elif text['expected'] is None:
        self.reply(200, {'found': False, 'reason': 'NO_RULES'})
      else:
        self.reply(200, {'found': True, 'rules': text['expected'], 'converted': {}})


class SuccessTestScriptTest(unittest.TestCase):
  def setUp(self):
    FakeKeynest.seen = []
    FakeKeynest.wrong = {}
    FakeKeynest.reads_errors = True
    self.server = ThreadingHTTPServer(('127.0.0.1', 0), FakeKeynest)
    threading.Thread(target=self.server.serve_forever, daemon=True).start()
    self.api = f'http://127.0.0.1:{self.server.server_address[1]}/api/v1'
    self.folder = tempfile.TemporaryDirectory()

  def tearDown(self):
    self.server.shutdown()
    self.server.server_close()
    self.folder.cleanup()

  def run_script(self, *args, secrets=(PASSWORD, KEY)):
    secrets = list(secrets)
    out, err = io.StringIO(), io.StringIO()
    results = Path(self.folder.name) / 'results.csv'
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
      code = success_test.main(['--api', self.api, '--results', str(results), *args],
        ask=lambda prompt: 'owner@example.test', ask_secret=lambda prompt: secrets.pop(0), sleep=lambda s: None)
    return code, out.getvalue() + err.getvalue(), results

  def test_asks_for_no_key_and_sends_none_to_a_server_that_needs_none(self):
    code, output, _ = self.run_script('--provider', 'custom-home', '--only', '1', secrets=(PASSWORD,))
    self.assertEqual(code, 0, output)
    suggests = [s for s in FakeKeynest.seen if s[1] == '/api/v1/ai/rules/suggest']
    self.assertEqual(len(suggests), 1)
    self.assertNotIn('x-keynest-ai-key', {name.lower() for name in suggests[0][2]})

  def test_runs_all_twenty_through_the_server_and_counts_matches(self):
    code, output, results = self.run_script()
    self.assertEqual(code, 0)
    self.assertIn('19 of 20 match', output)
    self.assertIn('met for accuracy', output)
    suggests = [s for s in FakeKeynest.seen if s[1] == '/api/v1/ai/rules/suggest']
    self.assertEqual(len(suggests), 20)
    self.assertTrue(all(s[3] == {'providerId': 'gemini', 'text': t['text']} for s, t in zip(suggests, TEXTS)))
    self.assertTrue(all(s[2]['X-Keynest-Ai-Key'] == KEY and s[2]['Authorization'] == 'Bearer synthetic-bearer'
      for s in suggests))
    self.assertEqual(FakeKeynest.seen[-1][1], '/api/v1/auth/logout')
    rows = list(csv.DictReader(results.open(encoding='utf-8-sig')))
    self.assertEqual(len(rows), 20)
    self.assertEqual(rows[1]['outcome'], 'UNREADABLE')
    self.assertEqual(rows[12]['outcome'], 'NO_RULES')
    self.assertEqual(rows[12]['match'], 'True')
    self.assertEqual(rows[15]['match'], 'True', 'another reading fixed before the run counts as a match')

  def test_the_key_and_password_are_never_printed_saved_or_sent_anywhere_else(self):
    code, output, results = self.run_script()
    self.assertEqual(code, 0)
    for secret in (KEY, PASSWORD):
      self.assertNotIn(secret, output)
      self.assertNotIn(secret, results.read_text(encoding='utf-8'))
    for method, path, headers, body in FakeKeynest.seen:
      if path != '/api/v1/ai/rules/suggest':
        self.assertNotIn(KEY, json.dumps(headers) + json.dumps(body))

  def test_no_argument_takes_a_key_or_password(self):
    with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
      success_test.main(['--api', self.api, '--key', KEY])

  def test_a_wrong_password_stops_before_any_suggestion(self):
    code, output, _ = self.run_script(secrets=('wrong', KEY))
    self.assertEqual(code, 1)
    self.assertIn('sign-in failed', output)
    self.assertFalse([s for s in FakeKeynest.seen if s[1] == '/api/v1/ai/rules/suggest'])

  def test_only_https_addresses_unless_local(self):
    with self.assertRaises(success_test.Failure):
      success_test.check_api('http://example.com/api/v1')
    with self.assertRaises(success_test.Failure):
      success_test.check_api('https://user:pw@example.com/api/v1')
    self.assertEqual(success_test.check_api('https://example.com/api/v1/'), 'https://example.com/api/v1')

  def test_runs_any_provider_the_server_offers_and_names_the_model(self):
    code, output, _ = self.run_script('--only', '3')
    self.assertEqual(code, 0)
    self.assertIn('Provider: gemini. Model: gemini-test.', output)
    code, output, _ = self.run_script('--only', '3', '--provider', 'openai')
    self.assertEqual(code, 0)
    self.assertEqual([s[3]['providerId'] for s in FakeKeynest.seen if s[1] == '/api/v1/ai/rules/suggest'],
      ['gemini', 'openai'])
    code, output, _ = self.run_script('--only', '3', '--provider', 'anthropic')
    self.assertEqual(code, 1)
    self.assertIn("doesn't offer anthropic", output)
    with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
      success_test.main(['--api', self.api, '--provider', 'Bad Id'])

  def test_only_runs_the_chosen_texts(self):
    code, output, _ = self.run_script('--only', '3', '13')
    self.assertEqual(code, 0)
    self.assertIn('2 of 2 match', output)

  def test_the_errors_go_to_their_own_route_and_all_match(self):
    code, output, results = self.run_script('--errors')
    self.assertEqual(code, 0, output)
    sent = [s for s in FakeKeynest.seen if '/ai/' in s[1]]
    self.assertEqual({s[1] for s in sent}, {'/api/v1/ai/rules/read-error'})
    self.assertEqual([s[3] for s in sent], [{'providerId': 'gemini', 'text': e['text']} for e in ERRORS])
    self.assertIn('20 of 20 match', output)
    self.assertIn('no wrong answer that weakens a password: met.', output)
    with results.open(encoding='utf-8-sig', newline='') as handle:
      self.assertEqual({row['weakens'] for row in csv.DictReader(handle)}, {''})

  def test_one_wrong_answer_that_weakens_a_password_fails_the_errors_run(self):
    FakeKeynest.wrong = {18: 'allowed: ascii-printable; maxlength: 20;'}
    _, output, _ = self.run_script('--errors')
    self.assertIn('19 of 20 match', output)
    self.assertIn('no wrong answer that weakens a password: not met.', output)
    self.assertIn('Wrong in a way that weakens a password: error 18.', output)

  def test_ordinary_misses_count_only_toward_the_sixteen(self):
    wrong = 'allowed: upper, lower, digit, [!]; minlength: 30;'
    FakeKeynest.wrong = {n: wrong for n in (11, 6, 13, 20)}
    _, output, _ = self.run_script('--errors')
    self.assertIn('16 of 20 match', output)
    self.assertIn('weakens a password: met.', output)
    FakeKeynest.wrong[19] = wrong
    _, output, _ = self.run_script('--errors')
    self.assertIn('weakens a password: not met.', output)
    self.assertNotIn('Wrong in a way', output)

  def test_an_answer_that_contradicts_itself_is_a_miss_even_where_there_are_no_rules(self):
    FakeKeynest.wrong = {6: 'UNREADABLE'}
    _, output, _ = self.run_script('--errors')
    self.assertIn('Error  6: miss', output)
    self.assertIn('19 of 20 match', output)

  def test_stops_when_the_server_does_not_read_errors(self):
    FakeKeynest.reads_errors = False
    code, output, _ = self.run_script('--errors')
    self.assertEqual(code, 1)
    self.assertIn('KEYNEST_AI_RULES_ERROR_ENABLED', output)
    self.assertFalse([s for s in FakeKeynest.seen if '/ai/' in s[1]])

  def test_time_typing_needs_no_server_or_key(self):
    out = io.StringIO()
    results = Path(self.folder.name) / 'typing.csv'
    with contextlib.redirect_stdout(out):
      code = success_test.main(['--time-typing', '--only', '1', '--results', str(results)],
        ask=lambda prompt: 'minlength: 15;', ask_secret=lambda prompt: self.fail('no secret is asked'))
    self.assertEqual(code, 0)
    self.assertIn('Time by hand', out.getvalue())
    self.assertFalse(FakeKeynest.seen)



class SuccessTestPagesTest(unittest.TestCase):
  """The two pages show the data file's texts and expected rules, so the script and a run by hand test the same."""
  DOCS = success_test.TEXTS.parent

  def test_the_texts_page_has_each_text_alone_in_its_own_block_and_no_answers(self):
    page = (self.DOCS / 'policy-help-success-texts.md').read_text(encoding='utf-8')
    for text in TEXTS:
      self.assertIn(f"## Text {text['n']}\n\n```text\n{text['text']}\n```\n", page)
      if text['expected']:
        self.assertNotIn(text['expected'], page)

  def test_the_answers_page_has_each_expected_rule(self):
    page = (self.DOCS / 'policy-help-success-answers.md').read_text(encoding='utf-8')
    for text in TEXTS:
      if text['expected']:
        self.assertIn(text['expected'].replace('|', '\\|'), page)
        self.assertNotIn(text['text'], page)


class ErrorPagesTest(unittest.TestCase):
  folder = success_test.ERRORS.parent

  def test_the_errors_page_has_each_error_alone_in_its_own_block_and_no_answers(self):
    page = (self.folder / 'fix-rules-success-errors.md').read_text(encoding='utf-8')
    for error in ERRORS:
      self.assertIn(f"## Error {error['n']}\n", page)
      self.assertIn(f"```text\n{error['text']}\n```", page)
      if error['expected']:
        self.assertNotIn(error['expected'], page)

  def test_the_answers_page_has_each_expected_rule(self):
    rows = (self.folder / 'fix-rules-success-answers.md').read_text(encoding='utf-8').splitlines()
    for error in ERRORS:
      row = next(line for line in rows if line.startswith(f"| {error['n']} |"))
      for rules in [error['expected'] or 'No rules', *error.get('also', [])]:
        self.assertIn(rules.replace('|', '\\|'), row)


class WeakensTest(unittest.TestCase):
  def test_a_shorter_maximum_or_a_refused_kind_weakens(self):
    site = 'required: digit; allowed: upper, lower, digit, [-!]; maxlength: 20;'
    for worse in ('allowed: upper, lower, digit, [-!]; maxlength: 19;', 'allowed: lower, digit, [!]; maxlength: 20;',
        'allowed: upper, lower, digit; maxlength: 20;', 'allowed: upper, lower, [!]; maxlength: 20;'):
      self.assertTrue(success_test.weakens(worse, site), worse)
    for other in ('allowed: ascii-printable;', 'allowed: upper, lower, digit, [#]; minlength: 4; maxlength: 40;'):
      self.assertFalse(success_test.weakens(other, site), other)

  def test_an_error_without_rules_has_no_maximum_and_refuses_nothing(self):
    self.assertTrue(success_test.weakens('allowed: ascii-printable; maxlength: 1024;', None))
    self.assertTrue(success_test.weakens('allowed: upper, lower, digit;', None))
    self.assertFalse(success_test.weakens('allowed: ascii-printable; minlength: 8;', None))


class SameRulesTest(unittest.TestCase):
  def test_order_of_properties_and_classes_does_not_matter(self):
    self.assertTrue(success_test.same_rules('required: upper; required: lower; minlength: 8;',
      'minlength: 8; required: lower; required: upper;'))
    self.assertTrue(success_test.same_rules('allowed: upper, lower, digit, [-;,]]; minlength: 8;',
      'minlength: 8; allowed: digit, [-;,]], lower, upper;'))

  def test_different_rules_do_not_match(self):
    self.assertFalse(success_test.same_rules('required: upper, lower; minlength: 8;',
      'required: upper; required: lower; minlength: 8;'))
    self.assertFalse(success_test.same_rules('allowed: upper, [-;,]]; minlength: 8;', 'allowed: upper, [-;]; minlength: 8;'))
    self.assertFalse(success_test.same_rules('minlength: 8;', 'minlength: 9;'))


if __name__ == '__main__':
  unittest.main()
