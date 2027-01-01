import json
import re
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import vercel_proxy_config as tool  # noqa: E402

BASE = tool.ROOT / 'vercel.json'


class ApiOriginTest(unittest.TestCase):
  def test_accepts_canonical_https_origins(self):
    self.assertEqual(tool.api_origin('https://keynest-api.onrender.com'), 'https://keynest-api.onrender.com')
    self.assertEqual(tool.api_origin('https://api.example.test:8443'), 'https://api.example.test:8443')

  def test_refuses_everything_else(self):
    for value in ['http://api.example.test', 'https://API.example.test', 'https://api.example.test/',
                  'https://api.example.test/api/v1', 'https://user:pw@api.example.test', 'https://api.example.test?x=1',
                  'https://api.example.test#f', 'https://api.example.test.', 'https://api.example.test:443',
                  'https://api.example.test:0', 'https://api.example.test:', 'https://api.example.test:99999',
                  'https://api example.test', 'https://a..test', 'https://-a.test', 'https://a-.test',
                  'https://a.test%2f', 'https://a.test\\x', 'https://[::1]', 'https://127.0.0.1', 'https://localhost',
                  'https://bücher.test', 'api.example.test', '', 'https://', None]:
      with self.subTest(value=value), self.assertRaises(ValueError):
        tool.api_origin(value)


class BuildTest(unittest.TestCase):
  def setUp(self):
    self.base = json.loads(BASE.read_text(encoding='utf-8'))
    self.config = tool.build(self.base, 'https://api.example.test')

  def test_proxy_comes_before_the_spa_fallback_and_build_settings_are_kept(self):
    self.assertEqual(self.config['rewrites'],
                     [{'source': '/api/v1/:path*', 'destination': 'https://api.example.test/api/v1/:path*'},
                      {'source': '/.well-known/oauth-authorization-server',
                       'destination': 'https://api.example.test/.well-known/oauth-authorization-server'},
                      *self.base['rewrites']])
    for key in ['installCommand', 'buildCommand', 'outputDirectory', 'framework']:
      self.assertEqual(self.config[key], self.base[key])

  def test_web_headers_are_kept_but_skip_the_api(self):
    web = self.config['headers'][0]
    self.assertEqual(web['headers'], self.base['headers'][0]['headers'])
    self.assertEqual(web['source'], '/((?!api/v1$|api/v1/|[.]well-known/oauth-authorization-server$).*)')
    # The lookahead, read as a regular expression on the path after the leading slash.
    pattern = re.compile(web['source'][2:-1])
    for path in ['', 'index.html', 'vault', 'setup', 'api', 'api/v2/x', 'api/v1x', 'apix/v1/', '.well-known/other',
                 '.well-known/oauth-authorization-server/x', 'xwell-known/oauth-authorization-server']:
      with self.subTest(path=path):
        self.assertTrue(pattern.fullmatch(path))
    for path in ['api/v1', 'api/v1/', 'api/v1/tools/health', 'api/v1/auth/sign-in',
                 '.well-known/oauth-authorization-server']:
      with self.subTest(path=path):
        self.assertIsNone(pattern.fullmatch(path))

  def test_proxied_responses_are_never_cached_and_use_the_rewrite_pattern(self):
    for index in [0, 1]:
      rule = self.config['headers'][index + 1]
      self.assertEqual(rule['source'], self.config['rewrites'][index]['source'])
      values = {header['key']: header['value'] for header in rule['headers']}
      self.assertEqual(values, {'x-vercel-enable-rewrite-caching': '0', 'CDN-Cache-Control': 'no-store',
                                'Vercel-CDN-Cache-Control': 'no-store', 'Cache-Control': 'no-store'})
    self.assertEqual(len(self.config['headers']), 3)

  def test_the_base_is_not_modified(self):
    before = json.dumps(self.base)
    tool.build(self.base, 'https://api.example.test')
    self.assertEqual(json.dumps(self.base), before)

  def test_refuses_an_unreviewed_base_or_a_second_run(self):
    changed = json.loads(json.dumps(self.base))
    changed['rewrites'].append({'source': '/x', 'destination': '/y'})
    headers = json.loads(json.dumps(self.base))
    headers['headers'].append({'source': '/x', 'headers': []})
    for base in [changed, headers, self.config]:
      with self.subTest(base=base), self.assertRaises(ValueError):
        tool.build(base, 'https://api.example.test')


class FlatIgnoreTest(unittest.TestCase):
  LIBRARIES = ['keynest-generate', 'keynest-policy', 'keynest-seal']

  def setUp(self):
    self.text = (tool.ROOT / '.vercelignore').read_text(encoding='utf-8')

  def test_replaces_the_negation_block_with_named_folders(self):
    flat = tool.flat_ignore(self.text, self.LIBRARIES)
    rules = [line for line in flat.splitlines() if line.strip() and not line.startswith('#')]
    self.assertFalse([rule for rule in rules if rule.startswith('!')])
    self.assertNotIn('libs/**', rules)
    self.assertIn('libs/keynest-generate', rules)
    self.assertIn('libs/keynest-seal', rules)
    self.assertNotIn('libs/keynest-policy', rules)
    kept = [line.strip() for line in self.text.splitlines()
            if line.strip() and not line.startswith('#') and not line.startswith(('libs/', '!'))]
    for rule in kept:
      self.assertIn(rule, rules)

  def test_the_policy_file_is_not_excluded(self):
    # No remaining rule matches the default policy path or one of its parents.
    flat = tool.flat_ignore(self.text, self.LIBRARIES)
    target = 'libs/keynest-policy/src/main/resources/policies/keynest.default.v1.json'
    parents = [target[:index] for index in range(len(target)) if target[index] == '/'] + [target]
    rules = [line.strip() for line in flat.splitlines() if line.strip() and not line.startswith('#')]
    for rule in rules:
      self.assertNotIn(rule, parents)
      self.assertFalse(rule.startswith('libs/keynest-policy'))

  def test_refuses_an_unreviewed_ignore_file_or_missing_policy_library(self):
    for text in [self.text.replace('libs/**', 'libs/*'), self.text + '!docs/x\n',
                 self.text.replace('!libs/keynest-policy/src/main/resources/policies/keynest.default.v1.json\n', '')]:
      with self.subTest(text=text[-40:]), self.assertRaises(ValueError):
        tool.flat_ignore(text, self.LIBRARIES)
    with self.assertRaises(ValueError):
      tool.flat_ignore(self.text, ['keynest-seal'])


class MainTest(unittest.TestCase):
  def test_rewrites_the_staged_file_and_refuses_bad_input(self):
    with tempfile.TemporaryDirectory() as directory:
      stage = Path(directory) / 'stage'
      stage.mkdir()
      shutil.copy(BASE, stage / 'vercel.json')
      shutil.copy(tool.ROOT / '.vercelignore', stage / '.vercelignore')
      for name in ['keynest-generate', 'keynest-policy', 'keynest-seal']:
        (stage / 'libs' / name).mkdir(parents=True)
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'http://api.example.test']), 2)
      self.assertEqual((stage / 'vercel.json').read_text(), BASE.read_text())
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'https://api.example.test']), 0)
      self.assertEqual(json.loads((stage / 'vercel.json').read_text())['rewrites'][0]['source'], '/api/v1/:path*')
      self.assertNotIn('!', (stage / '.vercelignore').read_text())
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'https://api.example.test']), 2)
      (stage / '.git').mkdir()
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'https://api.example.test']), 2)
      empty = Path(directory) / 'empty'
      empty.mkdir()
      self.assertEqual(tool.main(['--stage', str(empty), '--api-origin', 'https://api.example.test']), 2)

  def test_without_an_origin_only_the_ignore_file_changes(self):
    with tempfile.TemporaryDirectory() as directory:
      stage = Path(directory)
      shutil.copy(BASE, stage / 'vercel.json')
      shutil.copy(tool.ROOT / '.vercelignore', stage / '.vercelignore')
      (stage / 'libs' / 'keynest-policy').mkdir(parents=True)
      self.assertEqual(tool.main(['--stage', str(stage)]), 0)
      self.assertEqual((stage / 'vercel.json').read_text(), BASE.read_text())
      self.assertNotIn('!', (stage / '.vercelignore').read_text())
      # A second run on the same folder is refused; the guide always starts step 4 from a fresh export.
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'https://api.example.test']), 2)

  def test_refuses_a_stage_inside_the_repository(self):
    self.assertEqual(tool.main(['--stage', str(tool.ROOT), '--api-origin', 'https://api.example.test']), 2)
    self.assertEqual(tool.main(['--stage', str(tool.ROOT / 'apps'), '--api-origin', 'https://api.example.test']), 2)


if __name__ == '__main__':
  unittest.main()
