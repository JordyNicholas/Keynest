#!/usr/bin/env python3
"""Write a Vercel configuration that serves Manager Web and proxies /api/v1 to one external API origin.

The result puts Web and API on one origin, which browser sessions (#413) require. It is written to a local,
git-ignored file and deployed with the Vercel CLI (`vercel deploy --local-config <file>`), so a private test
deployment's API hostname never enters the repository. It starts from the reviewed root `vercel.json` (build
commands, SPA fallback, security headers) and adds only:

- a rewrite of `/api/v1/:path*` to `<api-origin>/api/v1/:path*`, placed before the SPA fallback;
- for `/api/v1/(.*)`, headers that keep Vercel's CDN from caching any proxied response
  (`x-vercel-enable-rewrite-caching: 0`, `CDN-Cache-Control: no-store`, `Vercel-CDN-Cache-Control: no-store`).

Usage: vercel_proxy_config.py --api-origin https://keynest-api.onrender.com [--output .vercel-test/vercel.json]
No secret belongs in the API origin; the command refuses user information, paths, queries and fragments.
"""
import argparse
import json
import sys
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
BASE_CONFIG = ROOT / 'vercel.json'
DEFAULT_OUTPUT = ROOT / '.vercel-test' / 'vercel.json'
API_PREFIX = '/api/v1'
NO_CACHE = [
  {'key': 'x-vercel-enable-rewrite-caching', 'value': '0'},
  {'key': 'CDN-Cache-Control', 'value': 'no-store'},
  {'key': 'Vercel-CDN-Cache-Control', 'value': 'no-store'},
]


def api_origin(value: str) -> str:
  """Accept exactly one canonical HTTPS origin: lower-case host, optional non-default port, nothing else."""
  parts = urlsplit(value)
  host = parts.hostname or ''
  valid = (
    parts.scheme == 'https'
    and host
    and parts.netloc == parts.netloc.lower()
    and not host.endswith('.')
    and parts.username is None
    and parts.password is None
    and parts.path == ''
    and not parts.query
    and not parts.fragment
    and '?' not in value
    and '#' not in value
    and parts.port != 443
  )
  if not valid:
    raise ValueError('the API origin must be https://host[:port] in lower case, with no path, query or credentials')
  return f'https://{host}' + (f':{parts.port}' if parts.port else '')


def build(base: dict, origin: str) -> dict:
  config = json.loads(json.dumps(base))
  rewrites = config.get('rewrites', [])
  if rewrites != [{'source': '/(.*)', 'destination': '/index.html'}]:
    raise ValueError('vercel.json no longer has the single reviewed SPA fallback; review this tool before using it')
  config['rewrites'] = [
    {'source': f'{API_PREFIX}/:path*', 'destination': f'{origin}{API_PREFIX}/:path*'},
    *rewrites,
  ]
  config['headers'] = [*config.get('headers', []), {'source': f'{API_PREFIX}/(.*)', 'headers': NO_CACHE}]
  return config


def main(argv=None) -> int:
  parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
  parser.add_argument('--api-origin', required=True)
  parser.add_argument('--output', type=Path, default=DEFAULT_OUTPUT)
  args = parser.parse_args(argv)
  try:
    origin = api_origin(args.api_origin)
    config = build(json.loads(BASE_CONFIG.read_text(encoding='utf-8')), origin)
  except ValueError as error:
    print(f'FAIL: {error}', file=sys.stderr)
    return 2
  args.output.parent.mkdir(parents=True, exist_ok=True)
  args.output.write_text(json.dumps(config, indent=2) + '\n', encoding='utf-8')
  print(f'wrote {args.output} (proxying {API_PREFIX} to the given origin)')
  return 0


if __name__ == '__main__':
  sys.exit(main())
