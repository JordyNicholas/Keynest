import { captureVerificationFragment, clearVerificationLink, takeVerificationLink, installVerificationFragmentCapture } from './verification-fragment';

import { proofToken } from './verification-test-data';
describe('Verification fragment custody before routing', () => {
  afterEach(() => clearVerificationLink());
  it('removes a fixed-route fragment before giving out one transient copy', () => {
    const token = proofToken();const replaceState = jasmine.createSpy('replaceState');
    expect(captureVerificationFragment({ pathname: '/verify-email', search: '', hash: '#purpose=NEW_ACCOUNT&token=' + token }, { replaceState })).toBeTrue();
    expect(replaceState).toHaveBeenCalledWith(null, '', '/verify-email');
    const link = takeVerificationLink();expect(link?.token === token).toBeTrue();expect(takeVerificationLink()).toBeNull();
    expect(sessionStorage.getItem('keynest.verification')).toBeNull();
  });
  it('refuses duplicate, extra, malformed, missing, query and wrong-route proof without retaining it', () => {
    const token = proofToken();
    for (const hash of ['', '#token=' + token, '#purpose=OTHER&token=' + token,
      '#purpose=NEW_ACCOUNT&token=' + token + '&extra=value', '#purpose=NEW_ACCOUNT&token=' + token + '&token=' + token,
      '#purpose=NEW_ACCOUNT&token=invalid', '#' + 'x'.repeat(300)]) {
      expect(captureVerificationFragment({ pathname: '/verify-email', search: '', hash }, { replaceState: () => {} })).toBeTrue();
      expect(takeVerificationLink()).toBeNull();
    }
    for (const location of [{ pathname: '/vault', search: '', hash: '#purpose=NEW_ACCOUNT&token=' + token },
      { pathname: '/verify-email', search: '?token=invalid', hash: '#purpose=NEW_ACCOUNT&token=' + token }]) {
      captureVerificationFragment(location, { replaceState: () => {} });expect(takeVerificationLink()).toBeNull();
    }
  });
  it('stops bootstrap when history cannot be cleared and never captures a proof', () => {
    const token = proofToken();
    expect(captureVerificationFragment({ pathname: '/verify-email', search: '', hash: '#purpose=NEW_ACCOUNT&token=' + token },
      { replaceState: () => { throw new Error('unavailable'); } })).toBeFalse();
    expect(takeVerificationLink()).toBeNull();
  });
  it('intercepts same-document popstate before later router listeners can observe the proof', () => {
    const previous = location.pathname + location.search + location.hash;
    const observe = jasmine.createSpy('routerListener');
    try {
      history.replaceState(null, '', '/verify-email');expect(installVerificationFragmentCapture()).toBeTrue();
      window.addEventListener('popstate', observe);
      const token = proofToken();history.replaceState(null, '', '/verify-email#purpose=NEW_ACCOUNT&token=' + token);
      window.dispatchEvent(new PopStateEvent('popstate'));
      expect(observe).not.toHaveBeenCalled();expect(location.hash).toBe('');expect(takeVerificationLink()?.token === token).toBeTrue();
    } finally { window.removeEventListener('popstate', observe);history.replaceState(null, '', previous); }
  });
  it('leaves ordinary homepage anchors alone', () => {
    const replaceState = jasmine.createSpy('replaceState');
    captureVerificationFragment({ pathname: '/', search: '', hash: '#how' }, { replaceState });expect(replaceState).not.toHaveBeenCalled();
  });
});
