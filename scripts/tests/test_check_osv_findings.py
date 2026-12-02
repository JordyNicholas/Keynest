import copy
import datetime
import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('osv_findings', Path(__file__).resolve().parents[1] / 'check_osv_findings.py')
osv_findings = importlib.util.module_from_spec(spec)
spec.loader.exec_module(osv_findings)

TODAY = datetime.date(2026, 12, 2)


def report(*rows):
  packages = [{'package': {'ecosystem': ecosystem, 'name': name, 'version': version},
               'vulnerabilities': [{'id': advisory}]} for ecosystem, name, version, advisory in rows]
  return {'results': [{'packages': packages}]}


class AcceptedFindingsTest(unittest.TestCase):
  def setUp(self):
    self.entry = {'id': 'GHSA-aaaa-bbbb-cccc', 'ecosystem': 'npm', 'package': 'tar', 'major': 7,
                  'lockfileScope': 'dev', 'issue': 381, 'expires': '2027-01-15', 'reason': 'development tooling only'}
    self.accepted = {'accepted': [self.entry]}
    self.lockfile = {'packages': {'': {}, 'node_modules/tar': {'version': '7.5.24', 'dev': True}}}
    self.report = report(('npm', 'tar', '7.5.24', 'GHSA-aaaa-bbbb-cccc'))

  def evaluate(self, findings=None, accepted=None, lockfile=None, today=TODAY):
    return osv_findings.evaluate(findings if findings is not None else self.report,
                                 accepted if accepted is not None else self.accepted,
                                 lockfile if lockfile is not None else self.lockfile, today)

  def test_exactly_accepted_findings_pass(self):
    problems, used = self.evaluate()
    self.assertEqual(problems, [])
    self.assertEqual(used, [('npm', 'tar', 'GHSA-aaaa-bbbb-cccc')])

  def test_unlisted_finding_fails(self):
    findings = report(('npm', 'tar', '7.5.24', 'GHSA-aaaa-bbbb-cccc'), ('npm', 'terser', '5.0.0', 'GHSA-dddd-eeee-ffff'))
    problems, _ = self.evaluate(findings=findings)
    self.assertEqual(problems, ['not accepted: npm terser 5.0.0 GHSA-dddd-eeee-ffff'])

  def test_same_advisory_in_other_package_or_ecosystem_fails(self):
    for row in (('npm', 'tar-fs', '7.0.0', 'GHSA-aaaa-bbbb-cccc'), ('Maven', 'tar', '7.0.0', 'GHSA-aaaa-bbbb-cccc')):
      with self.subTest(row=row):
        problems, _ = self.evaluate(findings=report(('npm', 'tar', '7.5.24', 'GHSA-aaaa-bbbb-cccc'), row))
        self.assertTrue(any(problem.startswith('not accepted') for problem in problems))

  def test_version_outside_accepted_major_fails(self):
    problems, _ = self.evaluate(findings=report(('npm', 'tar', '6.2.1', 'GHSA-aaaa-bbbb-cccc')))
    self.assertIn('version outside accepted major: tar 6.2.1 GHSA-aaaa-bbbb-cccc', problems)

  def test_stale_acceptance_fails(self):
    problems, _ = self.evaluate(findings=report())
    self.assertEqual(problems, ['stale acceptance (no longer reported): GHSA-aaaa-bbbb-cccc'])

  def test_non_dev_instance_fails(self):
    lockfile = copy.deepcopy(self.lockfile)
    lockfile['packages']['node_modules/other/node_modules/tar'] = {'version': '7.5.24'}
    problems, _ = self.evaluate(lockfile=lockfile)
    self.assertEqual(problems, ['GHSA-aaaa-bbbb-cccc accepted as dev-only but node_modules/other/node_modules/tar is not dev'])

  def test_aliased_runtime_instance_fails(self):
    lockfile = copy.deepcopy(self.lockfile)
    lockfile['packages']['node_modules/tar-alias'] = {'name': 'tar', 'version': '7.5.24'}
    problems, _ = self.evaluate(lockfile=lockfile)
    self.assertEqual(problems, ['GHSA-aaaa-bbbb-cccc accepted as dev-only but node_modules/tar-alias is not dev'])

  def test_dev_optional_optional_and_missing_flags_are_not_dev(self):
    for flags in ({'devOptional': True}, {'optional': True}, {'dev': False}, {}):
      lockfile = {'packages': {'': {}, 'node_modules/tar': dict(flags, version='7.5.24')}}
      with self.subTest(flags=flags):
        problems, _ = self.evaluate(lockfile=lockfile)
        self.assertEqual(problems, ['GHSA-aaaa-bbbb-cccc accepted as dev-only but node_modules/tar is not dev'])

  def test_missing_lockfile_instance_fails(self):
    for lockfile in ({}, {'packages': {'': {}}}):
      with self.subTest(lockfile=lockfile):
        problems, _ = self.evaluate(lockfile=lockfile)
        self.assertEqual(problems, ['GHSA-aaaa-bbbb-cccc: no lockfile instance of tar to confirm development-only scope'])

  def test_null_vulnerability_lists_and_malformed_reports(self):
    nulls = {'results': [{'packages': [{'package': {'ecosystem': 'npm', 'name': 'tar', 'version': '7.5.24'},
                                         'vulnerabilities': None}]}]}
    problems, _ = self.evaluate(findings=nulls)
    self.assertEqual(problems, ['stale acceptance (no longer reported): GHSA-aaaa-bbbb-cccc'])
    for malformed in ([], {'results': ['text']}):
      with self.subTest(report=malformed), self.assertRaises(ValueError):
        self.evaluate(findings=malformed)

  def test_expired_incomplete_duplicate_or_runtime_acceptances_are_rejected(self):
    cases = {'expired': lambda entries: entries[0].update(expires='2026-12-01'),
             'missing reason': lambda entries: entries[0].pop('reason'),
             'empty issue': lambda entries: entries[0].update(issue=''),
             'duplicate': lambda entries: entries.append(dict(entries[0])),
             'runtime scope': lambda entries: entries[0].update(lockfileScope='runtime'),
             'compact date': lambda entries: entries[0].update(expires='20270115')}
    for name, change in cases.items():
      accepted = copy.deepcopy(self.accepted)
      change(accepted['accepted'])
      with self.subTest(case=name), self.assertRaises(ValueError):
        self.evaluate(accepted=accepted)

  def test_expiry_day_itself_is_still_accepted(self):
    problems, _ = self.evaluate(today=datetime.date(2027, 1, 15))
    self.assertEqual(problems, [])

  def test_empty_report_with_no_acceptances_passes(self):
    problems, used = self.evaluate(findings={'results': []}, accepted={'accepted': []})
    self.assertEqual((problems, used), ([], []))


if __name__ == '__main__':
  unittest.main()
