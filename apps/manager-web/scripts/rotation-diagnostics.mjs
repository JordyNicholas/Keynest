// Disposable browser diagnostics only. Never return DOM, error text or a generated value.
export async function startRotationDiagnostics(page) {
  await page.evaluate(() => {
    const root = () => document.querySelector('kn-vault-update-page');
    const flags = { actionObserved: false, errorObserved: false };
    const observeError = () => {
      flags.errorObserved ||= !!root()?.querySelector('kn-inline-error [role="alert"]');
    };
    const click = event => {
      const action = root()?.querySelector('details.rotation-generator .row button');
      flags.actionObserved ||= event.isTrusted && !!action && event.composedPath().includes(action);
    };
    const observer = new MutationObserver(observeError);
    observer.observe(document.body, { childList: true, subtree: true });
    document.addEventListener('click', click, true);
    observeError();
    window.__fixtureRotationDiagnostics = {
      flags,
      stop: () => { observer.disconnect();document.removeEventListener('click', click, true); },
    };
  });
}

export function rotationOutcome(flags) {
  if (flags?.routePresent !== true) return 'ROUTE_MISSING';
  if (flags?.pageHidden === true) return 'PAGE_HIDDEN';
  if (flags?.inputPresent !== true) return 'INPUT_MISSING';
  if (flags?.expectedValue === true) return 'EXPECTED_VALUE_OBSERVED_AFTER_TIMEOUT';
  if (flags?.errorObserved === true) return 'LOCAL_ERROR_OBSERVED';
  if (flags?.policyLoading === true) return 'POLICY_LOADING';
  if (flags?.generatorOpen !== true) return 'GENERATOR_CLOSED';
  if (flags?.actionObserved !== true) return 'ACTION_NOT_OBSERVED';
  if (flags?.valuePresent === true) return 'UNEXPECTED_VALUE_LENGTH';
  return 'ACTION_WITHOUT_VALUE';
}

export async function rotationDiagnosticOutcome(page) {
  try {
    const flags = await page.evaluate(() => {
      const root = document.querySelector('kn-vault-update-page');
      const input = root?.querySelector('#rotation-password');
      const details = root?.querySelector('details.rotation-generator');
      return {
        routePresent: !!root?.querySelector('#rotation-form'),
        pageHidden: document.hidden,
        inputPresent: !!input,
        expectedValue: input?.value.length === 20,
        valuePresent: !!input?.value,
        generatorOpen: !!details?.open,
        policyLoading: !!details?.querySelector('.generator-content > p[role="status"]'),
        errorObserved: window.__fixtureRotationDiagnostics?.flags.errorObserved === true
          || !!root?.querySelector('kn-inline-error [role="alert"]'),
        actionObserved: window.__fixtureRotationDiagnostics?.flags.actionObserved === true,
      };
    });
    return rotationOutcome(flags);
  } catch { return 'STATE_UNAVAILABLE'; }
}

export async function stopRotationDiagnostics(page) {
  await page.evaluate(() => {
    window.__fixtureRotationDiagnostics?.stop();delete window.__fixtureRotationDiagnostics;
  }).catch(() => {});
}
