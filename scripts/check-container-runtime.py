"""Check actual local Compose security controls without printing container configuration."""

import json
import re
import subprocess
import sys
from argparse import ArgumentParser
from container_diagnostics import failure_categories


def output(*command):
  result = subprocess.run(command, capture_output=True, text=True, check=False)
  if result.returncode != 0:
    raise RuntimeError('container verification command failed')
  return result.stdout.strip()


def check(condition, name):
  if not condition:
    raise RuntimeError(name)


parser = ArgumentParser(description=__doc__)
parser.add_argument('--compose-file', default='deploy/docker-compose.yml')
parser.add_argument('--diagnostics', action='store_true')
args = parser.parse_args()

try:
  container = output('docker', 'compose', '-f', args.compose_file, 'ps', '-q', 'manager-api')
  check(bool(re.fullmatch(r'[a-f0-9]{12,64}', container)), 'expected one running API container')
  if args.diagnostics:
    state = json.loads(output('docker', 'inspect', '--format', '{{json .State}}', container))
    logs = subprocess.run(['docker', 'logs', container], capture_output=True, text=True, check=False)
    combined = logs.stdout + logs.stderr
    print('Container running:', state.get('Running') is True, 'OOM killed:', state.get('OOMKilled') is True)
    for name, detected in failure_categories(combined).items():
      print(name + ':', detected)
    sys.exit(0)
  # HostConfig omits environment values, keys and other application configuration.
  host = json.loads(output('docker', 'inspect', '--format', '{{json .HostConfig}}', container))
  check(host['ReadonlyRootfs'] is True, 'root filesystem must be read-only')
  check('ALL' in host['CapDrop'], 'Linux capabilities must be dropped')
  check('no-new-privileges:true' in host['SecurityOpt'], 'privilege escalation must be disabled')
  check(host['Memory'] == 1024 ** 3, 'memory limit must be 1 GiB')
  check(host['NanoCpus'] == 2_000_000_000, 'CPU limit must be two cores')
  check(host['PidsLimit'] == 256, 'PID limit must be bounded')
  check(any(limit['Name'] == 'core' and limit['Hard'] == 0 and limit['Soft'] == 0
    for limit in host['Ulimits']), 'core dump limit must be zero')
  check('size=64m' in host['Tmpfs']['/tmp'], 'temporary storage must be bounded')
  check('exec' in host['Tmpfs']['/tmp'].split(',') and 'noexec' not in host['Tmpfs']['/tmp'].split(','),
    'temporary native libraries require executable mappings')
  for bindings in host['PortBindings'].values():
    check(all(binding['HostIp'] == '127.0.0.1' for binding in bindings), 'API ports must bind to loopback')
  check(output('docker', 'exec', container, 'id', '-u') == '10001', 'API must run as non-root UID 10001')
  output('docker', 'exec', container, 'test', '-w', '/tmp')
  # ADR-0025 part 2: the state directory is a volume owned by the API user with mode 0700.
  check(output('docker', 'exec', container, 'stat', '-c', '%u %a', '/var/lib/keynest/state') == '10001 700',
    'state directory must be owned by UID 10001 with mode 0700')
  output('docker', 'exec', container, 'test', '-w', '/var/lib/keynest/state')
  check(any(mount.get('Destination') == '/var/lib/keynest/state' and mount.get('Type') == 'volume'
    for mount in json.loads(output('docker', 'inspect', '--format', '{{json .Mounts}}', container))),
    'state directory must be a named volume')
  # ADR-0026: the keyring is on by default and lives in that volume, readable only by the API user.
  check(output('docker', 'exec', container, 'stat', '-c', '%u %a', '/var/lib/keynest/state/keyring/keyring.v1')
    == '10001 600', 'keyring file must exist, owned by UID 10001 with mode 0600')

  flags = output('docker', 'exec', container, 'java', '-XX:+PrintFlagsFinal', '-version')
  for name, value in [('HeapDumpOnOutOfMemoryError', 'false'), ('CreateCoredumpOnCrash', 'false'),
    ('DisableAttachMechanism', 'true')]:
    check(bool(re.search(r'\b' + name + r'\s*:?=\s*' + value + r'\b', flags)), 'unexpected JVM diagnostic flag: ' + name)
  check(bool(re.search(r'\bErrorFile\s*:?=\s*/dev/null\b', flags)), 'fatal error files must be suppressed')
  print('PASS: non-root runtime, read-only filesystem, state volume, keyring file, privilege/resource bounds and JVM'
    ' diagnostic controls')
except Exception:
  print('FAIL: container security controls differ from the reviewed contract (configuration suppressed)', file=sys.stderr)
  sys.exit(1)
