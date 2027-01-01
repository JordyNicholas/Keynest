"""The release hardening of ADR-0033 T15 stays wired in: the pinned image scan and the attestations (#T15)."""
import re
import unittest
from pathlib import Path

WORKFLOWS = Path(__file__).resolve().parents[2] / '.github/workflows'
ATTEST = 'uses: actions/attest@1e69f48acb82d1966a394da916b4c1698aa569d6 # v4.2.2'
PINNED = re.compile(r'uses: [\w.-]+/[\w./-]+@[0-9a-f]{40}(\s+#.*)?$')


def job(workflow, name):
  """The lines of one job: from '  name:' up to the next job at the same indent."""
  lines = (WORKFLOWS / workflow).read_text(encoding='utf-8').splitlines()
  start = lines.index('  ' + name + ':')
  end = next((i for i in range(start + 1, len(lines)) if re.match(r'  [\w-]+:\s*$', lines[i])), len(lines))
  return lines[start:end]


def position(lines, text):
  found = [i for i, line in enumerate(lines) if text in line]
  if len(found) != 1:
    raise AssertionError('expected exactly one line with ' + repr(text) + ', found ' + str(len(found)))
  return found[0]


class ReleaseHardeningTest(unittest.TestCase):
  def test_every_action_is_pinned_to_a_full_commit(self):
    for workflow in sorted(WORKFLOWS.glob('*.yml')):
      for number, line in enumerate(workflow.read_text(encoding='utf-8').splitlines(), 1):
        if 'uses:' in line:
          self.assertRegex(line.strip().lstrip('- '), PINNED, f'{workflow.name}:{number}')

  def test_the_image_scan_runs_on_every_build_before_the_smoke_test(self):
    lines = job('ci.yml', 'hosted-compose')
    build = position(lines, '-f deploy/Dockerfile.api -t "$KEYNEST_API_IMAGE" .')
    install = position(lines, 'TRIVY_SHA256: ')
    scan = position(lines, 'scripts/check_image_findings.py')
    smoke = position(lines, 'scripts/compose-smoke.py')
    self.assertLess(build, install)
    self.assertLess(install, scan)
    self.assertLess(scan, smoke)
    text = '\n'.join(lines)
    self.assertRegex(text, r'TRIVY_VERSION: \d+\.\d+\.\d+\n')
    self.assertRegex(text, r'TRIVY_SHA256: [0-9a-f]{64}\n')
    self.assertIn('sha256sum --check --strict', text)
    self.assertNotIn('aquasecurity/trivy-action', text)
    self.assertNotIn('setup-trivy', text)
    self.assertIn('config/image-accepted.json', text)
    # Nothing in the repository can quietly suppress a finding through Trivy's own files.
    self.assertIn('--config "" --ignorefile ""', text)
    # The scan step itself must not be skipped on pull requests or ignored on failure.
    step = lines[scan - 20:scan + 1]
    self.assertFalse(any('continue-on-error' in line for line in step))

  def test_the_published_image_gets_provenance_and_an_sbom(self):
    lines = job('ci.yml', 'publish-manager-api')
    text = '\n'.join(lines)
    for permission in ('id-token: write', 'attestations: write', 'packages: write'):
      self.assertIn(permission, text)
    self.assertNotIn('contents: write', text)
    attests = [i for i, line in enumerate(lines) if ATTEST in line]
    self.assertEqual(len(attests), 2)
    self.assertLess(position(lines, 'docker push "$image"'), attests[0])
    self.assertIn('sbom-path: ${{ runner.temp }}/image-scan/manager-api.cdx.json', text)
    self.assertEqual(text.count('push-to-registry: true'), 2)
    self.assertEqual(text.count('subject-digest: ${{ steps.push.outputs.digest }}'), 2)
    # The SBOM is attested only if the scan report names the image being published.
    self.assertLess(position(lines, '["Metadata"]["ImageID"]'), attests[0])

  def test_every_release_asset_is_attested_before_publication(self):
    lines = job('source-release.yml', 'publish')
    text = '\n'.join(lines)
    for permission in ('id-token: write', 'attestations: write'):
      self.assertIn(permission, text)
    attest = position(lines, ATTEST)
    self.assertLess(attest, position(lines, 'scripts/publish_source_release.py'))
    for asset in ('java.cdx.json', 'web.cdx.json', 'manifest.json', 'osv.json', 'keynest-companion-*.zip',
                  'keynest-*-x64.zip', 'keynest-*-arm64.zip', 'keynest-*.jar', 'SHA256SUMS.txt'):
      self.assertIn('${{ runner.temp }}/source-release-bundle/' + asset, text)
      # if-no-files-found only notices when every file is missing.
      self.assertIn('${{ runner.temp }}/source-release-bundle/' + asset, '\n'.join(job('source-release.yml', 'prepare')))
    # The preparation jobs, which also run on pull requests, never get signing rights.
    for name in ('tests', 'prepare'):
      self.assertNotIn('id-token', '\n'.join(job('source-release.yml', name)))


if __name__ == '__main__':
  unittest.main()
