"""Exercise real Spotless failures/repair in an owned, disposable detached worktree."""

import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def run(command, cwd):
  return subprocess.run(command, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                        text=True, timeout=900)  # longer than java_formatting.py's Maven limit, so its own FAIL and child exit come first


def maven(worktree, goal):
  return run([sys.executable, str(worktree / 'scripts/java_formatting.py'), goal], worktree)


def require(condition, category):
  if not condition:
    raise RuntimeError(category)


def probe(worktree, relative, package):
  path = worktree / relative
  original = path.read_bytes() if path.exists() else None
  try:
    path.parent.mkdir(parents=True, exist_ok=True)
    if package:
      parameters = ','.join(f'int alpha{index:04d}' for index in range(12))
      bad = (f'package {package};\npublic class FormattingProbe{{public int value(){{return 1;}}'
             f'public int sum({parameters}){{return 1;}}}}\n')
    else:
      require(original is not None, 'legacy probe target is missing')
      bad = '   ' + original.decode('utf-8')
    path.write_text(bad, encoding='utf-8')
    require(run(['git', 'add', '--', relative], worktree).returncode == 0, 'could not stage probe')
    rejected = maven(worktree, 'check')
    require(rejected.returncode != 0 and 'format violations' in rejected.stdout.lower(),
            f'{relative}: expected a real formatting rejection')
    require(maven(worktree, 'apply').returncode == 0, f'{relative}: repair failed')
    fixed = path.read_text(encoding='utf-8')
    require(fixed != bad and '\t' not in fixed, f'{relative}: repair did not normalize the probe')
    if package:
      require('  public int value() {' in fixed, f'{relative}: expected two-space method indentation')
      require(any(line.startswith('    int alpha') for line in fixed.splitlines()),
              f'{relative}: expected two-space parameter continuation')
    require(maven(worktree, 'check').returncode == 0, f'{relative}: repaired source was rejected')
  finally:
    if original is None:
      path.unlink(missing_ok=True)
    else:
      path.write_bytes(original)
    require(run(['git', 'reset', '--quiet', 'HEAD', '--', relative], worktree).returncode == 0,
            'could not clear private probe index')


def verify():
  with tempfile.TemporaryDirectory(prefix='keynest-formatting-') as temporary:
    worktree = Path(temporary) / 'probe'
    require(run(['git', 'worktree', 'add', '--quiet', '--detach', str(worktree), 'HEAD'], ROOT).returncode == 0,
            'could not create disposable worktree')
    try:
      require(maven(worktree, 'check').returncode == 0, 'committed candidate did not pass before probes')
      targets = [
        ('libs/keynest-policy/src/main/java/dev/keynest/policy/FormattingProbe.java', 'dev.keynest.policy'),
        ('apps/manager-api/src/test/java/dev/keynest/formatting/FormattingProbe.java', 'dev.keynest.formatting'),
        ('examples/external-consumer/src/main/java/dev/keynest/examples/FormattingProbe.java', 'dev.keynest.examples'),
        ('examples/external-consumer/src/test/java/dev/keynest/examples/FormattingProbe.java', 'dev.keynest.examples'),
        ('libs/keynest-policy/src/main/java/dev/keynest/policy/PolicyOperation.java', None),
      ]
      for relative, package in targets:
        probe(worktree, relative, package)
        print(f'PASS: rejected, repaired and rechecked {relative}')
      pom = worktree / 'pom.xml'
      original = pom.read_text(encoding='utf-8')
      marker = '<lineEndings>UNIX</lineEndings>'
      require(original.count(marker) == 1, 'formatting profile marker was not found')
      try:
        # A reintroduced ratchet would exempt unchanged files again: the wrapper must refuse it at the plugin level
        # and inside the java format, where Spotless also accepts it.
        for placed in (original.replace(marker, marker + '<ratchetFrom>' + 'f' * 40 + '</ratchetFrom>'),
                       original.replace('<java>', '<java><ratchetFrom>HEAD</ratchetFrom>')):
          require(placed != original, 'ratchet probe could not be placed')
          pom.write_text(placed, encoding='utf-8')
          rejected = maven(worktree, 'check')
          require(rejected.returncode != 0 and 'whole tree' in rejected.stdout.lower(), 'a ratchet was not refused')
      finally:
        pom.write_text(original, encoding='utf-8')
      require(maven(worktree, 'check').returncode == 0, 'candidate did not recover after removing the ratchet')
      print('PASS: a reintroduced ratchet is refused; the whole tree passes')
    finally:
      require(run(['git', 'worktree', 'remove', '--force', str(worktree)], ROOT).returncode == 0,
              'disposable worktree cleanup failed')


if __name__ == '__main__':
  try:
    verify()
  except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
    # Maven output can contain source diffs; report only our fixed failure category.
    category = str(error) if isinstance(error, RuntimeError) else type(error).__name__
    print(f'FAIL: formatter verification: {category}', file=sys.stderr)
    sys.exit(1)
