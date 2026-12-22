const prompts = {
  delete: 'Move this vault item to Recently deleted? You can recover it there for 30 days, or for the time your Keynest installation sets.',
  'replace-password': 'Replace the saved password for this vault item? Confirm after changing it at the account website.',
  'replace-secret': 'Replace the saved secret for this vault item? Confirm after switching to the new one where it is used.',
  'replace-codes': 'Replace the whole list of recovery codes for this vault item? Confirm after the website has issued the new codes.',
  'use-code': 'Mark this recovery code as used? Keynest removes it from the saved list.',
} as const;

export function confirmVaultChange(action: keyof typeof prompts): boolean {
  return window.confirm(prompts[action]);
}
