/**
 * Passkeys in the browser (ADR-0034 §7): the options the API returns are the WebAuthn JSON forms
 * (`PublicKeyCredentialCreationOptionsJSON`, `PublicKeyCredentialRequestOptionsJSON`), and the API takes the JSON of
 * `PublicKeyCredential.toJSON()` as one string. The browser's own JSON helpers are used where it has them; a small
 * encoder covers the rest. Nothing here is stored: a response is sent once and dropped.
 */

import { DestroyRef, Injectable } from '@angular/core';

/** Why no passkey response came back. Only `failed` is worth an error; the owner chose `cancelled`. */
export type PasskeyOutcome = { outcome: 'done'; credential: string } | { outcome: 'cancelled' }
  | { outcome: 'unsupported' } | { outcome: 'failed' };

/** Shown when the browser has no WebAuthn at all. */
export const PASSKEY_UNSUPPORTED = 'This browser cannot use passkeys. Use the code from your authenticator app or a recovery code.';

/** Shown where Passkey required is on, so a code from the app would be refused, and the browser has no WebAuthn. */
export const PASSKEY_REQUIRED_UNSUPPORTED =
  'Passkey required is on, and this browser cannot use passkeys. Use a recovery code, or a browser that supports passkeys.';

/** What to say when `/browser/passkey-check` gave no options. A stale page's CSRF value is refreshed for the next try. */
export function checkRefusal(check: { outcome: string; status?: number; error?: string },
  sessions: { refreshPresentation(): Promise<unknown> }, none: string): string {
  if (check.outcome !== 'refused') return 'Keynest did not answer. Try again.';
  if (check.status === 409) return check.error === 'browser_passkey_none' ? none : 'Your session changed. Try again.';
  if (check.status === 404) return 'Passkeys are not available on this Keynest server.';
  if (check.status === 401) return 'Your session expired. Sign in again.';
  if (check.status === 403 && typeof check.error === 'string' && check.error.startsWith('browser_csrf')) {
    void sessions.refreshPresentation();
    return 'This request was refused because the page was out of date. Try again.';
  }
  return 'Keynest did not answer. Try again.';
}

export function passkeysSupported(): boolean {
  return typeof window !== 'undefined' && typeof window.PublicKeyCredential === 'function'
    && typeof navigator !== 'undefined' && !!navigator.credentials;
}

/**
 * Asks the browser for a passkey for request options from the API (sign-in, unlock, or another step). Aborting `signal`
 * closes the browser's prompt.
 */
export async function getPasskey(options: unknown, signal?: AbortSignal): Promise<PasskeyOutcome> {
  if (!passkeysSupported()) return { outcome: 'unsupported' };
  let publicKey: PublicKeyCredentialRequestOptions;
  try {
    publicKey = requestOptions(options);
  } catch {
    return { outcome: 'failed' };
  }
  return ceremony(() => navigator.credentials.get({ publicKey, signal }));
}

/** Asks the browser to make a passkey for creation options from the API. Aborting `signal` closes the prompt. */
export async function createPasskey(options: unknown, signal?: AbortSignal): Promise<PasskeyOutcome> {
  if (!passkeysSupported()) return { outcome: 'unsupported' };
  let publicKey: PublicKeyCredentialCreationOptions;
  try {
    publicKey = creationOptions(options);
  } catch {
    return { outcome: 'failed' };
  }
  return ceremony(() => navigator.credentials.create({ publicKey, signal }));
}

async function ceremony(run: () => Promise<Credential | null>): Promise<PasskeyOutcome> {
  try {
    const credential = await run();
    if (!(credential instanceof PublicKeyCredential)) return { outcome: 'failed' };
    return { outcome: 'done', credential: JSON.stringify(credentialJson(credential)) };
  } catch (failure) {
    // The owner closed the browser's prompt, it timed out, or no passkey for this site was there.
    const name = (failure as { name?: unknown } | null)?.name;
    return name === 'NotAllowedError' || name === 'AbortError' ? { outcome: 'cancelled' } : { outcome: 'failed' };
  }
}

type JsonOptions = Record<string, unknown>;
type StaticJson = {
  parseRequestOptionsFromJSON?: (options: unknown) => PublicKeyCredentialRequestOptions;
  parseCreationOptionsFromJSON?: (options: unknown) => PublicKeyCredentialCreationOptions;
};

export function requestOptions(options: unknown): PublicKeyCredentialRequestOptions {
  const json = object(options);
  const helper = (PublicKeyCredential as unknown as StaticJson).parseRequestOptionsFromJSON;
  if (typeof helper === 'function') return helper.call(PublicKeyCredential, json);
  return {
    challenge: decode(json['challenge']),
    timeout: typeof json['timeout'] === 'number' ? json['timeout'] : undefined,
    rpId: typeof json['rpId'] === 'string' ? json['rpId'] : undefined,
    allowCredentials: descriptors(json['allowCredentials']),
    userVerification: json['userVerification'] as UserVerificationRequirement | undefined,
  };
}

export function creationOptions(options: unknown): PublicKeyCredentialCreationOptions {
  const json = object(options);
  const helper = (PublicKeyCredential as unknown as StaticJson).parseCreationOptionsFromJSON;
  if (typeof helper === 'function') return helper.call(PublicKeyCredential, json);
  const user = object(json['user']);
  const rp = object(json['rp']);
  return {
    challenge: decode(json['challenge']),
    rp: { id: typeof rp['id'] === 'string' ? rp['id'] : undefined, name: String(rp['name'] ?? 'Keynest') },
    user: { id: decode(user['id']), name: String(user['name'] ?? ''), displayName: String(user['displayName'] ?? '') },
    pubKeyCredParams: Array.isArray(json['pubKeyCredParams'])
      ? (json['pubKeyCredParams'] as { alg: number }[]).map(parameter => ({ type: 'public-key' as const, alg: Number(parameter.alg) }))
      : [],
    timeout: typeof json['timeout'] === 'number' ? json['timeout'] : undefined,
    excludeCredentials: descriptors(json['excludeCredentials']),
    authenticatorSelection: json['authenticatorSelection'] as AuthenticatorSelectionCriteria | undefined,
    attestation: 'none',
  };
}

function descriptors(value: unknown): PublicKeyCredentialDescriptor[] {
  if (!Array.isArray(value)) return [];
  return value.map(item => {
    const descriptor = object(item);
    return {
      type: 'public-key' as const, id: decode(descriptor['id']),
      transports: Array.isArray(descriptor['transports']) ? descriptor['transports'] as AuthenticatorTransport[] : undefined,
    };
  });
}

/** `PublicKeyCredential.toJSON()` where the browser has it, otherwise the same shape by hand. */
export function credentialJson(credential: PublicKeyCredential): unknown {
  const own = (credential as unknown as { toJSON?: () => unknown }).toJSON;
  if (typeof own === 'function') return own.call(credential);
  const response = credential.response as AuthenticatorResponse & Partial<AuthenticatorAttestationResponse & AuthenticatorAssertionResponse>;
  const body: Record<string, unknown> = { clientDataJSON: encode(response.clientDataJSON) };
  if (response.attestationObject) {
    body['attestationObject'] = encode(response.attestationObject);
    const transports = typeof response.getTransports === 'function' ? response.getTransports() : [];
    body['transports'] = transports;
  } else {
    if (response.authenticatorData) body['authenticatorData'] = encode(response.authenticatorData);
    if (response.signature) body['signature'] = encode(response.signature);
    if (response.userHandle) body['userHandle'] = encode(response.userHandle);
  }
  return {
    id: credential.id, rawId: encode(credential.rawId), type: credential.type, response: body,
    clientExtensionResults: {}, authenticatorAttachment: credential.authenticatorAttachment ?? undefined,
  };
}

function object(value: unknown): JsonOptions {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) throw new TypeError('options');
  return value as JsonOptions;
}

export function decode(value: unknown): ArrayBuffer {
  if (typeof value !== 'string' || !/^[A-Za-z0-9_-]*$/.test(value)) throw new TypeError('base64url');
  const base64 = value.replace(/-/g, '+').replace(/_/g, '/').padEnd(Math.ceil(value.length / 4) * 4, '=');
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let index = 0; index < binary.length; index++) bytes[index] = binary.charCodeAt(index);
  return bytes.buffer;
}

export function encode(value: ArrayBuffer | ArrayBufferView): string {
  const bytes = value instanceof ArrayBuffer ? new Uint8Array(value) : new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/**
 * The browser's passkey prompts as a service, so components can be tested with a stand-in authenticator. The prompt
 * belongs to the page or dialog that asked for it: when `owner` is destroyed, the prompt closes too.
 */
@Injectable({ providedIn: 'root' })
export class Passkeys {
  supported(): boolean { return passkeysSupported(); }
  get(options: unknown, owner: DestroyRef): Promise<PasskeyOutcome> { return whileAlive(owner, signal => getPasskey(options, signal)); }
  create(options: unknown, owner: DestroyRef): Promise<PasskeyOutcome> { return whileAlive(owner, signal => createPasskey(options, signal)); }
}

async function whileAlive(owner: DestroyRef, run: (signal: AbortSignal) => Promise<PasskeyOutcome>): Promise<PasskeyOutcome> {
  if (owner.destroyed) return { outcome: 'cancelled' };
  const prompt = new AbortController();
  const release = owner.onDestroy(() => prompt.abort());
  try { return await run(prompt.signal); } finally { if (!owner.destroyed) release(); }
}
