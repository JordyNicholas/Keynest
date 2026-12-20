/* Loaded only by the isolated build fixture; never packaged in the application. */
(async () => {
  const violations = [];
  let remoteScriptBlocked = false;
  let parserInlineBlocked = false;
  document.addEventListener('securitypolicyviolation', event => {
    // The fixture's HTML carries one cross-origin script and one inline script after this probe, both written by the
    // parser (which Trusted Types do not cover); their refusals by script-src are expected, not application violations.
    if (event.effectiveDirective === 'script-src-elem' && event.blockedURI.includes('/_forbidden-script')) { remoteScriptBlocked = true;return; }
    if (event.effectiveDirective === 'script-src-elem' && event.blockedURI === 'inline') { parserInlineBlocked = true;return; }
    violations.push(event.effectiveDirective);
  });
  const pause = () => new Promise(resolve => setTimeout(resolve, 50));
  const wait = async predicate => {
    for (let i = 0; i < 160; i++) { if (predicate()) return;await pause(); }
    throw new Error('fixture timeout');
  };
  const button = (root, text) => [...root.querySelectorAll('button,a')].find(node => node.textContent.trim() === text);
  const require = value => { if (!value) throw new Error('fixture assertion'); };
  let passed = false;
  let stage = 'BOOT';
  try {
    await wait(() => document.querySelector('#generator mat-expansion-panel-header'));
    stage = 'GENERATOR';
    document.querySelector('#generator mat-expansion-panel-header').click();
    await wait(() => document.querySelector('kn-public-generator button'));
    button(document.querySelector('kn-public-generator'), 'Generate password').click();
    await wait(() => document.querySelector('output.password')?.textContent.length === 20);
    stage = 'CHECKER';
    document.querySelector('#check mat-expansion-panel-header').click();
    await wait(() => document.querySelector('#public-check-sample'));
    const input = document.querySelector('#public-check-sample');
    input.value = 'Synthetic sample!42';input.dispatchEvent(new Event('input', { bubbles: true }));
    button(document.querySelector('kn-public-checker'), 'Show password').click();
    await wait(() => input.type === 'text');
    button(document.querySelector('kn-public-checker'), 'Hide password').click();
    await wait(() => input.type === 'password');
    button(document.querySelector('kn-public-checker'), 'Clear sample').click();
    stage = 'DIALOG';
    button(document, 'Sign in').click();
    await wait(() => document.querySelector('[role="dialog"] input'));
    stage = 'OVERLAY_STYLE';
    require(getComputedStyle(document.querySelector('.cdk-overlay-container')).position === 'fixed');
    stage = 'APPLICATION_CSP';
    require(violations.length === 0);
    stage = 'NEGATIVE_PROBES';
    require((await fetch('/_allowed')).ok);
    // Each probe must add its own violation; earlier ones do not count for it.
    const added = async (probe, ...directives) => {
      const before = violations.length;await probe();await pause();
      require(violations.slice(before).some(directive => directives.includes(directive)));
    };
    require(typeof window.trustedTypes?.createPolicy === 'function');
    // ADR-0033 §2: Trusted Types refuse script text from a plain string before the element is even inserted.
    let trustedTypesBlocked = false;
    await added(() => {
      try {
        const inline = document.createElement('script');inline.textContent = 'window.__cspInjected = true';document.head.append(inline);
      } catch { trustedTypesBlocked = true; }
    }, 'require-trusted-types-for');
    // Trusted Types check eval's string first; either refusal shows the policy holds.
    let evalBlocked = false;
    await added(() => { try { new Function('return 1')(); } catch { evalBlocked = true; } }, 'require-trusted-types-for', 'script-src');
    // Only the policy names the build allows may be created.
    let policyBlocked = false;
    await added(() => { try { window.trustedTypes.createPolicy('keynest-probe', {}); } catch { policyBlocked = true; } }, 'trusted-types');
    require(trustedTypesBlocked && evalBlocked && policyBlocked && !window.__cspInjected);
    let connectBlocked = false;
    await added(async () => { try { await fetch(`http://localhost:${location.port}/_forbidden-fetch`); } catch { connectBlocked = true; } }, 'connect-src');
    require(connectBlocked && remoteScriptBlocked && parserInlineBlocked && !window.__cspInjected && !window.__cspParserInline);
    passed = true;
  } catch { /* Only fixed success/failure markers leave this isolated browser. */ }
  finally {
    document.body.replaceChildren(document.createTextNode(passed ? 'KEYNEST_CSP_PASS' : 'KEYNEST_CSP_FAIL_' + stage));
  }
})();
