#!/usr/bin/env python3
"""Turn an exported Manager Web tree into one that also proxies /api/v1 to one external API origin.

Browser sessions (#413) need Web and API on one origin. A private test deployment gets that from a Vercel external
rewrite. The rewrite names the API hostname, which must stay out of the repository. So the operator exports the
reviewed revision to a staging folder outside the repository (`git archive`). This tool then rewrites that folder's
`vercel.json` in place, and the operator runs `vercel deploy --prod` from that folder. The deployed tree is exactly the
revision plus this one changed file.

It also rewrites the staged `.vercelignore` without negations. The repository's file excludes `libs/**` and then
re-includes the default policy JSON through a chain of negations. The Vercel CLI upload from Windows did not honour
that chain (#469), so the staged copy excludes every library folder except `keynest-policy` by name instead.

Starting from the reviewed root `vercel.json` (build commands, SPA fallback, security headers), the tool:
- adds a rewrite of `/api/v1/:path*` to `<api-origin>/api/v1/:path*`, before the SPA fallback, and one of
  `/.well-known/oauth-authorization-server`, the only API address outside `/api/v1`: AI agents look for it at the root
  of the site (ADR-0044). The API answers 404 there while agent tools are off;
- narrows the Web security-header rule to every other path, so proxied API responses keep the API's own headers (its
  stricter Content-Security-Policy) instead of receiving the Web's;
- for both proxied addresses, adds headers that keep Vercel's CDN from caching any proxied response
  (`x-vercel-enable-rewrite-caching: 0`, `CDN-Cache-Control: no-store`, `Vercel-CDN-Cache-Control: no-store`),
  and `Cache-Control: no-store` for browsers where the API sets none itself.

Usage: vercel_proxy_config.py --stage ../keynest-vercel-stage [--api-origin https://keynest-api.onrender.com]
Without --api-origin (the first deploy, before the API exists) only `.vercelignore` is rewritten.
No secret belongs in the API origin; the tool refuses anything but https://host[:port].
"""
import argparse
import json
import re
import sys
from ipaddress import ip_address
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
API_PREFIX = '/api/v1'
API_SOURCE = f'{API_PREFIX}/:path*'
AGENT_SOURCE = '/.well-known/oauth-authorization-server'
SPA_FALLBACK = [{'source': '/(.*)', 'destination': '/index.html'}]
WEB_SOURCE = '/(.*)'
# Every path except those API_SOURCE and AGENT_SOURCE match.
WEB_ONLY_SOURCE = '/((?!api/v1$|api/v1/|[.]well-known/oauth-authorization-server$).*)'
NO_CACHE = [
  {'key': 'x-vercel-enable-rewrite-caching', 'value': '0'},
  {'key': 'CDN-Cache-Control', 'value': 'no-store'},
  {'key': 'Vercel-CDN-Cache-Control', 'value': 'no-store'},
  # For browsers. Vercel gives an upstream Cache-Control priority, so API routes that set their own keep it.
  {'key': 'Cache-Control', 'value': 'no-store'},
]
LABEL = re.compile(r'[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?')


def api_origin(value: str) -> str:
  """Accept exactly one canonical HTTPS origin: a lower-case DNS name and an optional non-default port."""
  error = ValueError('the API origin must be https://host[:port]: a lower-case DNS name, no IP address, path, '
                     'query, credentials or port 443')
  if not isinstance(value, str) or not value.isascii() or any(not 33 <= ord(char) <= 126 for char in value):
    raise error
  if re.search(r'[\\%@?#\[\]]', value):
    raise error
  parts = urlsplit(value)
  try:
    port = parts.port
  except ValueError:
    raise error from None
  host = parts.hostname or ''
  try:
    ip_address(host)
    raise error
  except ValueError as refused:
    if refused is error:
      raise
  valid = (
    parts.scheme == 'https'
    and host
    and len(host) <= 253
    and all(LABEL.fullmatch(label) for label in host.split('.'))
    and '.' in host
    and parts.netloc == (host if port is None else f'{host}:{port}')
    and parts.path == ''
    and not parts.query
    and not parts.fragment
    and port not in (0, 443)
  )
  if not valid:
    raise error
  return f'https://{parts.netloc}'


def build(base: dict, origin: str) -> dict:
  config = json.loads(json.dumps(base))
  if config.get('rewrites') != SPA_FALLBACK:
    raise ValueError('vercel.json no longer has the single reviewed SPA fallback; review this tool before using it')
  headers = config.get('headers')
  if not isinstance(headers, list) or len(headers) != 1 or headers[0].get('source') != WEB_SOURCE:
    raise ValueError('vercel.json no longer has the single reviewed header rule; review this tool before using it')
  proxied = [API_SOURCE, AGENT_SOURCE]
  config['rewrites'] = [*({'source': source, 'destination': f'{origin}{source}'} for source in proxied), *SPA_FALLBACK]
  config['headers'] = [{**headers[0], 'source': WEB_ONLY_SOURCE},
                       *({'source': source, 'headers': NO_CACHE} for source in proxied)]
  return config


IGNORE_NEGATION_BLOCK = [
  'libs/**',
  '!libs/keynest-policy/',
  '!libs/keynest-policy/src/',
  '!libs/keynest-policy/src/main/',
  '!libs/keynest-policy/src/main/resources/',
  '!libs/keynest-policy/src/main/resources/policies/',
  '!libs/keynest-policy/src/main/resources/policies/keynest.default.v1.json',
]
POLICY_LIB = 'keynest-policy'


def flat_ignore(text: str, libraries: list[str]) -> str:
  """Replace the reviewed negation block with one exclusion per library folder other than keynest-policy."""
  lines = text.splitlines()
  rules = [line.strip() for line in lines if line.strip() and not line.lstrip().startswith('#')]
  block = [rule for rule in rules if rule.startswith('libs/') or rule.startswith('!')]
  if block != IGNORE_NEGATION_BLOCK or POLICY_LIB not in libraries:
    raise ValueError('.vercelignore no longer has the reviewed libs block; review this tool before using it')
  output = []
  for line in lines:
    rule = line.strip()
    if rule == IGNORE_NEGATION_BLOCK[0]:
      output.append('# Rewritten by scripts/vercel_proxy_config.py (#469): no negations.')
      output += [f'libs/{name}' for name in sorted(libraries) if name != POLICY_LIB]
    elif not (rule.startswith('libs/') or rule.startswith('!')):
      output.append(line)
  return '\n'.join(output).rstrip('\n') + '\n'


def stage_config(stage: Path) -> Path:
  stage = stage.resolve()
  if stage == ROOT or ROOT in stage.parents:
    raise ValueError('the staging folder must be outside the repository')
  if (stage / '.git').exists():
    raise ValueError('the staging folder must be a git archive export, not a checkout')
  config = stage / 'vercel.json'
  if not config.is_file() or not (stage / '.vercelignore').is_file() or not (stage / 'libs').is_dir():
    raise ValueError('the staging folder has no vercel.json, .vercelignore or libs; export the revision into it first')
  return config


def main(argv=None) -> int:
  parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
  parser.add_argument('--stage', type=Path, required=True)
  parser.add_argument('--api-origin', help='omit for the first deploy: then only .vercelignore is rewritten')
  args = parser.parse_args(argv)
  try:
    origin = None if args.api_origin is None else api_origin(args.api_origin)
    path = stage_config(args.stage)
    config = None if origin is None else build(json.loads(path.read_text(encoding='utf-8')), origin)
    ignore_path = path.parent / '.vercelignore'
    libraries = [entry.name for entry in (path.parent / 'libs').iterdir() if entry.is_dir()]
    ignore = flat_ignore(ignore_path.read_text(encoding='utf-8'), libraries)
  except ValueError as error:
    print(f'FAIL: {error}', file=sys.stderr)
    return 2
  if config is not None:
    path.write_text(json.dumps(config, indent=2) + '\n', encoding='utf-8')
    print(f'rewrote {path} (proxying {API_PREFIX} to the given origin)')
  ignore_path.write_text(ignore, encoding='utf-8')
  print(f'rewrote {ignore_path} (no negations)')
  return 0


if __name__ == '__main__':
  sys.exit(main())
