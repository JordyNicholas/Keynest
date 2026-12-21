import datetime
import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('image_findings', Path(__file__).resolve().parents[1] / 'check_image_findings.py')
image_findings = importlib.util.module_from_spec(spec)
spec.loader.exec_module(image_findings)

TODAY = datetime.date(2026, 12, 21)


def finding(advisory, package, severity='HIGH', fixed='1.2.4', installed='1.2.3'):
  return {'VulnerabilityID': advisory, 'PkgName': package, 'InstalledVersion': installed,
          'FixedVersion': fixed, 'Severity': severity}


def report(*vulnerabilities, target='keynest-manager-api:ci (ubuntu 24.04)'):
  return {'SchemaVersion': 2, 'ArtifactType': 'container_image', 'ArtifactName': 'keynest-manager-api:ci',
          'Results': [{'Target': target, 'Class': 'os-pkgs', 'Vulnerabilities': list(vulnerabilities)},
                      {'Target': 'app/app.jar', 'Class': 'lang-pkgs'}]}


class ImageFindingsTest(unittest.TestCase):
  def setUp(self):
    self.entry = {'id': 'CVE-2026-0001', 'package': 'libssl3', 'issue': 600, 'expires': '2027-01-15',
                  'reason': 'base image rebuild pending'}

  def evaluate(self, scan, entries=(), today=TODAY):
    return image_findings.evaluate(scan, {'accepted': list(entries)}, today)

  def test_clean_report_passes(self):
    self.assertEqual(self.evaluate(report()), ([], [], []))

  def test_low_and_medium_findings_never_fail(self):
    scan = report(finding('CVE-2026-0002', 'zlib1g', 'MEDIUM'), finding('CVE-2026-0003', 'bash', 'LOW'))
    self.assertEqual(self.evaluate(scan)[0], [])

  def test_high_and_critical_findings_with_a_fix_fail(self):
    scan = report(finding('CVE-2026-0001', 'libssl3'), finding('CVE-2026-0004', 'spring-web', 'CRITICAL'))
    problems, _, _ = self.evaluate(scan)
    self.assertEqual(len(problems), 2)
    self.assertTrue(any('CRITICAL CVE-2026-0004 in spring-web' in problem for problem in problems))

  def test_findings_without_a_fix_are_listed_and_do_not_fail(self):
    problems, _, unfixed = self.evaluate(report(finding('CVE-2026-0005', 'libc6', 'CRITICAL', fixed='')))
    self.assertEqual(problems, [])
    self.assertEqual(unfixed, ['CRITICAL CVE-2026-0005 libc6 1.2.3'])

  def test_exact_acceptance_passes(self):
    problems, used, _ = self.evaluate(report(finding('CVE-2026-0001', 'libssl3')), [self.entry])
    self.assertEqual(problems, [])
    self.assertEqual(used, [('libssl3', 'CVE-2026-0001')])

  def test_acceptance_for_another_package_does_not_cover_a_finding(self):
    problems, _, _ = self.evaluate(report(finding('CVE-2026-0001', 'openssl')), [self.entry])
    self.assertTrue(any('CVE-2026-0001 in openssl' in problem for problem in problems))
    self.assertTrue(any(problem.startswith('stale acceptance') for problem in problems))

  def test_stale_acceptance_fails(self):
    problems, _, _ = self.evaluate(report(), [self.entry])
    self.assertEqual(problems, ['stale acceptance (no longer reported with a fix): CVE-2026-0001'])

  def test_expired_acceptance_fails(self):
    with self.assertRaisesRegex(ValueError, 'expired'):
      self.evaluate(report(finding('CVE-2026-0001', 'libssl3')), [self.entry], today=datetime.date(2027, 1, 16))

  def test_acceptance_longer_than_45_days_fails(self):
    with self.assertRaisesRegex(ValueError, 'at most 45 days'):
      self.evaluate(report(finding('CVE-2026-0001', 'libssl3')), [dict(self.entry, expires='2027-03-01')])

  def test_incomplete_or_duplicate_acceptance_fails(self):
    with self.assertRaisesRegex(ValueError, 'missing reason'):
      self.evaluate(report(), [dict(self.entry, reason='')])
    with self.assertRaisesRegex(ValueError, 'duplicate'):
      self.evaluate(report(), [self.entry, dict(self.entry)])
    with self.assertRaisesRegex(ValueError, 'YYYY-MM-DD'):
      self.evaluate(report(), [dict(self.entry, expires='15 Jan 2027')])

  def test_malformed_or_empty_reports_fail(self):
    for scan in ({}, {'SchemaVersion': 2, 'ArtifactType': 'filesystem', 'Results': [{'Target': 'x'}]},
                 {'SchemaVersion': 2, 'ArtifactType': 'container_image', 'Results': []},
                 {'SchemaVersion': 2, 'ArtifactType': 'container_image'},
                 report({'VulnerabilityID': 'CVE-2026-0001', 'Severity': 'HIGH'})):
      with self.assertRaises(ValueError):
        self.evaluate(scan)

  def test_command_line_exit_codes(self):
    import json
    import tempfile
    with tempfile.TemporaryDirectory() as folder:
      scan = Path(folder) / 'scan.json'
      accepted = Path(folder) / 'accepted.json'
      accepted.write_text(json.dumps({'accepted': []}))
      scan.write_text(json.dumps(report()))
      self.assertEqual(image_findings.main(['x', str(scan), str(accepted), '2026-12-21']), 0)
      scan.write_text(json.dumps(report(finding('CVE-2026-0001', 'libssl3'))))
      self.assertEqual(image_findings.main(['x', str(scan), str(accepted), '2026-12-21']), 1)
      scan.write_text('not json')
      self.assertEqual(image_findings.main(['x', str(scan), str(accepted), '2026-12-21']), 1)
      self.assertEqual(image_findings.main(['x']), 2)


if __name__ == '__main__':
  unittest.main()
