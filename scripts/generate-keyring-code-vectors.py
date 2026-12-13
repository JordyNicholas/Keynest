#!/usr/bin/env python3
"""Developer-only synthetic known-answer vectors for keyring one-time codes (ADR-0026 part 3).

Every key and epoch here is a fixed synthetic test value; never use them for real data.
This independent writer does not call Java or the Manager API. It encodes ADR-0026 part 3 with the Python standard
library only:
K     = HKDF-SHA-256(IKM = active master key, salt = empty, info = "keynest-keyring/v1/" + action, L = 32)
input = len(scope) (1) || scope (UTF-8) || epoch (16) || counter (8, big-endian)
code  = base32 (RFC 4648, upper case, no padding) of the first 10 bytes of HMAC-SHA-256(K, input): 16 characters.

The restore code (ADR-0026 part 5) uses the same HKDF, with the backup's active master key and the action "restore",
over its own MAC input:
input = SHA-256(backup file) (32) || SHA-256(current keyring file) or 32 zero bytes (32) || database digest (32)
        || epoch or 16 zero bytes (16) || counter (8, big-endian) || added (4) || present (4) || bytesRestored (4)
        || missing (4) || completesRotation (1)
database digest = SHA-256 of each wrapping master key ID, sorted by UTF-8 bytes, as length (1) || UTF-8, then one byte:
        1 when items under the legacy key exist, else 0

Usage: generate-keyring-code-vectors.py          write the vector files
       generate-keyring-code-vectors.py --check  fail if a committed file differs
"""
import base64
import hashlib
import hmac
import struct
import sys
from pathlib import Path

TARGET = (Path(__file__).resolve().parents[1]
          / 'apps/manager-api/src/test/resources/dev/keynest/manager/keyring/keyring-code-known-answers.txt')

MASTER_A = bytes(range(0x20, 0x40))
MASTER_B = bytes(range(0xc0, 0xe0))
EPOCH_A = bytes(range(16))
EPOCH_B = bytes([0xee] * 16)

# name, masterKey, action, scope, epoch, counter
CASES = [
  ('rotate-first', MASTER_A, 'rotate', 'all', EPOCH_A, 0),
  ('rotate-next-counter', MASTER_A, 'rotate', 'all', EPOCH_A, 1),
  ('rotate-other-epoch', MASTER_A, 'rotate', 'all', EPOCH_B, 0),
  ('rotate-other-key', MASTER_B, 'rotate', 'all', EPOCH_A, 0),
  ('rotate-unbacked', MASTER_A, 'rotate-unbacked', 'all', EPOCH_A, 0),
  ('backup-confirmed', MASTER_A, 'backup-confirmed', 'all', EPOCH_A, 0),
  ('one-user-scope', MASTER_A, 'rotate', '3f2504e0-4f89-41d3-9a0c-0305e82c3301', EPOCH_A, 0),
  ('large-counter', MASTER_B, 'backup-confirmed', 'all', EPOCH_B, 2 ** 63 - 1),
  ('rotate-data-keys-all', MASTER_A, 'rotate-data-keys', 'all', EPOCH_A, 0),
  ('rotate-data-keys-one-user', MASTER_A, 'rotate-data-keys', '3f2504e0-4f89-41d3-9a0c-0305e82c3301', EPOCH_A, 0),
  ('compromise', MASTER_A, 'compromise', 'all', EPOCH_A, 0),
]

RESTORE_TARGET = TARGET.parent / 'keyring-restore-code-known-answers.txt'
BACKUP_FILE_A = b'synthetic keyring backup file A'
BACKUP_FILE_B = b'synthetic keyring backup file B'
KEYRING_FILE = b'synthetic current keyring file'

KEY_X = 'mk:' + '0123456789abcdef' * 2
KEY_Y = 'mk:' + 'fedcba9876543210' * 2

# name, backup active key, backup file bytes, current keyring file bytes or None, wrapping key IDs, legacy items exist,
# epoch, counter, added, present, bytesRestored, missing, completesRotation
RESTORE_CASES = [
  ('lost-keyring', MASTER_A, BACKUP_FILE_A, None, [], False, bytes(16), 0, 3, 0, 0, 0, False),
  ('lost-keyring-completes-rotation', MASTER_A, BACKUP_FILE_A, None, [KEY_Y, KEY_X], False, bytes(16), 0, 3, 0, 0, 0,
   True),
  ('merge', MASTER_A, BACKUP_FILE_A, KEYRING_FILE, [KEY_X], True, EPOCH_A, 7, 1, 2, 1, 0, False),
  ('merge-other-backup', MASTER_A, BACKUP_FILE_B, KEYRING_FILE, [KEY_X], True, EPOCH_A, 7, 1, 2, 1, 0, False),
  ('merge-other-counter', MASTER_A, BACKUP_FILE_A, KEYRING_FILE, [KEY_X], True, EPOCH_A, 8, 1, 2, 1, 0, False),
  ('merge-other-database', MASTER_A, BACKUP_FILE_A, KEYRING_FILE, [KEY_X, KEY_Y], True, EPOCH_A, 7, 1, 2, 1, 0, False),
  ('merge-other-key', MASTER_B, BACKUP_FILE_A, KEYRING_FILE, [KEY_X], False, EPOCH_B, 2 ** 63 - 1, 64, 64, 64, 0,
   False),
]


def hkdf(ikm, info, length):
  prk = hmac.new(b'\x00' * 32, ikm, hashlib.sha256).digest()
  out, block, i = b'', b'', 1
  while len(out) < length:
    block = hmac.new(prk, block + info + bytes([i]), hashlib.sha256).digest()
    out += block
    i += 1
  return out[:length]


def code(master, action, scope, epoch, counter):
  key = hkdf(master, ('keynest-keyring/v1/' + action).encode('ascii'), 32)
  scope_bytes = scope.encode('utf-8')
  message = bytes([len(scope_bytes)]) + scope_bytes + epoch + struct.pack('>Q', counter)
  return base64.b32encode(hmac.new(key, message, hashlib.sha256).digest()[:10]).decode('ascii')


def database_digest(key_ids, legacy):
  digest = hashlib.sha256()
  for key_id in sorted(k.encode('utf-8') for k in key_ids):
    digest.update(bytes([len(key_id)]) + key_id)
  digest.update(bytes([1 if legacy else 0]))
  return digest.digest()


def restore_input(backup_file, keyring_file, key_ids, legacy, epoch, counter, added, present, restored, missing,
                  completes):
  current = hashlib.sha256(keyring_file).digest() if keyring_file is not None else bytes(32)
  return (hashlib.sha256(backup_file).digest() + current + database_digest(key_ids, legacy) + epoch
          + struct.pack('>Q', counter)
          + struct.pack('>IIII', added, present, restored, missing) + bytes([1 if completes else 0]))


def restore_code(master, message):
  key = hkdf(master, b'keynest-keyring/v1/restore', 32)
  return base64.b32encode(hmac.new(key, message, hashlib.sha256).digest()[:10]).decode('ascii')


def render_restore():
  lines = [
    '# Keyring restore code known-answer vectors (ADR-0026 part 5). Synthetic values only.',
    '# Generated by scripts/generate-keyring-code-vectors.py; do not edit by hand.',
    '# name|backupActiveKeyHex|macInputHex|code',
  ]
  for (name, master, backup, keyring, key_ids, legacy, epoch, counter, added, present, restored, missing,
       completes) in RESTORE_CASES:
    message = restore_input(backup, keyring, key_ids, legacy, epoch, counter, added, present, restored, missing,
                            completes)
    lines.append('|'.join([name, master.hex(), message.hex(), restore_code(master, message)]))
  return '\n'.join(lines) + '\n'


def render():
  lines = [
    '# Keyring one-time code known-answer vectors (ADR-0026 part 3). Synthetic values only.',
    '# Generated by scripts/generate-keyring-code-vectors.py; do not edit by hand.',
    '# name|masterKeyHex|action|scope|epochHex|counter|code',
  ]
  for name, master, action, scope, epoch, counter in CASES:
    lines.append('|'.join([name, master.hex(), action, scope, epoch.hex(), str(counter),
      code(master, action, scope, epoch, counter)]))
  return '\n'.join(lines) + '\n'


def self_test():
  # RFC 5869 appendix A.1 shows the HKDF construction; the codes use an empty salt (A.3).
  okm = hkdf(bytes([0x0b] * 22), b'', 42)
  assert okm.hex() == ('8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d'
                       '9d201395faa4b61a96c8'), 'HKDF does not match RFC 5869 A.3'


def main():
  self_test()
  files = [(TARGET, render()), (RESTORE_TARGET, render_restore())]
  if sys.argv[1:] == ['--check']:
    for target, text in files:
      if target.read_text(encoding='utf-8') != text:
        sys.exit(f'{target.name} differs from the independent generator')
    print('keyring code known answers match the independent generator')
    return
  TARGET.parent.mkdir(parents=True, exist_ok=True)
  for target, text in files:
    target.write_text(text, encoding='utf-8')
    print(f'wrote {target}')


if __name__ == '__main__':
  main()
