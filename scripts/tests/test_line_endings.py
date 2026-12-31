"""Files that are checked or parsed byte for byte keep their line endings on every platform (.gitattributes)."""
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def git(*args):
  return subprocess.run(['git', *args], cwd=ROOT, check=True, capture_output=True, text=True).stdout


class LineEndingsTest(unittest.TestCase):
  def attributes(self, *patterns):
    """{path: (text, eol)} for the tracked files that match."""
    paths = git('ls-files', '--', *patterns).split('\n')[:-1]
    self.assertTrue(paths, patterns)
    lines = git('check-attr', 'text', 'eol', '--', *paths).splitlines()
    values = [line.rsplit(': ', 1)[1] for line in lines]
    return dict(zip(paths, zip(values[::2], values[1::2])))

  def test_digest_checked_and_known_answer_files_are_never_converted(self):
    for path, (text, _) in self.attributes(
        'apps/manager-api/src/main/resources/site-rules/*.json', '*-known-answers.txt').items():
      self.assertEqual('unset', text, path)

  def test_shell_scripts_and_java_sources_are_checked_out_with_lf(self):
    for path, (_, eol) in self.attributes('*.sh', '*.java').items():
      self.assertEqual('lf', eol, path)


if __name__ == '__main__':
  unittest.main()
