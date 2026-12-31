"""Run the root Spotless gate over the whole configured Java tree."""

import argparse
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
NS = {'m': 'http://maven.apache.org/POM/4.0.0'}
# Long enough for Maven Central rate-limit retries (.mvn/maven.config): up to eight tries waiting 15 s more each time
# (about nine minutes for one artifact). verify_java_formatting.py's outer limit must stay longer than this.
MAVEN_TIMEOUT_SECONDS = 840


def execute(goal, root=ROOT):
  pom = ET.parse(root / 'pom.xml')
  configuration = pom.find("m:profiles/m:profile[m:id='formatting']/m:build/m:plugins/m:plugin/m:configuration", NS)
  if configuration is None:
    print('FAIL: the formatting profile is missing.', file=sys.stderr)
    return 1
  # The whole tree is formatted (#427); a ratchet would quietly exempt unchanged files again. Spotless accepts it at
  # the plugin level and inside each format (for example <java>), so search the whole formatting profile.
  profile = pom.find("m:profiles/m:profile[m:id='formatting']", NS)
  if any(True for _ in profile.iter('{http://maven.apache.org/POM/4.0.0}ratchetFrom')):
    print('FAIL: formatting must check the whole tree; remove ratchetFrom.', file=sys.stderr)
    return 1
  executable = shutil.which('mvn') or shutil.which('mvn.cmd')
  if executable is None:
    print('FAIL: Maven executable is unavailable.', file=sys.stderr)
    return 1
  # The plugin's full name, not its `spotless:` prefix: Maven looks a prefix up on Maven Central once a day even when
  # every artifact is cached. The version comes from the formatting profile.
  return subprocess.run([executable, '-B', '-N', '-Pformatting', f'com.diffplug.spotless:spotless-maven-plugin:{goal}'],
                        cwd=root, timeout=MAVEN_TIMEOUT_SECONDS).returncode


if __name__ == '__main__':
  parser = argparse.ArgumentParser(description=__doc__)
  parser.add_argument('goal', choices=['check', 'apply'])
  args = parser.parse_args()
  try:
    sys.exit(execute(args.goal))
  except (OSError, ET.ParseError, subprocess.TimeoutExpired):
    print('FAIL: formatter configuration or Maven execution is unavailable.', file=sys.stderr)
    sys.exit(1)
