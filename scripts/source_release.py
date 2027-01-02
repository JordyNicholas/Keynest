#!/usr/bin/env python3
"""Prepare a bounded source-release bundle from successful same-SHA main CI."""
import argparse
import ast
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

import dependency_inventory as inventory

ASSETS = ('java.cdx.json', 'web.cdx.json', 'manifest.json', 'osv.json')
REQUIRED_JOBS = {'Maven (Java 21)', 'Maven (Java 25)', 'Angular build', 'Browser companion',
                 'External consumer (Java 21)', 'External consumer (Java 25)',
                 'Packaged Compose smoke', 'Hosted Compose smoke', 'Command line (linux-x64)',
                 'Command line (linux-arm64)', 'Command line (windows-x64)', 'Command line (macos-arm64)'}
MAX_FILE = 32 * 1024 * 1024
ARTIFACT_LIMIT = 8 * 1024 * 1024
# The browser companion (ADR-0032 §6): the zip CI built and kept as this artifact on the same-source main run.
COMPANION_ARTIFACT = 'browser-companion'
COMPANION_FILES = ('background.js', 'bridge.js', 'companion.css', 'manager-bridge.js', 'manifest.json', 'options.html',
                   'options.js', 'popup.html', 'popup.js', 'reading.js', 'settings.js')
# Copied unchanged from apps/browser-companion/static by package.mjs, so each must equal the source byte for byte.
COMPANION_STATIC = ('companion.css', 'manifest.json', 'options.html', 'popup.html')
COMPANION_PERMISSIONS = ['activeTab', 'scripting', 'storage']
COMPANION_HOSTS = ['https://*/*', 'http://localhost/*']
# keynest run (ADR-0043 §7): one zip per system with its own Java, and the plain JAR beside the Linux x64 one, each
# built and tried on that system by the same-source main run.
CLI_SYSTEMS = ('linux-x64', 'linux-arm64', 'windows-x64', 'macos-arm64')
CLI_ARTIFACT = 'keynest-cli-'
CLI_LIMIT = MAX_FILE
CLI_UNPACKED_LIMIT = 128 * 1024 * 1024
CLI_MODULES = {'dev.keynest.cli', 'java.base', 'java.net.http', 'jdk.crypto.ec', 'jdk.unsupported'}


def companion_zip(version):
  return f'keynest-companion-{version}.zip'


def cli_zip(version, system):
  return f'keynest-{version}-{system}.zip'


def cli_jar(version):
  return f'keynest-{version}.jar'


def cli_artifacts(version):
  """Each CI artifact of the command line with the release files it holds."""
  return {CLI_ARTIFACT + system: (cli_zip(version, system), *((cli_jar(version),) if system == 'linux-x64' else ()))
          for system in CLI_SYSTEMS}


def cli_files(version):
  return tuple(name for names in cli_artifacts(version).values() for name in names)


def checked_files(version):
  return (*ASSETS, companion_zip(version), *cli_files(version))


def public_files(version):
  """The release assets, in upload order: the inventories, the companion zip, the command line, then the checksums of
  all of them."""
  return (*checked_files(version), 'SHA256SUMS.txt')


def bundle_files(version):
  return (*public_files(version), 'release-notes.md', 'release.json')


def checksums(files, version):
  return ''.join(digest(files[name]) + '  ' + name + '\n' for name in checked_files(version)).encode()


class ReleaseError(ValueError):
  """A fixed diagnostic that is safe to expose without request/credential data."""


def require(condition, message):
  if not condition:
    raise ReleaseError(message)


def digest(data):
  return hashlib.sha256(data).hexdigest()


def read(path):
  require(not path.is_symlink() and path.is_file() and path.stat().st_size <= MAX_FILE,
          'missing, linked or oversized release input')
  return path.read_bytes()


def repository(value):
  require(bool(re.fullmatch(r'[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+', value))
          and value.split('/')[1] not in ('.', '..'), 'invalid repository')
  return value


def check_source(root, version, sha):
  require(bool(re.fullmatch(r'(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)', version))
          and len(version) <= 32, 'expected a stable numeric release version')
  require(bool(re.fullmatch('[0-9a-f]{40}', sha)), 'expected a full source SHA')
  require(subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == sha,
          'checkout differs from expected source')
  subprocess.run(['git', 'diff', '--quiet', 'HEAD', '--'], cwd=root, check=True)
  ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
  for path in ('pom.xml', *inventory.module_poms(root), 'examples/external-consumer/pom.xml'):
    xml = ET.fromstring(read(root / path))
    expression = 'm:version' if path in ('pom.xml', 'examples/external-consumer/pom.xml') else 'm:parent/m:version'
    require(xml.find(expression, ns).text == version, 'Maven release versions disagree')
    if path.startswith('examples/'):
      require(xml.find('m:properties/m:keynest.version', ns).text == version, 'consumer version disagrees')
  for path in ('package.json', 'package-lock.json', 'apps/manager-web/package.json',
               'apps/manager-web/package-lock.json', 'apps/browser-companion/package.json',
               'apps/browser-companion/package-lock.json', 'apps/browser-companion/static/manifest.json'):
    data = json.loads(read(root / path))
    require(data['version'] == version, 'npm release versions disagree')
    if 'packages' in data:
      require(data['packages']['']['version'] == version, 'npm lock root version disagrees')
  package = json.loads(read(root / 'package.json'))
  jar = f'manager-api-{version}.jar'
  require(package['scripts']['start-api'].endswith('java -jar apps/manager-api/target/' + jar),
          'API launch JAR version disagrees')
  require(f'COPY --from=build /src/apps/manager-api/target/{jar} app.jar' in
          read(root / 'deploy/Dockerfile.api').decode(), 'Docker JAR version disagrees')
  require(bool(re.search(r'^## ' + re.escape(version) + r' — \d{4}-\d{2}-\d{2}$',
                        read(root / 'CHANGELOG.md').decode(), re.MULTILINE)), 'release changelog missing')
  read(root / f'docs/releases/{version}.md')


class NoRedirect(urllib.request.HTTPRedirectHandler):
  def redirect_request(self, req, fp, code, msg, headers, newurl):
    return None


class GitHub:
  """Fixed GitHub endpoints, bounded responses, no retry of state-changing calls."""
  def __init__(self, repo, token):
    self.repo = repository(repo)
    require(bool(token), 'GitHub credential missing')
    self.token = token
    self.opener = urllib.request.build_opener(NoRedirect)

  def request(self, method, path, data=None, upload=False, missing=False):
    host = 'uploads.github.com' if upload else 'api.github.com'
    headers = {'Authorization': 'Bearer ' + self.token, 'Accept': 'application/vnd.github+json',
               'X-GitHub-Api-Version': '2026-03-10',
               'Content-Type': 'text/plain' if upload and path.endswith('SHA256SUMS.txt')
               else 'application/zip' if upload and path.endswith('.zip')
               else 'application/java-archive' if upload and path.endswith('.jar') else 'application/json'}
    body = data if isinstance(data, bytes) else json.dumps(data).encode() if data is not None else None
    request = urllib.request.Request(f'https://{host}/repos/{self.repo}/{path}',
                                     data=body, method=method, headers=headers)
    try:
      with self.opener.open(request, timeout=45) as response:
        content = response.read(MAX_FILE + 1)
    except urllib.error.HTTPError as error:
      if missing and error.code == 404:
        return None
      raise ReleaseError(f'GitHub request failed with HTTP {error.code}') from None
    require(len(content) <= MAX_FILE, 'oversized GitHub response')
    return json.loads(content)

  def artifact(self, artifact, names=ASSETS, limit=ARTIFACT_LIMIT):
    require(not artifact['expired'] and artifact['size_in_bytes'] <= limit,
            'expired or oversized workflow artifact')
    url = f'https://api.github.com/repos/{self.repo}/actions/artifacts/{int(artifact["id"])}/zip'
    request = urllib.request.Request(url, headers={'Authorization': 'Bearer ' + self.token})
    try:
      self.opener.open(request, timeout=45)
    except urllib.error.HTTPError as error:
      require(error.code == 302, 'artifact download did not return its expected redirect')
      location = error.headers['Location']
    else:
      raise ReleaseError('artifact download did not return its expected redirect')
    # Never forward the GitHub credential to the signed artifact destination.
    from urllib.parse import urlsplit
    destination = urlsplit(location)
    require(destination.scheme == 'https' and bool(destination.hostname) and not destination.username
            and not destination.password, 'unsafe artifact destination')
    with self.opener.open(urllib.request.Request(location), timeout=45) as response:
      data = response.read(limit + 1)
    require(len(data) <= limit and artifact['digest'] == 'sha256:' + digest(data),
            'workflow artifact archive digest disagrees')
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
      require(len(archive.infolist()) == len(names) and set(archive.namelist()) == set(names),
              'unexpected workflow artifact files')
      require(all(entry.file_size <= MAX_FILE for entry in archive.infolist()), 'oversized workflow artifact file')
      return {name: archive.read(name) for name in names}


def gates(api, sha):
  result = {}
  for name, required in (('ci.yml', REQUIRED_JOBS),
                         ('dependency-security.yml', {'Source dependency inventory and OSV'})):
    runs = api.request('GET', f'actions/workflows/{name}/runs?event=push&branch=main&per_page=100')['workflow_runs']
    matches = [run for run in runs if run['head_sha'] == sha and run['event'] == 'push'
               and run['head_branch'] == 'main' and run['path'] == '.github/workflows/' + name]
    require(bool(matches), 'same-source main-branch verification run missing')
    run = max(matches, key=lambda item: item['id'])
    require(run['status'] == 'completed' and run['conclusion'] == 'success', 'verification run is not successful')
    jobs = api.request('GET', f'actions/runs/{run["id"]}/jobs?filter=latest&per_page=100')['jobs']
    for job_name in required:
      found = [job for job in jobs if job['name'] == job_name]
      require(len(found) == 1 and found[0]['status'] == 'completed' and found[0]['conclusion'] == 'success',
              'required verification job did not pass')
    result['ci' if name == 'ci.yml' else 'scan'] = run['id']
  return result


def validate_inventories(root, version, sha, files):
  require(set(files) == set(ASSETS), 'unexpected inventory files')
  manifest = json.loads(files['manifest.json'])
  require(manifest['sourceCommit'] == sha and manifest['schemaVersion'] == 1, 'inventory source disagrees')
  require(set(manifest['inputs']) == set(inventory.inputs(root)), 'inventory input coverage disagrees')
  for name, expected in manifest['inputs'].items():
    require(digest(read(root / name)) == expected, 'inventory input digest disagrees')
  tools = manifest['tools']
  # PR rehearsal uses an older verified source. Read its literal tool identities
  # without executing that source, so a reviewed scanner upgrade can rehearse it.
  expected = {}
  fields = {'MAVEN_PLUGIN': 'mavenPlugin', 'NPM_VERSION': 'npm',
            'OSV_VERSION': 'osvScannerVersion', 'OSV_SHA256': 'osvScannerLinuxAmd64Sha256'}
  for statement in ast.parse(read(root / 'scripts/dependency_inventory.py')).body:
    if isinstance(statement, ast.Assign) and len(statement.targets) == 1:
      target = statement.targets[0]
      if isinstance(target, ast.Name) and target.id in fields:
        require(target.id not in expected and isinstance(statement.value, ast.Constant)
                and isinstance(statement.value.value, str), 'source tool identity must be one literal string')
        expected[target.id] = statement.value.value
  require(set(expected) == set(fields) and all(tools[field] == expected[name] for name, field in fields.items()),
          'inventory tools disagree with their source revision')
  require(set(manifest['inventories']) == {'java.cdx.json', 'web.cdx.json'}, 'inventory output coverage disagrees')
  lock = json.loads(read(root / 'apps/manager-web/package-lock.json'))
  required = {'java.cdx.json': inventory.module_coordinates(root, version),
              'web.cdx.json': inventory.lock_coordinates(lock)}
  packages = {}
  for name, root_name in (('java.cdx.json', 'keynest'), ('web.cdx.json', 'manager-web')):
    require(digest(files[name]) == manifest['inventories'][name]['sha256'], 'inventory output digest disagrees')
    bom = json.loads(files[name])
    summary = inventory.validate_bom(bom, root_name, version, required[name])
    require(all(summary[key] == manifest['inventories'][name][key] for key in summary), 'inventory counts disagree')
    packages[name] = {inventory.coordinates(component) for component in bom['components']}
  results = json.loads(files['osv.json'])['results']
  require(isinstance(results, list) and len(results) == 2, 'complete scanner results missing')
  covered = set()
  for result in results:
    name = Path(result['source']['path']).name
    require(name in packages and name not in covered and result['source']['type'] == 'sbom', 'scanner source disagrees')
    covered.add(name)
    entries = result['packages']
    require(isinstance(entries, list) and len(entries) <= 20000, 'invalid scanner package list')
    observed = []
    for entry in entries:
      require(not entry.get('vulnerabilities') and not entry.get('groups'), 'scanner returned advisory findings')
      observed.append(inventory.coordinates(entry['package']))
    require(len(observed) == len(set(observed)) and set(observed) == packages[name], 'scanner package coverage disagrees')
  return manifest


def validate_companion(root, version, data):
  """The companion zip as CI built it: exactly the expected files, the static files (the manifest among them) equal to
  this source, and its manifest at this version with only the permissions ADR-0032 allows."""
  require(len(data) <= ARTIFACT_LIMIT, 'oversized companion zip')
  with zipfile.ZipFile(io.BytesIO(data)) as archive:
    entries = archive.infolist()
    require(sorted(entry.filename for entry in entries) == sorted(COMPANION_FILES)
            and all(entry.file_size <= 1024 * 1024 for entry in entries), 'unexpected companion zip files')
    require(archive.testzip() is None, 'damaged companion zip')
    require(all(archive.read(name) == read(root / 'apps/browser-companion/static' / name) for name in COMPANION_STATIC),
            'companion static files differ from the source')
    manifest = json.loads(archive.read('manifest.json'))
  require(manifest.get('manifest_version') == 3 and manifest.get('version') == version, 'companion version disagrees')
  require(manifest.get('permissions') == COMPANION_PERMISSIONS
          and manifest.get('optional_host_permissions') == COMPANION_HOSTS
          and not any(key in manifest for key in ('host_permissions', 'optional_permissions', 'content_scripts',
                                                  'web_accessible_resources', 'externally_connectable')),
          'companion permissions disagree')


def from_ci(api, sha, run_id, artifact, names, what, limit=ARTIFACT_LIMIT):
  """Exactly these files, each with its .sha256, from the one artifact of that name in the verified CI run."""
  artifacts = api.request('GET', f'actions/runs/{run_id}/artifacts?per_page=100')['artifacts']
  selected = [item for item in artifacts if item['name'] == artifact]
  require(len(selected) == 1 and selected[0]['workflow_run']['id'] == run_id
          and selected[0]['workflow_run']['head_sha'] == sha, what + ' artifact identity disagrees')
  files = api.artifact(selected[0], tuple(part for name in names for part in (name, name + '.sha256')), limit)
  require(all(files[name + '.sha256'] == (digest(files[name]) + '  ' + name + '\n').encode() for name in names),
          what + ' checksum disagrees')
  return {name: files[name] for name in names}


def companion_from_ci(root, api, version, sha, run_id):
  name = companion_zip(version)
  data = from_ci(api, sha, run_id, COMPANION_ARTIFACT, (name,), 'companion')[name]
  validate_companion(root, version, data)
  return data


def validate_cli_zip(root, version, system, data):
  """One folder named after the release and system, with the program, its licences and a Java runtime that holds only
  the modules keynest needs."""
  folder = f'keynest-{version}-{system}/'
  windows = system.startswith('windows')
  with zipfile.ZipFile(io.BytesIO(data)) as archive:
    entries = archive.infolist()
    names = [entry.filename for entry in entries]
    # Windows and macOS would write names that differ only in case over each other.
    require(len(names) == len({name.lower() for name in names}) and len(names) <= 1000
            and all(name.startswith(folder) and not {'', '.', '..'} & set(name.split('/')) and '\\' not in name
                    for name in names), 'unexpected command line zip files')
    require(all(entry.external_attr >> 16 in (0o100644, 0o100755) for entry in entries)
            and sum(entry.file_size for entry in entries) <= CLI_UNPACKED_LIMIT, 'unsafe command line zip files')
    require(archive.testzip() is None, 'damaged command line zip')
    program = folder + ('keynest.exe' if windows else 'keynest')
    java = folder + ('runtime/bin/java.exe' if windows else 'runtime/bin/java')
    runtime = folder + 'runtime/release'
    require({program, runtime, folder + 'LICENSE', folder + 'README.txt'} <= set(names)
            and any(name.startswith(folder + 'runtime/legal/java.base/') for name in names)
            and any(name.startswith(java) for name in names), 'incomplete command line zip')
    require(windows or all((archive.getinfo(name).external_attr >> 16) & 0o111 for name in (program, java)),
            'command line zip lost its run permissions')
    require(archive.read(folder + 'LICENSE') == read(root / 'LICENSE'), 'command line licence differs from the source')
    release = dict(line.split('=', 1) for line in archive.read(runtime).decode().splitlines() if '=' in line)
  require(bool(re.fullmatch(r'"21\.[0-9.]+"', release.get('JAVA_VERSION', '')))
          and set(release.get('MODULES', '').strip('"').split()) == CLI_MODULES, 'unexpected command line runtime')


def validate_cli_jar(version, data):
  with zipfile.ZipFile(io.BytesIO(data)) as archive:
    names = [name for name in archive.namelist() if not name.endswith('/')]
    require(sum(entry.file_size for entry in archive.infolist()) <= ARTIFACT_LIMIT, 'oversized command line JAR')
    require(archive.testzip() is None and len(names) == len(set(names)), 'damaged command line JAR')
    require('module-info.class' in names and 'dev/keynest/cli/Main.class' in names
            and all(re.fullmatch(r'dev/keynest/cli/[A-Za-z0-9$]+\.class', name)
                    or name in ('module-info.class', 'META-INF/MANIFEST.MF')
                    or name.startswith('META-INF/maven/dev.keynest/keynest-cli/') and '..' not in name for name in names),
            'unexpected command line JAR files')
    manifest = archive.read('META-INF/MANIFEST.MF').decode().splitlines()
  require('Implementation-Version: ' + version in manifest and 'Main-Class: dev.keynest.cli.Main' in manifest,
          'command line JAR version disagrees')


def cli_from_ci(root, api, version, sha, run_id):
  files = {}
  for artifact, names in cli_artifacts(version).items():
    found = from_ci(api, sha, run_id, artifact, names, 'command line', CLI_LIMIT)
    validate_cli_zip(root, version, artifact.removeprefix(CLI_ARTIFACT), found[names[0]])
    files.update(found)
  validate_cli_jar(version, files[cli_jar(version)])
  return files


def notes(repo, version, sha, receipt, manifest):
  base = f'https://github.com/{repo}'
  return (f'# Keynest {version}\n\nSource release under Apache-2.0.\n\n'
          f'[Changes, setup, upgrade and limitations]({base}/blob/{sha}/docs/releases/{version}.md) · '
          f'[Changelog]({base}/blob/{sha}/CHANGELOG.md)\n\n'
          f'Source commit: `{sha}`\n\n'
          f'[Application CI]({base}/actions/runs/{receipt["ci"]}) passed all {len(REQUIRED_JOBS)} required jobs. '
          f'[Inventory and OSV]({base}/actions/runs/{receipt["scan"]}) passed on that same source. '
          f'Validated Java {manifest["inventories"]["java.cdx.json"]["components"]} / '
          f'Web {manifest["inventories"]["web.cdx.json"]["components"]} package coordinates; no advisory matches or suppressions.\n\n'
          'Attached: Java/Web CycloneDX inventories, source/input/output manifest, OSV report, '
          f'the browser companion `keynest-companion-{version}.zip` built by that CI run (install by hand; not store-reviewed or signed), '
          f'the `keynest` command for Windows, macOS and Linux as `keynest-{version}-<system>.zip`, each with its own Java 21, and as '
          f'`keynest-{version}.jar` for other systems (not signed or notarized) '
          'and SHA-256 checksums. GitHub keeps a provenance attestation for each file, which shows where it was built; '
          f'[how to check one]({base}/blob/{sha}/docs/security/release-verification.md). '
          'Matching reflects its database/date and does not guarantee absence of vulnerabilities. '
          'Scope excludes OS/base images, the Java runtime in the `keynest` zips (OpenJDK, GPLv2 with the Classpath Exception), '
          'generator/scanner toolchains and the standalone example’s separate graph.\n\n'
          'Before upgrading, back up PostgreSQL, and separately the vault key/key ID and the state directory if the installation has one. '
          'Existing custody, browser-token, metadata and deployment limits remain in the linked notes. '
          'No hosted service, registry artifact, new manual-platform verification or independent audit is claimed.\n')


def prepare(root, version, sha, api, output):
  check_source(root, version, sha)
  receipt = gates(api, sha)
  artifacts = api.request('GET', f'actions/runs/{receipt["scan"]}/artifacts?per_page=100')['artifacts']
  selected = [item for item in artifacts if item['name'] == 'dependency-security-' + sha]
  require(len(selected) == 1 and selected[0]['workflow_run']['id'] == receipt['scan']
          and selected[0]['workflow_run']['head_sha'] == sha, 'inventory artifact identity disagrees')
  files = api.artifact(selected[0])
  manifest = validate_inventories(root, version, sha, files)
  files[companion_zip(version)] = companion_from_ci(root, api, version, sha, receipt['ci'])
  files.update(cli_from_ci(root, api, version, sha, receipt['ci']))
  files['SHA256SUMS.txt'] = checksums(files, version)
  files['release-notes.md'] = notes(api.repo, version, sha, receipt, manifest).encode()
  record = {'schemaVersion': 1, 'repository': api.repo, 'version': version, 'sourceCommit': sha,
            'verificationRuns': receipt, 'files': {name: digest(content) for name, content in files.items()}}
  files['release.json'] = (json.dumps(record, indent=2) + '\n').encode()
  output.mkdir(parents=True, exist_ok=False)
  for name, content in files.items():
    (output / name).write_bytes(content)
  return record


def verify_bundle(root, version, sha, api, directory):
  check_source(root, version, sha)
  names = bundle_files(version)
  require(set(item.name for item in directory.iterdir()) == set(names), 'unexpected release bundle files')
  files = {name: read(directory / name) for name in names}
  record = json.loads(files['release.json'])
  require(record['schemaVersion'] == 1 and record['repository'] == api.repo and record['version'] == version
          and record['sourceCommit'] == sha, 'release bundle identity disagrees')
  require(set(record['files']) == set(names) - {'release.json'}, 'release bundle coverage disagrees')
  require(all(digest(files[name]) == value for name, value in record['files'].items()), 'release bundle digest disagrees')
  manifest = validate_inventories(root, version, sha, {name: files[name] for name in ASSETS})
  require(record['verificationRuns'] == gates(api, sha), 'verification evidence changed')
  require(files['release-notes.md'] == notes(api.repo, version, sha, record['verificationRuns'], manifest).encode(),
          'release notes disagree with verified evidence')
  # The zip must still be the one the verified CI run kept, not only well formed.
  require(files[companion_zip(version)] == companion_from_ci(root, api, version, sha, record['verificationRuns']['ci']),
          'companion zip differs from the verified CI artifact')
  require({name: files[name] for name in cli_files(version)}
          == cli_from_ci(root, api, version, sha, record['verificationRuns']['ci']),
          'command line files differ from the verified CI artifacts')
  require(files['SHA256SUMS.txt'] == checksums(files, version), 'checksum list disagrees')
  return record


def main():
  parser = argparse.ArgumentParser(description=__doc__)
  parser.add_argument('--source', type=Path, default=Path('.'))
  parser.add_argument('--version', required=True)
  parser.add_argument('--expected-sha', required=True)
  parser.add_argument('--output', type=Path, required=True)
  args = parser.parse_args()
  if os.environ['GITHUB_EVENT_NAME'] == 'workflow_dispatch':
    require(os.environ['GITHUB_REF'] == 'refs/heads/main' and os.environ['GITHUB_SHA'] == args.expected_sha,
            'manual preparation requires the expected main dispatch SHA')
  api = GitHub(os.environ['GITHUB_REPOSITORY'], os.environ['GH_TOKEN'])
  record = prepare(args.source.resolve(), args.version, args.expected_sha, api, args.output)
  print(json.dumps({'prepared': True, 'version': record['version'], 'sourceCommit': record['sourceCommit'],
                    'verificationRuns': record['verificationRuns'], 'publication': False}))


if __name__ == '__main__':
  try:
    main()
  except ReleaseError as error:
    raise SystemExit('FAIL: ' + str(error)) from None
  except (OSError, ValueError, KeyError, TypeError, AttributeError, ET.ParseError,
          zipfile.BadZipFile, subprocess.SubprocessError):
    raise SystemExit('FAIL: source-release preparation; inspect gate status and source/bundle metadata') from None
