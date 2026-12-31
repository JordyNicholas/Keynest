# Password tools

## Public homepage

Open **Generate a password** or **Check a password** on the homepage. Generation creates 20-character passwords under the built-in rules using Web Crypto. **Copy** writes the generated value to the clipboard only when requested. The checker evaluates a masked sample locally and indicates checks it cannot confirm. **Show password** and **Hide password** toggle visibility. Samples and generated values stay in the browser, and closing or switching tools clears them. Direct links use `/#generator` and `/#check`.

## Signed-in tools

Open **Tools** in the workspace. **Generate password** lets you adjust length, permitted character types, and an optional keyword within your account policy. **Check password policy** previews rules as you type and can send a sample to the Manager API for a final check. Closing or switching clears temporary values. Direct links use `/tools?tool=generate#generate` and `/tools?tool=check#check`.

For personalized rules, open **Account settings → Password policy** and select the default, the length and blocklist preset (at least 15 characters, your blocked strings, and any common passwords your server's operator listed) or custom rules. Custom rules can limit the allowed characters and the longest run of one character, and the same section downloads or loads a Keynest policy file and copies your rules as site rules. The selection applies to signed-in generation and checking, new Vault items, and replacements. The server also checks rules that depend on a saved username when you save a Vault item. Vault items for websites that publish their own rules use those instead, unless you turn that off in the same section ([Vault items](vault.md#add-edit-rotate-or-delete)). See [policy rules and API behavior](../api/account-password-policy.md).

## Optional AI explanation

If the operator enables the feature, choose **Explain the built-in policy with AI** from the checker or open **Account settings → AI settings → AI setup**. Choose the provider when the server offers two, supply your own key for it, or use one you [saved](account.md#saved-ai-keys), and request the explanation. The provider receives the built-in policy and the request uses the key for authentication. Read [configuration, data handling, and verification limits](../api/policy-explanations.md).

## Check the API connection

Open **Account settings → Troubleshooting → Check API connection**. **Check again** repeats the request. The result shows whether this web app can reach the configured Manager API. Operators can check [database readiness](../operators/runtime.md) separately.
