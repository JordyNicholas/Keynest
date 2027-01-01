#!/usr/bin/env python3
"""Check Keynest against a real small model of the operator's own (ADR-0042 §6), in a disposable CI Compose stack only.

It signs in as a synthetic owner, finds the server the operator added, asks for the policy explanation once and for
rules from the 20 texts of the policy help success test. It fails when Keynest can't reach the model, when the model
never gives an answer Keynest accepts, or when the page would show the server's address. The score of a small model is
printed, not required.
"""

from __future__ import annotations

import argparse
import json
import secrets
import sys
import time
from pathlib import Path

from disposable_accounts import PASSWORD, seed
from policy_help_success_test import DEFAULT_PAUSE, TEXTS, Client, Failure, load_texts, run_one, sign_in, sign_out

API = "http://127.0.0.1:8080/api/v1"
# Keynest gives an own server 60 seconds; its own fixed failure must arrive before this client gives up.
CLIENT_TIMEOUT = 75.0
# Answers a small model can cause by itself; anything else is a fault in the path to it.
MODEL_OUTCOMES = {"FOUND", "NO_RULES", "UNREADABLE", "NOT_USABLE", "AI_INVALID_OUTPUT"}
# A small model on a shared CI machine sometimes writes until Keynest's 60 seconds end. A few such answers say nothing
# about the path, because others arrive; more of them do fail the check.
MAX_TIMEOUTS = 3


def own_server(policy: dict) -> dict:
  own = [p for p in policy.get("aiProviders") or [] if p.get("ownServer")]
  if len(own) != 1:
    raise Failure(f"expected one server of the operator's own, found {len(own)}")
  provider = own[0]
  if provider.get("ownServer") != "private" or provider.get("needsKey") is not False or provider.get("tried") is not False:
    raise Failure("the server isn't shown as private, without a key and not tried yet")
  if "11434" in json.dumps(policy) or "http://" in json.dumps(policy):
    raise Failure("the account rules answer names the server's address")
  return provider


def judge(results: list[dict]) -> tuple[int, int]:
  """The matches and the accepted answers; raises when something other than the model went wrong."""
  faults = sorted({r["outcome"] for r in results if r["outcome"] not in MODEL_OUTCOMES | {"AI_TIMEOUT"}})
  if faults:
    raise Failure("requests failed on their way to the model: " + ", ".join(faults))
  timeouts = sum(1 for r in results if r["outcome"] == "AI_TIMEOUT")
  if timeouts > MAX_TIMEOUTS:
    raise Failure(f"{timeouts} requests ended with AI_TIMEOUT, more than {MAX_TIMEOUTS}")
  accepted = sum(1 for r in results if r["outcome"] == "FOUND")
  if accepted == 0:
    raise Failure("the model gave no answer that Keynest accepts")
  return sum(1 for r in results if r["match"]), accepted


def main(argv: list[str] | None = None, *, sleep=time.sleep) -> int:
  parser = argparse.ArgumentParser(description=__doc__)
  parser.add_argument("--disposable", action="store_true", required=True)
  parser.add_argument("--texts", type=Path, default=TEXTS, help=argparse.SUPPRESS)
  args = parser.parse_args(argv)
  client = Client(API, timeout=CLIENT_TIMEOUT)
  try:
    texts = load_texts(args.texts)
    email = f"compose-{secrets.token_hex(12)}@example.invalid"
    seed(email)
    sign_in(client, email, PASSWORD, lambda: "")
    try:
      status, policy = client.get("/account/password-policy")
      if status != 200:
        raise Failure(f"the account rules answered HTTP {status}")
      provider = own_server(policy)
      # The first request also waits while the model loads, so one timeout gets a second try.
      for _ in range(2):
        started = time.monotonic()
        status, answer = client.post("/ai/policy/explain",
          {"providerId": provider["id"], "policyId": "keynest.default.v1"})
        print(f"Policy explanation: HTTP {status} {answer.get('error', '')} in {time.monotonic() - started:.1f} s")
        if answer.get("error") != "AI_TIMEOUT":
          break
        sleep(DEFAULT_PAUSE)
      if status != 200 and answer.get("error") != "AI_INVALID_OUTPUT":
        raise Failure("the policy explanation didn't reach the model")
      results = []
      for text in texts:
        sleep(DEFAULT_PAUSE)
        result = run_one(client, provider["id"], text, None)
        results.append(result)
        print(f"Text {result['n']:2d}: {'match' if result['match'] else 'miss':5s} {result['seconds']:5.1f} s  "
          f"{result['outcome']}")
        if not result["match"]:
          # The texts are written for this test, so the log may show what the model made of them.
          print(f"         got {result['answer'] or 'nothing'} | expected {text['expected'] or 'nothing'}")
    finally:
      sign_out(client)
    matches, accepted = judge(results)
    slowest = max(r["seconds"] for r in results)
    print(f"\n{provider['model']}: {matches} of {len(results)} match, {accepted} accepted, slowest {slowest:.1f} s. "
      "The score is recorded, not required.")
    return 0
  except Failure as failure:
    print(f"Failed: {failure}", file=sys.stderr)
    return 1


if __name__ == "__main__":
  sys.exit(main())
