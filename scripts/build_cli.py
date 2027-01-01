#!/usr/bin/env python3
"""Build keynest run's release file for the system this runs on (ADR-0043 §7): a zip that carries its own Java.

Needs JDK 21 and Maven. Writes apps/cli/release/keynest-<version>-<system>.zip with its .sha256, and with --jar also the
plain JAR for systems without a zip. Windows gets a real keynest.exe, apps/cli/src/main/windows/Keynest.cs, never a
.bat, because cmd.exe would read every argument before Keynest could check it.
"""
import argparse
import hashlib
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
MODULE = 'dev.keynest.cli'
MAIN = MODULE + '/dev.keynest.cli.Main'
# The elliptic curves that https needs are in a module of their own in Java 21.
MODULES = MODULE + ',jdk.crypto.ec'
# Starts sooner, and leaves no memory dump with a secret in it.
JAVA_OPTIONS = ('-XX:TieredStopAtLevel=1', '-XX:+UseSerialGC', '-Xshare:auto', '-XX:-HeapDumpOnOutOfMemoryError',
                '-XX:-CreateCoredumpOnCrash', '-XX:+DisableAttachMechanism')
SYSTEMS = {('Windows', 'AMD64'): 'windows-x64', ('Darwin', 'arm64'): 'macos-arm64',
           ('Linux', 'x86_64'): 'linux-x64', ('Linux', 'aarch64'): 'linux-arm64'}
LAUNCHER = '''#!/bin/sh
# Starts keynest with the Java beside it. exec, so that signals and the exit code are the program's own.
self=$0
while [ -L "$self" ]; do
  link=$(readlink -- "$self")
  case $link in
    /*) self=$link ;;
    *) self=$(dirname -- "$self")/$link ;;
  esac
done
here=$(CDPATH= cd -- "$(dirname -- "$self")" && pwd -P) || exit 125
exec "$here/runtime/bin/java" @OPTIONS@ -m @MAIN@ "$@"
'''
README = '''keynest @VERSION@

Starts a command with the secrets of a run token in its environment:

  keynest run -- command [arguments]

Set KEYNEST_URL to the address of your Keynest and KEYNEST_TOKEN or KEYNEST_TOKEN_FILE to a run token from
Account settings, Run tokens. Keep this folder together: keynest uses the files beside it.

Guide: https://github.com/JordyNicholas/Keynest/blob/main/docs/manager/keynest-run.md

Keynest is under the Apache License 2.0 (LICENSE). The Java runtime in the runtime folder is OpenJDK, under the GNU
General Public License, version 2, with the Classpath Exception; its notices are in runtime/legal. Release files carry
Eclipse Temurin's build of Java @JAVA@, whose source code is at https://github.com/adoptium/jdk21u.
'''


def tool(name):
  home = os.environ.get('JAVA_HOME')
  found = shutil.which(name, path=str(Path(home) / 'bin')) if home else None
  found = found or shutil.which(name)
  if not found:
    raise SystemExit(f'FAIL: {name} not found; JDK 21 and Maven are needed')
  return found


def run(*command, **options):
  subprocess.run([str(part) for part in command], check=True, **options)


def version():
  value = ET.parse(ROOT / 'pom.xml').getroot().find('{http://maven.apache.org/POM/4.0.0}version').text
  if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', value):
    raise SystemExit('FAIL: expected a stable numeric version')
  return value


def windows_launcher(release, source, target):
  """keynest.exe, built with the C# compiler that every Windows with .NET Framework 4 has."""
  compiler = Path(os.environ['WINDIR']) / 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'
  if not compiler.is_file():
    raise SystemExit('FAIL: the C# compiler of .NET Framework 4 is needed')
  text = (ROOT / 'apps/cli/src/main/windows/Keynest.cs').read_text(encoding='utf-8')
  source.write_text(text.replace('@VERSION@', release).replace('@JAVA@', ' '.join([*JAVA_OPTIONS, '-m', MAIN])),
                    encoding='utf-8')
  run(compiler, '/nologo', '/codepage:65001', '/warnaserror+', '/optimize+', '/platform:x64', '/target:exe',
      f'/out:{target}', source)


def java_version(runtime):
  return re.search(r'^JAVA_VERSION="([0-9.]+)"$', (runtime / 'release').read_text(), re.MULTILINE).group(1)


def write_zip(folder, target):
  """Every file under folder, in a fixed order and with fixed dates, and whether it may be run."""
  with zipfile.ZipFile(target, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
    for path in sorted(folder.rglob('*'), key=lambda item: item.relative_to(folder).as_posix()):
      # The JDK's legal folder links repeated licences; the zip holds them as files, which every unzip can write.
      if path.is_dir():
        continue
      entry = zipfile.ZipInfo((Path(folder.name) / path.relative_to(folder)).as_posix(), (1980, 1, 1, 0, 0, 0))
      entry.compress_type = zipfile.ZIP_DEFLATED
      entry.create_system = 3
      entry.external_attr = (0o100755 if os.access(path, os.X_OK) and os.name != 'nt' else 0o100644) << 16
      archive.writestr(entry, path.read_bytes())


def checksum(path):
  digest = hashlib.sha256(path.read_bytes()).hexdigest()
  path.with_name(path.name + '.sha256').write_bytes(f'{digest}  {path.name}\n'.encode())
  print(f'{digest}  {path.name}  {path.stat().st_size} bytes')


def main():
  parser = argparse.ArgumentParser(description=__doc__)
  parser.add_argument('--jar', action='store_true', help='also write the plain JAR')
  arguments = parser.parse_args()
  system = SYSTEMS.get((platform.system(), platform.machine()))
  if system is None:
    raise SystemExit('FAIL: no release file for this system')
  release = version()
  run(tool('mvn'), '-B', '-q', '-pl', 'apps/cli', '-DskipTests', 'clean', 'package', cwd=ROOT)
  jar = ROOT / f'apps/cli/target/keynest-cli-{release}.jar'
  output = ROOT / 'apps/cli/release'
  if output.exists():
    shutil.rmtree(output)
  output.mkdir()
  with tempfile.TemporaryDirectory() as temporary:
    work = Path(temporary)
    runtime = work / 'runtime'
    run(tool('jlink'), '--module-path', jar, '--add-modules', MODULES, '--output', runtime, '--strip-debug',
        '--no-header-files', '--no-man-pages', '--compress', 'zip-6')
    folder = work / f'keynest-{release}-{system}'
    folder.mkdir()
    shutil.move(runtime, folder / 'runtime')
    if system.startswith('windows'):
      windows_launcher(release, work / 'keynest.cs', folder / 'keynest.exe')
    else:
      launcher = folder / 'keynest'
      launcher.write_text(LAUNCHER.replace('@OPTIONS@', ' '.join(JAVA_OPTIONS)).replace('@MAIN@', MAIN))
      launcher.chmod(0o755)
    shutil.copyfile(ROOT / 'LICENSE', folder / 'LICENSE')
    (folder / 'README.txt').write_text(README.replace('@VERSION@', release).replace('@JAVA@', java_version(folder / 'runtime')))
    target = output / f'{folder.name}.zip'
    write_zip(folder, target)
  checksum(target)
  if arguments.jar:
    plain = output / f'keynest-{release}.jar'
    shutil.copyfile(jar, plain)
    checksum(plain)


if __name__ == '__main__':
  main()
