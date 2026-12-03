import { appConfig } from '../app.config';
import { SESSION_TRANSPORT, sessionTransportOf } from '.';

describe('Session transport selection (#413)', () => {
  it('selects browser cookies only for the exact build value', () => {
    expect(sessionTransportOf('browser-cookie')).toBe('browser-cookie');
    for (const value of ['bearer', '', undefined, null, 'BROWSER-COOKIE', 'browser-cookie ', 'cookie', true])
      expect(sessionTransportOf(value)).withContext(String(value)).toBe('bearer');
  });

  it('wires the bearer transport into the development application', () => {
    const provider = appConfig.providers.find(entry => (entry as { provide?: unknown }).provide === SESSION_TRANSPORT);
    expect((provider as { useValue?: unknown } | undefined)?.useValue).toBe('bearer');
  });
});
