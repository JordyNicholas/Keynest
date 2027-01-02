#!/usr/bin/env python3
"""Run the policy help success test (ADR-0039 §4), or the fix-rules one (ADR-0046 §6), against a Keynest server.

It sends each of the 20 texts to the server's own rules suggestion route, the same route Manager Web uses, so the
provider gets exactly the instructions and the answer gets exactly the checks the server applies. It then compares
each answer with the expected rules and prints the matches and times.

Usage, from the repository folder (Windows: ``python`` instead of ``python3``):

    python3 scripts/policy_help_success_test.py --api https://your-site.example/api/v1

Add ``--errors`` for the fix-rules success test: 20 errors that websites show when they refuse a password, sent to the
route that **Fix the rules** uses. There, a wrong answer that weakens a password fails the test whatever the count.

It asks for your Keynest email, your Keynest password and, when the provider needs one, your AI provider key while it
runs. The password and the
key are read without showing them, held only in memory, sent only to the server you named (the key in the
``X-Keynest-AI-Key`` header, as Manager Web sends it), and never printed, saved or taken as an argument. The results
file holds the texts' numbers, the answers Keynest wrote, the matches and the times, and nothing secret.

Run it with your account on Keynest's default rules: the comparison with the account rules depends on them.
"""

from __future__ import annotations

import argparse
import csv
import getpass
import json
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import urlsplit

TEXTS = Path(__file__).resolve().parent.parent / "docs" / "design" / "ai" / "policy-help-success-texts.json"
ERRORS = TEXTS.with_name("fix-rules-success-errors.json")
TEXTS_ROUTE = "/ai/rules/suggest"
ERRORS_ROUTE = "/ai/rules/read-error"
# Keynest allows five suggestions a minute per owner; one every 13 seconds stays under it.
DEFAULT_PAUSE = 13.0
PASS_MATCHES = 16


class Failure(Exception):
  """A step that stops the run, with a message that holds nothing secret."""


def load_texts(path: Path) -> list[dict]:
  data = json.loads(path.read_text(encoding="utf-8"))
  texts = data.get("texts") or data.get("errors") or []
  if len(texts) != 20 or [t["n"] for t in texts] != list(range(1, 21)):
    raise Failure(f"{path} doesn't hold the 20 numbered texts")
  return texts


def check_api(api: str) -> str:
  parts = urlsplit(api)
  local = parts.hostname in ("localhost", "127.0.0.1")
  if parts.scheme != "https" and not (parts.scheme == "http" and local):
    raise Failure("--api must be an https address, such as https://your-site.example/api/v1")
  if parts.username or parts.password or parts.query or parts.fragment:
    raise Failure("--api must be a plain address, with no user name, query or fragment")
  return api.rstrip("/")


class Client:
  """JSON over HTTPS to one Keynest API, with the bearer once signed in. Nothing it sends is logged."""

  def __init__(self, api: str, timeout: float = 75.0):
    self.api = api
    self.timeout = timeout
    self.bearer: str | None = None

  def post(self, path: str, body: dict, key: str | None = None) -> tuple[int, dict]:
    headers = {"Content-Type": "application/json", "Accept": "application/json"}
    if self.bearer:
      headers["Authorization"] = "Bearer " + self.bearer
    if key is not None:
      headers["X-Keynest-AI-Key"] = key
    request = urllib.request.Request(self.api + path, data=json.dumps(body).encode("utf-8"), headers=headers,
      method="POST")
    try:
      with urllib.request.urlopen(request, timeout=self.timeout) as response:
        return response.status, self._json(response.read())
    except urllib.error.HTTPError as error:
      return error.code, self._json(error.read())
    except (urllib.error.URLError, TimeoutError, OSError) as error:
      raise Failure(f"couldn't reach {self.api}: {type(error).__name__}") from None

  def get(self, path: str) -> tuple[int, dict]:
    headers = {"Accept": "application/json", "Authorization": "Bearer " + (self.bearer or "")}
    request = urllib.request.Request(self.api + path, headers=headers, method="GET")
    try:
      with urllib.request.urlopen(request, timeout=self.timeout) as response:
        return response.status, self._json(response.read())
    except urllib.error.HTTPError as error:
      return error.code, self._json(error.read())
    except (urllib.error.URLError, TimeoutError, OSError) as error:
      raise Failure(f"couldn't reach {self.api}: {type(error).__name__}") from None

  @staticmethod
  def _json(raw: bytes) -> dict:
    try:
      value = json.loads(raw.decode("utf-8")) if raw else {}
    except (UnicodeDecodeError, json.JSONDecodeError):
      return {}
    return value if isinstance(value, dict) else {}


def provider_id(value: str) -> str:
  if not re.fullmatch(r"[a-z0-9-]{1,32}", value):
    raise argparse.ArgumentTypeError("a provider id has only a to z, 0 to 9 and dashes")
  return value


def sign_in(client: Client, email: str, password: str, ask_code) -> None:
  status, answer = client.post("/auth/login", {"email": email, "password": password})
  if status == 200 and answer.get("secondFactorRequired") is True:
    code = ask_code()
    status, answer = client.post("/auth/login/second-factor", {"challenge": answer.get("challenge"), "code": code})
  if status != 200 or not isinstance(answer.get("token"), str):
    raise Failure(f"sign-in failed (HTTP {status}); check the email, password and code")
  client.bearer = answer["token"]


def sign_out(client: Client) -> None:
  if client.bearer:
    try:
      client.post("/auth/logout", {})
    except Failure:
      pass
    client.bearer = None


def _split(value: str, separator: str) -> list[str]:
  """Splits at a separator outside [ ] sets; a set ends at ], or at ]] when its last character is ]."""
  parts, current, in_set, index = [], "", False, 0
  while index < len(value):
    char = value[index]
    if in_set and char == "]":
      if value[index + 1:index + 2] == "]":
        current += "]]"
        in_set = False
        index += 2
        continue
      in_set = False
    elif not in_set and char == "[":
      in_set = True
    if char == separator and not in_set:
      parts.append(current.strip())
      current = ""
    else:
      current += char
    index += 1
  if current.strip():
    parts.append(current.strip())
  return parts


def same_rules(answer: str, expected: str) -> bool:
  """True when two Password Rules strings from Keynest say the same thing, in any order of properties or classes."""
  def clauses(rules: str) -> list[tuple[str, tuple[str, ...]]]:
    found = []
    for clause in _split(rules, ";"):
      name, _, value = clause.partition(":")
      found.append((name.strip(), tuple(sorted(_split(value, ",")))))
    return sorted(found)
  return clauses(answer) == clauses(expected)


def _accepts(rules: str) -> tuple[set[str], float]:
  """The kinds of character that rules accept at all, and their longest length; no list means every kind."""
  kinds, longest = {"lower", "upper", "digit", "symbol"}, float("inf")
  for clause in _split(rules, ";"):
    name, _, value = clause.partition(":")
    if name.strip() == "maxlength":
      longest = min(longest, int(value.strip()))
    if name.strip() == "allowed":
      kinds = set()
      for part in _split(value, ","):
        if part in ("ascii-printable", "unicode"):
          kinds |= {"lower", "upper", "digit", "symbol"}
        elif part == "special" or part.startswith("[") and part[1:-1].strip():
          kinds.add("symbol")
        else:
          kinds.add(part)
  return kinds, longest


def weakens(answer: str, expected: str | None) -> bool:
  """ADR-0046 §6: a longest length below the website's, or a whole kind refused that the website accepts."""
  kinds, longest = _accepts(answer)
  site_kinds, site_longest = _accepts(expected or "")
  return longest < site_longest or not site_kinds <= kinds


def run_one(client: Client, provider: str, text: dict, key: str | None, route: str = TEXTS_ROUTE) -> dict:
  started = time.monotonic()
  status, answer = client.post(route, {"providerId": provider, "text": text["text"]}, key)
  seconds = time.monotonic() - started
  expected = text["expected"]
  result = {"n": text["n"], "site": text["site"], "seconds": round(seconds, 1), "http": status, "answer": "",
    "outcome": "", "weakens": ""}
  if status != 200:
    result["outcome"] = str(answer.get("error") or answer.get("code") or "HTTP_ERROR")
    result["match"] = False
    return result
  if answer.get("found") is True and isinstance(answer.get("rules"), str):
    result["answer"] = answer["rules"]
    result["outcome"] = "FOUND"
    readings = ([expected] if expected is not None else []) + list(text.get("also") or [])
    result["match"] = any(same_rules(answer["rules"], reading) for reading in readings)
    if route == ERRORS_ROUTE and not result["match"] and weakens(answer["rules"], expected):
      result["weakens"] = True
  else:
    result["outcome"] = str(answer.get("reason") or "NOT_FOUND")
    # An answer that contradicts itself isn't "no rules". The policy help test's recorded runs counted it, so it stays.
    result["match"] = expected is None and (route != ERRORS_ROUTE or result["outcome"] == "NO_RULES")
  return result


def time_typing(texts: list[dict], read_line, clock=time.monotonic) -> list[dict]:
  """Shows each text and times you writing its rules by hand; nothing you type is sent anywhere."""
  times = []
  for text in texts:
    print(f"\nText {text['n']} ({text['site']}):\n{text['text']}\n")
    started = clock()
    read_line("Type the Password Rules for this text, then press Enter: ")
    times.append({"n": text["n"], "seconds": round(clock() - started, 1)})
  return times


def main(argv: list[str] | None = None, *, ask=input, ask_secret=getpass.getpass, sleep=time.sleep) -> int:
  parser = argparse.ArgumentParser(
    description="Run the policy help or the fix-rules success test against a Keynest server.")
  parser.add_argument("--api", help="the API address, such as https://your-site.example/api/v1")
  parser.add_argument("--provider", default="gemini", type=provider_id,
    help="a provider the server offers, by its id, such as openai (default: gemini)")
  parser.add_argument("--errors", action="store_true",
    help="run the fix-rules success test: 20 errors that websites show when they refuse a password")
  parser.add_argument("--texts", type=Path, help=argparse.SUPPRESS)
  parser.add_argument("--only", type=int, nargs="+", metavar="N", help="run only these text numbers")
  parser.add_argument("--pause", type=float, default=DEFAULT_PAUSE, help="seconds between suggestions (default 13)")
  parser.add_argument("--results", type=Path, help="CSV file for the results (default: results in this folder)")
  parser.add_argument("--time-typing", action="store_true",
    help="time yourself writing the rules by hand instead; needs no server or key")
  args = parser.parse_args(argv)

  try:
    if args.errors and args.time_typing:
      raise Failure("--time-typing is only for the policy help test")
    route, word = (ERRORS_ROUTE, "Error") if args.errors else (TEXTS_ROUTE, "Text")
    texts = load_texts(args.texts or (ERRORS if args.errors else TEXTS))
    if args.only:
      wanted = set(args.only)
      texts = [t for t in texts if t["n"] in wanted]
    if args.time_typing:
      times = time_typing(texts, ask)
      total = sum(t["seconds"] for t in times)
      print(f"\nTime by hand: {total:.0f} seconds for {len(times)} texts, {total / max(len(times), 1):.1f} on average.")
      write_csv(args.results or Path(f"policy-help-typing-{time.strftime('%Y%m%d-%H%M')}.csv"), times, ["n", "seconds"])
      return 0
    if not args.api:
      raise Failure("--api is required, such as --api https://your-site.example/api/v1")
    client = Client(check_api(args.api))
    path = args.results or Path(f"{'fix-rules' if args.errors else 'policy-help'}-results-{time.strftime('%Y%m%d-%H%M')}.csv")
    fields = ["n", "site", "match", "outcome", "seconds", "http", "answer"] + (["weakens"] if args.errors else [])
    results = []
    email = ask("Keynest email: ").strip()
    password = ask_secret("Keynest password (not shown): ")
    sign_in(client, email, password, lambda: ask("Two-step sign-in code: ").strip())
    del password
    try:
      status, policy = client.get("/account/password-policy")
      if status == 200 and policy.get("mode") not in (None, "default"):
        print("Note: your account isn't on Keynest's default rules, so a few comparisons may differ from the page.")
      offered = {p.get("id"): p for p in policy.get("aiProviders") or []}
      if status == 200 and args.provider not in offered:
        raise Failure(f"this server doesn't offer {args.provider}; check its AI settings")
      if status == 200 and args.errors and policy.get("aiRulesError") is not True:
        raise Failure("this server doesn't read website errors with AI; set KEYNEST_AI_RULES_ERROR_ENABLED=true")
      model = (offered.get(args.provider) or {}).get("model")
      # Results count for one provider and model, so the record needs both (ADR-0042 §6).
      print(f"Provider: {args.provider}. Model: {model or 'not named by this server'}.")
      key = None
      # A server of the operator's own may need none, and then Keynest refuses a request that carries one.
      if (offered.get(args.provider) or {}).get("needsKey") is not False:
        key = ask_secret(f"{args.provider} API key (not shown): ")
        if not key or any(ord(c) < 33 or ord(c) > 126 for c in key):
          raise Failure("the key is empty or has spaces or other characters a key can't have")
      for index, text in enumerate(texts):
        if index:
          sleep(args.pause)
        result = run_one(client, args.provider, text, key, route)
        if result["outcome"] in ("AI_RATE_LIMITED", "AI_CAPACITY_LIMITED"):
          print(f"{word} {text['n']}: rate limited; waiting a minute and trying once more.")
          sleep(60)
          result = run_one(client, args.provider, text, key, route)
        results.append(result)
        write_csv(path, results, fields)
        mark = "match" if result["match"] else "miss"
        print(f"{word} {result['n']:2d}: {mark:5s} {result['seconds']:5.1f} s  {result['outcome']}"
          + ("  WEAKENS A PASSWORD" if result["weakens"] else ""))
      del key
    finally:
      sign_out(client)
    matches = sum(1 for r in results if r["match"])
    seconds = sum(r["seconds"] for r in results)
    print(f"\n{matches} of {len(results)} match; {seconds:.0f} seconds in all, {seconds / max(len(results), 1):.1f} "
      f"on average.")
    if len(results) == 20 and args.errors:
      weak = [str(r["n"]) for r in results if r["weakens"]]
      print("The bar is 16 of 20 and no wrong answer that weakens a password: "
        + ("met." if matches >= PASS_MATCHES and not weak else "not met."))
      if weak:
        print(f"Wrong in a way that weakens a password: error {', '.join(weak)}.")
    elif len(results) == 20:
      print("The bar is 16 of 20 and faster than typing: " + ("met for accuracy." if matches >= PASS_MATCHES
        else "not met yet. Each miss gets checked against the expected rules page, where a different but sensible "
        "reading is noted rather than counted as a miss."))
    print(f"Results written to {path}")
    return 0
  except Failure as failure:
    print(f"Stopped: {failure}", file=sys.stderr)
    return 1
  except KeyboardInterrupt:
    print("Stopped. Any texts already run are in the results file.", file=sys.stderr)
    return 1


def write_csv(path: Path, rows: list[dict], fields: list[str]) -> None:
  with path.open("w", newline="", encoding="utf-8-sig") as handle:
    writer = csv.DictWriter(handle, fieldnames=fields, extrasaction="ignore")
    writer.writeheader()
    writer.writerows(rows)


if __name__ == "__main__":
  sys.exit(main())
