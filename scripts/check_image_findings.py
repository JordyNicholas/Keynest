#!/usr/bin/env python3
"""Fail on any high or critical image finding that has a fix, unless it is an exact, unexpired, reviewed acceptance.

The scanner (Trivy) writes the whole report; this step only decides. A finding with no fixed version yet is listed
but does not fail the build, because no rebuild could remove it (ADR-0033 §5, T15).
Usage: check_image_findings.py TRIVY_JSON ACCEPTED_JSON [TODAY]
"""
import datetime
import json
import re
import sys

FAILING = ('HIGH', 'CRITICAL')
REQUIRED = ('id', 'package', 'issue', 'expires', 'reason')
# An acceptance is a short, reviewed delay, never a standing exception.
LONGEST_ACCEPTANCE = datetime.timedelta(days=45)


def findings(report):
  """(severity, id, package, installed, fixed, target) for every reported vulnerability."""
  if not isinstance(report, dict) or report.get('SchemaVersion') != 2 or report.get('ArtifactType') != 'container_image':
    raise ValueError('malformed image scan report')
  results = report.get('Results')
  if not isinstance(results, list) or not results:
    raise ValueError('image scan report has no results')
  found = set()
  for result in results:
    if not isinstance(result, dict) or not isinstance(result.get('Target'), str):
      raise ValueError('malformed image scan report')
    for entry in result.get('Vulnerabilities') or []:
      if not isinstance(entry, dict):
        raise ValueError('malformed image scan report')
      severity = entry.get('Severity')
      advisory = entry.get('VulnerabilityID')
      package = entry.get('PkgName')
      if not all(isinstance(value, str) and value for value in (severity, advisory, package)):
        raise ValueError('malformed image scan finding')
      found.add((severity, advisory, package, str(entry.get('InstalledVersion') or ''),
                 str(entry.get('FixedVersion') or ''), result['Target']))
  return found


def load_accepted(document, today):
  if not isinstance(document, dict) or not isinstance(document.get('accepted'), list):
    raise ValueError('malformed acceptance file')
  accepted = {}
  for entry in document['accepted']:
    missing = [name for name in REQUIRED if entry.get(name) in (None, '')]
    if missing:
      raise ValueError('accepted entry is missing ' + ', '.join(missing))
    if not re.fullmatch(r'\d{4}-\d{2}-\d{2}', str(entry['expires'])):
      raise ValueError(entry['id'] + ': expires must be YYYY-MM-DD')
    expires = datetime.date.fromisoformat(entry['expires'])
    if today > expires:
      raise ValueError(entry['id'] + ': acceptance expired on ' + entry['expires'])
    if expires - today > LONGEST_ACCEPTANCE:
      raise ValueError(entry['id'] + ': an acceptance may run at most 45 days')
    key = (entry['package'], entry['id'])
    if key in accepted:
      raise ValueError(entry['id'] + ': duplicate acceptance')
    accepted[key] = entry
  return accepted


def evaluate(report, accepted_document, today):
  """(problems, failing findings that were accepted, findings listed without a fix)."""
  accepted = load_accepted(accepted_document, today)
  problems = []
  used = set()
  unfixed = []
  for severity, advisory, package, installed, fixed, target in sorted(findings(report)):
    if severity not in FAILING:
      continue
    if not fixed:
      unfixed.append('{} {} {} {}'.format(severity, advisory, package, installed))
      continue
    if (package, advisory) in accepted:
      used.add((package, advisory))
      continue
    problems.append('{} {} in {} {} (fixed in {}) from {}'.format(severity, advisory, package, installed, fixed, target))
  for key, entry in sorted(accepted.items()):
    if key not in used:
      problems.append('stale acceptance (no longer reported with a fix): ' + entry['id'])
  return sorted(set(problems)), sorted(used), sorted(set(unfixed))


def main(argv):
  if len(argv) not in (3, 4):
    print(__doc__, file=sys.stderr)
    return 2
  today = datetime.date.fromisoformat(argv[3]) if len(argv) == 4 else datetime.datetime.now(datetime.timezone.utc).date()
  try:
    with open(argv[1], encoding='utf-8') as source:
      report = json.load(source)
    with open(argv[2], encoding='utf-8') as source:
      accepted = json.load(source)
    problems, used, unfixed = evaluate(report, accepted, today)
  except (OSError, ValueError, TypeError, AttributeError, KeyError) as failure:
    print('FAIL: ' + str(failure), file=sys.stderr)
    return 1
  for line in unfixed:
    print('NO FIX YET (listed, not failing): ' + line)
  for problem in problems:
    print('FAIL: ' + problem, file=sys.stderr)
  if problems:
    return 1
  print('PASS: no high or critical finding with a fix, apart from {} accepted: {}'.format(
      len(used), ', '.join(key[1] for key in used) or 'none'))
  return 0


if __name__ == '__main__':
  sys.exit(main(sys.argv))
