import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import vercel_proxy_config as tool  # noqa: E402


class ApiOriginTest(unittest.TestCase):
  def test_accepts_canonical_https_origins(self):
    self.assertEqual(tool.api_origin('https://keynest-api.onrender.com'), 'https://keynest-api.onrender.com')
    self.assertEqual(tool.api_origin('https://api.example.test:8443'), 'https://api.example.test:8443')

  def test_refuses_everything_else(self):
    for value in ['http://api.example.test', 'https://API.example.test', 'https://api.example.test/',
                  'https://api.example.test/api/v1', 'https://user:pw@api.example.test', 'https://api.example.test?x=1',
                  'https://api.example.test#f', 'https://api.example.test.', 'https://api.example.test:443',
                  'api.example.test', '', 'https://']:
      with self.subTest(value=value), self.assertRaises(ValueError):
        tool.api_origin(value)


class BuildTest(unittest.TestCase):
  def setUp(self):
    self.base = json.loads(tool.BASE_CONFIG.read_text(encoding='utf-8'))

  def test_proxy_comes_before_the_spa_fallback_and_nothing_else_changes(self):
    config = tool.build(self.base, 'https://api.example.test')
    self.assertEqual(config['rewrites'][0],
                     {'source': '/api/v1/:path*', 'destination': 'https://api.example.test/api/v1/:path*'})
    self.assertEqual(config['rewrites'][1:], self.base['rewrites'])
    for key in ['installCommand', 'buildCommand', 'outputDirectory', 'framework']:
      self.assertEqual(config[key], self.base[key])
    self.assertEqual(config['headers'][:-1], self.base['headers'])

  def test_proxied_responses_are_never_cached(self):
    config = tool.build(self.base, 'https://api.example.test')
    rule = config['headers'][-1]
    self.assertEqual(rule['source'], '/api/v1/(.*)')
    values = {header['key']: header['value'] for header in rule['headers']}
    self.assertEqual(values, {'x-vercel-enable-rewrite-caching': '0', 'CDN-Cache-Control': 'no-store',
                              'Vercel-CDN-Cache-Control': 'no-store'})

  def test_the_base_is_not_modified(self):
    before = json.dumps(self.base)
    tool.build(self.base, 'https://api.example.test')
    self.assertEqual(json.dumps(self.base), before)

  def test_refuses_an_unreviewed_base(self):
    changed = json.loads(json.dumps(self.base))
    changed['rewrites'].append({'source': '/x', 'destination': '/y'})
    with self.assertRaises(ValueError):
      tool.build(changed, 'https://api.example.test')


class MainTest(unittest.TestCase):
  def test_writes_the_file_and_refuses_bad_origins(self):
    with tempfile.TemporaryDirectory() as directory:
      output = Path(directory) / 'out' / 'vercel.json'
      self.assertEqual(tool.main(['--api-origin', 'https://api.example.test', '--output', str(output)]), 0)
      self.assertEqual(json.loads(output.read_text())['rewrites'][0]['source'], '/api/v1/:path*')
      bad = Path(directory) / 'bad.json'
      self.assertEqual(tool.main(['--api-origin', 'http://api.example.test', '--output', str(bad)]), 2)
      self.assertFalse(bad.exists())


if __name__ == '__main__':
  unittest.main()
