#!/usr/bin/env python3
"""Fail on any OSV finding that is not an exact, unexpired, reviewed acceptance.

The scanner report stays complete; this step only decides whether every reported finding is accepted.
Usage: check_osv_findings.py OSV_JSON ACCEPTED_JSON WEB_LOCKFILE [TODAY]
"""
import datetime
import json
import re
import sys

REQUIRED = ('id', 'ecosystem', 'package', 'major', 'lockfileScope', 'issue', 'expires', 'reason')


def findings(report):
  if not isinstance(report, dict):
    raise ValueError('malformed scanner report')
  found = set()
  for result in report.get('results') or []:
    if not isinstance(result, dict):
      raise ValueError('malformed scanner report')
    for entry in result.get('packages') or []:
      package = entry.get('package') or {}
      for vulnerability in entry.get('vulnerabilities') or []:
        found.add((package.get('ecosystem'), package.get('name'), package.get('version'), vulnerability.get('id')))
  return found


def load_accepted(document, today):
  accepted = {}
  for entry in document.get('accepted', []):
    missing = [name for name in REQUIRED if entry.get(name) in (None, '')]
    if missing:
      raise ValueError('accepted entry is missing ' + ', '.join(missing))
    if entry['lockfileScope'] != 'dev':
      raise ValueError(entry['id'] + ': only development-scope acceptances are supported')
    if not re.fullmatch(r'\d{4}-\d{2}-\d{2}', str(entry['expires'])):
      raise ValueError(entry['id'] + ': expires must be YYYY-MM-DD')
    expires = datetime.date.fromisoformat(entry['expires'])
    if today > expires:
      raise ValueError(entry['id'] + ': acceptance expired on ' + entry['expires'])
    key = (entry['ecosystem'], entry['package'], entry['id'])
    if key in accepted:
      raise ValueError(entry['id'] + ': duplicate acceptance')
    accepted[key] = entry
  return accepted


def instances(lockfile, package):
  """Lockfile entries for the package, including npm aliases (whose path differs but whose name matches)."""
  found = []
  for path, data in (lockfile.get('packages') or {}).items():
    segment = path.rsplit('node_modules/', 1)[-1] if 'node_modules/' in path else None
    if segment == package or (path and data.get('name') == package):
      found.append((path, data))
  return found


def evaluate(report, accepted_document, lockfile, today):
  accepted = load_accepted(accepted_document, today)
  problems = []
  used = set()
  for ecosystem, name, version, advisory in sorted(findings(report), key=str):
    entry = accepted.get((ecosystem, name, advisory))
    if entry is None:
      problems.append('not accepted: {} {} {} {}'.format(ecosystem, name, version, advisory))
      continue
    if str(version).split('.')[0] != str(entry['major']):
      problems.append('version outside accepted major: {} {} {}'.format(name, version, advisory))
      continue
    used.add((ecosystem, name, advisory))
  for key, entry in sorted(accepted.items()):
    if key not in used:
      problems.append('stale acceptance (no longer reported): ' + entry['id'])
    if entry['ecosystem'] == 'npm' and key in used:
      found = instances(lockfile, entry['package'])
      if not found:
        problems.append('{}: no lockfile instance of {} to confirm development-only scope'.format(entry['id'], entry['package']))
      for path, data in found:
        if data.get('dev') is not True:
          problems.append('{} accepted as dev-only but {} is not dev'.format(entry['id'], path))
  return sorted(set(problems)), sorted(used)


def main(argv):
  if len(argv) not in (4, 5):
    print(__doc__, file=sys.stderr)
    return 2
  today = datetime.date.fromisoformat(argv[4]) if len(argv) == 5 else datetime.datetime.now(datetime.timezone.utc).date()
  try:
    with open(argv[1], encoding='utf-8') as source:
      report = json.load(source)
    with open(argv[2], encoding='utf-8') as source:
      accepted = json.load(source)
    with open(argv[3], encoding='utf-8') as source:
      lockfile = json.load(source)
    problems, used = evaluate(report, accepted, lockfile, today)
  except (OSError, ValueError, TypeError, AttributeError, KeyError) as failure:
    print('FAIL: ' + str(failure), file=sys.stderr)
    return 1
  for problem in problems:
    print('FAIL: ' + problem, file=sys.stderr)
  if problems:
    return 1
  print('PASS: {} reported finding(s), all accepted: {}'.format(len(used), ', '.join(key[2] for key in used) or 'none'))
  return 0


if __name__ == '__main__':
  sys.exit(main(sys.argv))
