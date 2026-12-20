import { describe, expect, it } from 'vitest';
import { parseManagerAddress } from '../src/settings';

describe('the Manager Web address', () => {
  it('keeps an https address with its path and points at the add form', () => {
    expect(parseManagerAddress(' https://Keynest.Example.com/manager ')).toEqual({
      base: 'https://keynest.example.com/manager/',
      origin: 'https://keynest.example.com',
      addItemUrl: 'https://keynest.example.com/manager/vault/new',
      matchPattern: 'https://keynest.example.com/*',
    });
    expect(parseManagerAddress('http://localhost:4200')).toMatchObject({
      origin: 'http://localhost:4200',
      addItemUrl: 'http://localhost:4200/vault/new',
      matchPattern: 'http://localhost/*',
    });
  });

  it('refuses addresses the companion must not hand rules to', () => {
    for (const raw of ['', 'keynest.example.com', 'http://keynest.example.com', 'http://127.0.0.1:4200', 'https://user:pw@keynest.example.com',
      'https://keynest.example.com/?next=x', 'https://keynest.example.com/#x', 'ftp://keynest.example.com', 'https://[::1]/']) {
      expect(parseManagerAddress(raw), raw).toBeNull();
    }
  });

});
