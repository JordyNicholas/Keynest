import assert from 'node:assert/strict';
import test from 'node:test';
import { rotationOutcome, rotationDiagnosticOutcome, stopRotationDiagnostics } from './rotation-diagnostics.mjs';

const ready = { routePresent: true, inputPresent: true, generatorOpen: true, actionObserved: true };
for (const [patch, outcome] of [
  [{ routePresent: false }, 'ROUTE_MISSING'],
  [{ pageHidden: true }, 'PAGE_HIDDEN'],
  [{ inputPresent: false }, 'INPUT_MISSING'],
  [{ expectedValue: true }, 'EXPECTED_VALUE_OBSERVED_AFTER_TIMEOUT'],
  [{ errorObserved: true }, 'LOCAL_ERROR_OBSERVED'],
  [{ policyLoading: true }, 'POLICY_LOADING'],
  [{ generatorOpen: false }, 'GENERATOR_CLOSED'],
  [{ actionObserved: false }, 'ACTION_NOT_OBSERVED'],
  [{ valuePresent: true }, 'UNEXPECTED_VALUE_LENGTH'],
  [{}, 'ACTION_WITHOUT_VALUE'],
]) {
  test(`rotation observation reports only ${outcome}`, () => {
    assert.equal(rotationOutcome({ ...ready, ...patch }), outcome);
  });
}

test('unexpected payload fields and truthy strings never become diagnostic output or true flags', async () => {
  const payload = { ...ready, password: 'private-fixture-value', body: 'private-fixture-body',
    pageHidden: 'private-fixture-value', expectedValue: 'private-fixture-value', errorObserved: 'private-fixture-value' };
  const result = await rotationDiagnosticOutcome({ evaluate: async () => payload });
  assert.equal(result, 'ACTION_WITHOUT_VALUE');
  assert.ok(!JSON.stringify(result).includes('private-fixture'));
});

test('unavailable or closed pages produce a fixed category and cleanup cannot replace the primary failure', async () => {
  const page = { evaluate: async () => { throw new Error('private-fixture-error'); } };
  assert.equal(await rotationDiagnosticOutcome(page), 'STATE_UNAVAILABLE');
  await stopRotationDiagnostics(page);
});
