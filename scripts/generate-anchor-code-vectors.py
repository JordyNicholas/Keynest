#!/usr/bin/env python3
"""Developer-only synthetic known-answer vectors for rollback anchor confirmation codes (ADR-0025 part 4).

Every key, ID and digest here is a fixed synthetic test value; never use them for real data.
This independent writer does not call Java or the Manager API. It encodes ADR-0025 part 4 with the Python standard
library only:
K     = HKDF-SHA-256(IKM = active master key, salt = "keynest-state/v1", info = "keynest-anchor/v1/confirm", L = 32)
input = "keynest-anchor/v1/confirm-set" (ASCII) || number of users (4, big-endian)
        || for each affected user, in UUID order (most significant 8 bytes, then least, both compared as signed longs):
           user ID (16) || log position || number of items (4, big-endian)
           || for each item, in UUID order: item ID (16) || kind (1) || generation (8, big-endian)
              || envelope digest (32) || details digest (32)
position = 0 (no log) | 1 || last sequence (8, big-endian) || last MAC (32) (a verified log)
           | 2 || SHA-256 of the log file (32) (a log the keyring cannot verify)
kind  = 1 older, 2 newer, 3 changed, 4 unknown, 5 missing; a missing row carries the anchored state
code  = base32 (RFC 4648, upper case, no padding) of the first 10 bytes of HMAC-SHA-256(K, input): 16 characters.

Each vector line gives the set in the order it was built, which need not be the encoded order:
  user:<id>:none | user:<id>:log:<sequence>:<macHex> | user:<id>:unverifiable:<fileDigestHex>
  item:<userId>:<itemId>:<kind>:<generation>:<envelopeDigestHex>:<detailsDigestHex>
separated by spaces.

Usage: generate-anchor-code-vectors.py          write the vector file
       generate-anchor-code-vectors.py --check  fail if the committed file differs
"""
import base64
import hashlib
import hmac
import struct
import sys
import uuid
from pathlib import Path

TARGET = (Path(__file__).resolve().parents[1]
          / 'apps/manager-api/src/test/resources/dev/keynest/manager/anchor/anchor-code-known-answers.txt')

MASTER_A = bytes(range(0x20, 0x40))
MASTER_B = bytes(range(0xc0, 0xe0))
USER_1 = '3f2504e0-4f89-41d3-9a0c-0305e82c3301'
USER_2 = '00000000-0000-4000-8000-000000000002'
# A UUID whose most significant long is negative: Java orders it before USER_2.
USER_3 = 'f0000000-0000-4000-8000-000000000003'
ITEM_1 = '11111111-1111-4111-8111-111111111111'
ITEM_2 = '22222222-2222-4222-8222-222222222222'
ITEM_3 = 'c3333333-3333-4333-8333-333333333333'
ENV_A = bytes([0xa1] * 32)
DET_A = bytes([0xd1] * 32)
ENV_B = bytes(range(32))
DET_B = bytes(range(32, 64))
MAC = bytes(range(0x40, 0x60))
FILE = hashlib.sha256(b'synthetic unverifiable log file').digest()


def user(user_id, kind, *rest):
  return ('user', user_id, kind) + rest


def item(user_id, item_id, kind, generation, envelope, details):
  return ('item', user_id, item_id, kind, generation, envelope, details)


# name, master key, entries in build order
CASES = [
  ('first-anchor-one-user', MASTER_A, [user(USER_1, 'none'), item(USER_1, ITEM_1, 4, 1, ENV_A, DET_A)]),
  ('first-anchor-other-key', MASTER_B, [user(USER_1, 'none'), item(USER_1, ITEM_1, 4, 1, ENV_A, DET_A)]),
  ('older-row', MASTER_A, [user(USER_1, 'log', 7, MAC), item(USER_1, ITEM_1, 1, 1, ENV_A, DET_A)]),
  ('older-row-next-sequence', MASTER_A, [user(USER_1, 'log', 8, MAC), item(USER_1, ITEM_1, 1, 1, ENV_A, DET_A)]),
  ('changed-details', MASTER_A, [user(USER_1, 'log', 7, MAC), item(USER_1, ITEM_1, 3, 2, ENV_A, DET_B)]),
  ('missing-row', MASTER_A, [user(USER_1, 'log', 7, MAC), item(USER_1, ITEM_1, 5, 2, ENV_B, DET_B)]),
  ('unverifiable-empty', MASTER_A, [user(USER_2, 'unverifiable', FILE)]),
  ('several-users-out-of-order', MASTER_A, [
    user(USER_2, 'unverifiable', FILE),
    user(USER_1, 'log', 2 ** 63 - 1, MAC),
    user(USER_3, 'none'),
    item(USER_1, ITEM_3, 2, 9, ENV_B, DET_A),
    item(USER_1, ITEM_1, 4, 1, ENV_A, DET_A),
    item(USER_3, ITEM_2, 4, 3, ENV_A, DET_B),
    item(USER_2, ITEM_2, 4, 1, ENV_B, DET_B),
  ]),
]


def hkdf(salt, ikm, info, length):
  prk = hmac.new(salt, ikm, hashlib.sha256).digest()
  out, block, i = b'', b'', 1
  while len(out) < length:
    block = hmac.new(prk, block + info + bytes([i]), hashlib.sha256).digest()
    out += block
    i += 1
  return out[:length]


def java_order(value):
  """Java's UUID.compareTo: the two halves as signed longs."""
  raw = uuid.UUID(value).bytes
  return struct.unpack('>qq', raw)


def mac_input(entries):
  positions = {}
  items = {}
  for entry in entries:
    if entry[0] == 'user':
      _, user_id, kind = entry[:3]
      if kind == 'none':
        position = bytes([0])
      elif kind == 'log':
        position = bytes([1]) + struct.pack('>Q', entry[3]) + entry[4]
      else:
        position = bytes([2]) + entry[3]
      positions[user_id] = position
      items[user_id] = {}
    else:
      _, user_id, item_id, kind, generation, envelope, details = entry
      items[user_id][item_id] = bytes([kind]) + struct.pack('>Q', generation) + envelope + details
  out = b'keynest-anchor/v1/confirm-set' + struct.pack('>I', len(positions))
  for user_id in sorted(positions, key=java_order):
    rows = items[user_id]
    out += uuid.UUID(user_id).bytes + positions[user_id] + struct.pack('>I', len(rows))
    for item_id in sorted(rows, key=java_order):
      out += uuid.UUID(item_id).bytes + rows[item_id]
  return out


def code(master, message):
  key = hkdf(b'keynest-state/v1', master, b'keynest-anchor/v1/confirm', 32)
  return base64.b32encode(hmac.new(key, message, hashlib.sha256).digest()[:10]).decode('ascii')


def describe(entries):
  words = []
  for entry in entries:
    if entry[0] == 'user':
      _, user_id, kind = entry[:3]
      if kind == 'none':
        words.append(f'user:{user_id}:none')
      elif kind == 'log':
        words.append(f'user:{user_id}:log:{entry[3]}:{entry[4].hex()}')
      else:
        words.append(f'user:{user_id}:unverifiable:{entry[3].hex()}')
    else:
      _, user_id, item_id, kind, generation, envelope, details = entry
      words.append(f'item:{user_id}:{item_id}:{kind}:{generation}:{envelope.hex()}:{details.hex()}')
  return ' '.join(words)


def render():
  lines = [
    '# Rollback anchor confirmation code known-answer vectors (ADR-0025 part 4). Synthetic values only.',
    '# Generated by scripts/generate-anchor-code-vectors.py; do not edit by hand.',
    '# name|masterKeyHex|set in build order|macInputHex|code',
  ]
  for name, master, entries in CASES:
    message = mac_input(entries)
    lines.append('|'.join([name, master.hex(), describe(entries), message.hex(), code(master, message)]))
  return '\n'.join(lines) + '\n'


def self_test():
  # RFC 5869 appendix A.1.
  okm = hkdf(bytes(range(13)), bytes([0x0b] * 22), bytes(range(0xf0, 0xfa)), 42)
  assert okm.hex() == ('3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf'
                       '34007208d5b887185865'), 'HKDF does not match RFC 5869 A.1'
  assert java_order(USER_3) < java_order(USER_2), 'a negative most significant long sorts first in Java'


def main():
  self_test()
  text = render()
  if sys.argv[1:] == ['--check']:
    if TARGET.read_text(encoding='utf-8') != text:
      sys.exit(f'{TARGET.name} differs from the independent generator')
    print('anchor code known answers match the independent generator')
    return
  TARGET.parent.mkdir(parents=True, exist_ok=True)
  TARGET.write_text(text, encoding='utf-8')
  print(f'wrote {TARGET}')


if __name__ == '__main__':
  main()
