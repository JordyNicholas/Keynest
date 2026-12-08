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
                      *self.base['rewrites']])
    for key in ['installCommand', 'buildCommand', 'outputDirectory', 'framework']:
      self.assertEqual(self.config[key], self.base[key])

  def test_web_headers_are_kept_but_skip_the_api(self):
    web = self.config['headers'][0]
    self.assertEqual(web['headers'], self.base['headers'][0]['headers'])
    self.assertEqual(web['source'], '/((?!api/v1$|api/v1/).*)')
    # The lookahead, read as a regular expression on the path after the leading slash.
    pattern = re.compile(r'(?!api/v1$|api/v1/).*')
    for path in ['', 'index.html', 'vault', 'setup', 'api', 'api/v2/x', 'api/v1x', 'apix/v1/']:
      with self.subTest(path=path):
        self.assertTrue(pattern.fullmatch(path))
    for path in ['api/v1', 'api/v1/', 'api/v1/tools/health', 'api/v1/auth/sign-in']:
      with self.subTest(path=path):
        self.assertIsNone(pattern.fullmatch(path))

  def test_proxied_responses_are_never_cached_and_use_the_rewrite_pattern(self):
    rule = self.config['headers'][1]
    self.assertEqual(rule['source'], self.config['rewrites'][0]['source'])
    values = {header['key']: header['value'] for header in rule['headers']}
    self.assertEqual(values, {'x-vercel-enable-rewrite-caching': '0', 'CDN-Cache-Control': 'no-store',
                              'Vercel-CDN-Cache-Control': 'no-store', 'Cache-Control': 'no-store'})
    self.assertEqual(len(self.config['headers']), 2)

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


class MainTest(unittest.TestCase):
  def test_rewrites_the_staged_file_and_refuses_bad_input(self):
    with tempfile.TemporaryDirectory() as directory:
      stage = Path(directory) / 'stage'
      stage.mkdir()
      shutil.copy(BASE, stage / 'vercel.json')
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'http://api.example.test']), 2)
      self.assertEqual((stage / 'vercel.json').read_text(), BASE.read_text())
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'https://api.example.test']), 0)
      self.assertEqual(json.loads((stage / 'vercel.json').read_text())['rewrites'][0]['source'], '/api/v1/:path*')
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'https://api.example.test']), 2)
      (stage / '.git').mkdir()
      self.assertEqual(tool.main(['--stage', str(stage), '--api-origin', 'https://api.example.test']), 2)
      empty = Path(directory) / 'empty'
      empty.mkdir()
      self.assertEqual(tool.main(['--stage', str(empty), '--api-origin', 'https://api.example.test']), 2)

  def test_refuses_a_stage_inside_the_repository(self):
    self.assertEqual(tool.main(['--stage', str(tool.ROOT), '--api-origin', 'https://api.example.test']), 2)
    self.assertEqual(tool.main(['--stage', str(tool.ROOT / 'apps'), '--api-origin', 'https://api.example.test']), 2)


if __name__ == '__main__':
  unittest.main()
