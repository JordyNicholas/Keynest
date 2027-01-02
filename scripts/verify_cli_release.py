#!/usr/bin/env python3
"""Unpack the release file build_cli.py made and use it like an owner would, against a stand-in Keynest."""
import http.server
import json
import os
from pathlib import Path
import shutil
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
WINDOWS = os.name == 'nt'
TOKEN = 'keynest_run_' + 's' * 43
SECRET = 'synthetic "release" value'


CODE = 'keynest_start_' + 'c' * 43
SESSION = 'keynest_helper_' + 's' * 43
RUN = '00000000-0000-4000-8000-000000000001'


class Keynest(http.server.BaseHTTPRequestHandler):
  """Answers keynest run, and a helper whose one run was approved already."""
  told = []
  waiting = {RUN: 'smoke'}

  def do_POST(self):
    if self.path.startswith('/api/v1/helper/'):
      self.helper(self.path.removeprefix('/api/v1/helper/'), self.rfile.read(int(self.headers['Content-Length'] or 0)))
      return
    known = self.path == '/api/v1/run/secrets' and self.headers['Authorization'] == 'Bearer ' + TOKEN
    body = json.dumps({'token': {'name': 'Smoke', 'expiresAt': '2027-01-01T00:00:00Z'},
                       'secrets': [{'name': 'SMOKE_SECRET', 'value': SECRET}]} if known
                      else {'error': 'authentication_required'}).encode()
    self.send_response(200 if known else 401)
    self.send_header('Content-Length', str(len(body)))
    self.end_headers()
    self.wfile.write(body)

  def helper(self, route, body):
    known = route == 'session' and CODE.encode() in body or self.headers['Authorization'] == 'Bearer ' + SESSION
    answer = {'ended': True}
    if route == 'session':
      answer = {'session': SESSION, 'name': 'Smoke', 'expiresAt': '2027-01-01T00:00:00Z'}
    elif route == 'tasks':
      answer = {'tasks': {'smoke': 'ALLOWED'}}
    elif route == 'work':
      answer = {'check': [], 'ready': [{'run': run, 'task': task} for run, task in self.waiting.items()]}
    elif route.endswith('/pick-up'):
      self.waiting.clear()
      answer = {'run': RUN, 'secrets': {'SMOKE_SECRET': SECRET}}
    elif route.endswith('/end'):
      self.told.append(json.loads(body))
      answer = {'state': 'FINISHED'}
    body = json.dumps(answer if known else {'error': 'authentication_required'}).encode()
    self.send_response(200 if known else 401)
    self.send_header('Content-Length', str(len(body)))
    self.end_headers()
    self.wfile.write(body)

  def log_message(self, *_):
    pass


def require(condition, message):
  if not condition:
    raise SystemExit('FAIL: ' + message)


def unpack(archive, folder):
  """Python's zipfile forgets which files may be run; unzip, as people use it, doesn't."""
  if WINDOWS:
    with zipfile.ZipFile(archive) as opened:
      opened.extractall(folder)
  else:
    subprocess.run(['unzip', '-q', str(archive), '-d', str(folder)], check=True)


def ended_together(keynest, environment, folder):
  """Windows: whether ending keynest.exe by force ends the command too, which writes as long as it lives."""
  beat = folder / 'beat'
  code = 'import sys, time\nfor count in range(300):\n  open(sys.argv[1], "a").write("x")\n  time.sleep(0.1)'
  process = subprocess.Popen([str(keynest), 'run', '--no-masking', '--', sys.executable, '-c', code, str(beat)],
                             env=environment)
  for _ in range(300):
    if beat.exists():
      break
    time.sleep(0.1)
  process.kill()
  process.wait(20)
  time.sleep(1)
  size = beat.stat().st_size
  time.sleep(1)
  return size == beat.stat().st_size


def press_ctrl_c(keynest, environment, folder):
  """Windows: the exit code of keynest after Ctrl+C, in a console of its own so that nothing else is pressed."""
  (folder / 'wait.py').write_text('import signal, sys, time\nsignal.signal(signal.SIGINT, lambda *_: sys.exit(5))\n'
                                  'open(sys.argv[1], "w").close()\ntime.sleep(30)\nsys.exit(6)\n')
  (folder / 'press.py').write_text('''import ctypes, os, signal, subprocess, sys, time
keynest, wait, ready, result = sys.argv[1:]
signal.signal(signal.SIGINT, lambda *_: None)
process = subprocess.Popen([keynest, 'run', '--no-masking', '--', sys.executable, wait, ready])
while not os.path.exists(ready) and process.poll() is None:
  time.sleep(0.1)
ctypes.windll.kernel32.GenerateConsoleCtrlEvent(0, 0)
code = process.wait(40)
with open(result, 'w') as file:
  file.write(str(code))
''')
  result = folder / 'result'
  subprocess.run([sys.executable, str(folder / 'press.py'), str(keynest), str(folder / 'wait.py'), str(folder / 'ready'),
                  str(result)], env=environment, creationflags=subprocess.CREATE_NEW_CONSOLE, timeout=90)
  return result.read_text() if result.exists() else 'none'


def helper_runs(keynest, environment, folder):
  """The helper with a run that was approved, from its start code to the exit code it reports, and its end."""
  tasks = folder / 'keynest-tasks.json'
  # The system's own program each time: the helper refuses one that other accounts may change, as the one that runs this
  # script can be on a build machine.
  if WINDOWS:
    program = Path(os.environ['SystemRoot']) / 'System32/WindowsPowerShell/v1.0/powershell.exe'
    arguments = ['-NoProfile', '-NonInteractive', '-Command',
                 '$left = [Console]::In.ReadToEnd().Length; [Console]::WriteLine("$env:SMOKE_SECRET input $left"); exit 9']
  else:
    program = Path('/bin/sh').resolve()
    arguments = ['-c', 'echo "$SMOKE_SECRET input $(wc -c | tr -d " ")"; exit 9']
  tasks.write_text(json.dumps({'tasks': [{'name': 'smoke', 'program': str(program), 'arguments': arguments,
                                          'folder': str(folder.resolve()), 'secrets': ['SMOKE_SECRET'], 'minutes': 1}]}))
  process = subprocess.Popen([str(keynest), 'helper', '--tasks', str(tasks)], env=environment, stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
  process.stdin.write(CODE + '\n')
  process.stdin.flush()
  for _ in range(600):
    if Keynest.told or process.poll() is not None:
      break
    time.sleep(0.1)
  time.sleep(1)
  process.terminate()
  said = process.communicate(timeout=60)[0]
  require(Keynest.told == [{'started': True, 'exitCode': 9}], f'the helper reported {Keynest.told}: {said}')
  require('[hidden by Keynest] input 0' in said and SECRET not in said, 'the helper\'s run was wrong: ' + said)


def main():
  release = ROOT / 'apps/cli/release'
  archives = list(release.glob('keynest-*.zip'))
  require(len(archives) == 1, 'expected one release zip')
  server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Keynest)
  threading.Thread(target=server.serve_forever, daemon=True).start()
  with tempfile.TemporaryDirectory() as temporary:
    # A folder with a space, as in "Program Files", and on Windows with letters such as a user name can have.
    folder = Path(temporary) / ('My t\u00f6\u00f6ls' if WINDOWS else 'My tools')
    folder.mkdir()
    unpack(archives[0], folder)
    home = next(folder.iterdir())
    keynest = home / ('keynest.exe' if WINDOWS else 'keynest')
    environment = {name: value for name, value in os.environ.items() if not name.upper().startswith('KEYNEST_')}
    # Its own Java has to be enough.
    environment.pop('JAVA_HOME', None)
    environment.pop('JAVA_TOOL_OPTIONS', None)
    environment.update(KEYNEST_URL=f'http://127.0.0.1:{server.server_port}', KEYNEST_TOKEN=TOKEN)
    show = 'import os, sys; print(ascii([os.environ.get("SMOKE_SECRET"), os.environ.get("KEYNEST_TOKEN"), sys.argv[1:]])); sys.exit(7)'

    def run(command, *arguments, **changes):
      return subprocess.run([str(command), *arguments], env={**environment, **changes}, capture_output=True, text=True,
                            timeout=60)

    arguments = ['a b', '', 'say "hi"', 'x"y', 'C:\\dir\\', 'C:\\my dir\\', 'a\\\\" c', '100%', '&|<>^', '*', '?', '@x', 'tab\there']
    result = run(keynest, 'run', '--no-masking', '--', sys.executable, '-c', show, *arguments)
    require(result.returncode == 7 and result.stdout.strip() == ascii([SECRET, None, arguments]),
            'the command did not get exactly its secret and arguments: ' + result.stdout + result.stderr)
    masked = run(keynest, 'run', '--', sys.executable, '-c', 'import os; print(os.environ["SMOKE_SECRET"])')
    require(masked.returncode == 0 and masked.stdout.strip() == '[hidden by Keynest]', 'captured output was not hidden')
    path = run(keynest, 'run', '--', sys.executable, '-c', 'import os; print(os.environ["PATH"])')
    require(str(home).lower() not in path.stdout.lower(), 'the command got keynest\'s own folder on its PATH')
    refused = run(keynest, 'run', '--', sys.executable, '-c', 'print("started")', KEYNEST_TOKEN=TOKEN[:-1] + 'x')
    require(refused.returncode == 125 and not refused.stdout, 'a refused token started the command')
    openssl = shutil.which('openssl')
    if openssl:
      # The trimmed Java has to know today's certificates and curves too.
      settings = Path(temporary) / 'openssl.cnf'
      settings.write_text('[req]\ndistinguished_name=dn\n[dn]\n')
      subprocess.run([openssl, 'req', '-config', str(settings), '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-days', '2',
                      '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost', '-keyout', f'{temporary}/key.pem',
                      '-out', f'{temporary}/ca.pem'], check=True, capture_output=True)
      secure = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Keynest)
      context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
      context.load_cert_chain(f'{temporary}/ca.pem', f'{temporary}/key.pem')
      secure.socket = context.wrap_socket(secure.socket, server_side=True)
      threading.Thread(target=secure.serve_forever, daemon=True).start()
      address = {'KEYNEST_URL': f'https://localhost:{secure.server_port}'}
      command = ('run', '--', sys.executable, '-c', 'print("started")')
      trusted = run(keynest, *command, **address, KEYNEST_CA_FILE=f'{temporary}/ca.pem')
      require(trusted.stdout.strip() == 'started', 'https does not work: ' + trusted.stderr)
      untrusted = run(keynest, *command, **address)
      require(untrusted.returncode == 125 and 'certificate' in untrusted.stderr, 'an unknown certificate was accepted')
    else:
      print('NOTE: https not tried, because this system has no openssl')
    given = subprocess.run([str(keynest), 'run', '--', sys.executable, '-c', 'import sys; print(sys.stdin.read())'],
                           env=environment, input='typed in', capture_output=True, text=True, timeout=60)
    require(given.returncode == 0 and given.stdout.strip() == 'typed in', 'the command did not get its input')
    if WINDOWS:
      # Java would turn these into question marks. A system whose own encoding is UTF-8 can pass them on.
      foreign = run(keynest, 'run', '--no-masking', '--', sys.executable, '-c', 'import sys; print(ascii(sys.argv[1]))',
                    '\u65e5\u672c')
      require((foreign.returncode, foreign.stdout.strip()) in ((125, ''), (0, ascii('\u65e5\u672c'))),
              'an argument was changed on its way: ' + foreign.stdout + foreign.stderr)
      negative = run(keynest, 'run', '--', sys.executable, '-c', 'import os; os._exit(-3)')
      require(negative.returncode == 2 ** 32 - 3, 'a negative exit code changed')
      require(ended_together(keynest, environment, Path(temporary)), 'the command outlived a killed keynest')
      alone = Path(temporary) / 'keynest.exe'
      shutil.copyfile(keynest, alone)
      without = run(alone, '--version')
      require(without.returncode == 125 and 'Java' in without.stderr, 'a missing Java is not explained')
      require(press_ctrl_c(keynest, environment, Path(temporary)) == '5', 'Ctrl+C lost the command\'s exit code')
    helper_runs(keynest, environment, Path(temporary))
    missing = run(keynest, 'run', '--', 'keynest-no-such-command')
    require(missing.returncode == 127, 'a missing command had another exit code')
    version = run(keynest, '--version')
    require(version.returncode == 0 and version.stdout.strip() == 'keynest ' + home.name.split('-')[1],
            'the version is wrong: ' + version.stdout + version.stderr)
    if not WINDOWS:
      link = Path(temporary) / 'keynest'
      link.symlink_to(os.path.relpath(keynest, temporary))
      require(run(link, '--version').returncode == 0, 'a link to keynest does not work')
    jars = list(release.glob('keynest-*.jar'))
    if jars:
      plain = subprocess.run([shutil.which('java'), '-jar', str(jars[0]), 'run', '--no-masking', '--', sys.executable, '-c',
                              show], env=environment, capture_output=True, text=True, timeout=60)
      require(plain.returncode == 7 and ascii(SECRET)[1:-1] in plain.stdout, 'the plain JAR does not work: ' + plain.stderr)
  print('PASS: the release file works from its own folder, with its own Java')


if __name__ == '__main__':
  main()
