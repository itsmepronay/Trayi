# Security Policy

## Overview

**Trayi** is a local-first, Bring-Your-Own-Key (BYOK) Android AI client. Security architecture details, cryptographic vault boundaries, endpoint/redirect validation, and attachment processing guards are documented in [`docs/SECURITY.md`](docs/SECURITY.md).

---

## Supported Versions

Because Trayi is currently pre-release / pre-Play-Store distribution (`versionCode = 1`, `versionName = "1.0"`), security fixes are applied directly to the `main` branch.

| Target | Supported |
| --- | --- |
| `main` branch (latest) | Yes |
| Older commits / tags | No |

---

## Reporting a Vulnerability (Private Disclosure)

**Please do NOT open a public GitHub Issue, Pull Request, or Discussion for security vulnerabilities, suspected credential leaks, or exploitable bugs.**

### Current Reporting Channel Status (**MAINTAINER ACTION REQUIRED**)
- **GitHub Private Vulnerability Reporting:** Not yet verified enabled on `https://github.com/itsmepronay/Trayi` (`Repository Settings → Code security and analysis → Private vulnerability reporting`).
- **Dedicated Security Contact Email:** Not yet configured in the repository.

> **Maintainer action required before promoting public security intake:** Enable **GitHub Private Vulnerability Reporting** in repository settings and/or publish a monitored security contact address here so reporters have a verified private channel.

Until a private reporting channel is confirmed above:
1. Do **not** post exploit details, PoCs, private keys, or live API tokens in any public issue or PR.
2. You may open a **non-sensitive** issue requesting that the maintainer enable GitHub Private Vulnerability Reporting (without describing the vulnerability itself).

### What to Include in a Private Report
Once a private channel is available, please include:
- Affected component or file path (e.g., `EncryptedCredentialVault`, `EndpointValidator`, `SafeZipReader`, provider adapter, or build configuration).
- Minimal reproduction steps or proof-of-concept using synthetic test values only.
- Potential security impact and suggested remediation (if known).

---

## Secret Hygiene & Scope Reminders

- **Never include real API keys, bearer tokens, `.jks`/`.keystore` files, or private user transcripts** in issues, bug reports, screenshots, or pull requests.
- Trayi stores user API keys locally using Android Keystore AES-256-GCM inside `context.noBackupFilesDir`. Client-side encryption protects against casual and offline storage inspection, but no client-side vault can guarantee immunity on a rooted or runtime-compromised Android device.
- Prompts and attachments sent to external AI providers travel directly from the user's device to that provider under the provider's own privacy policy and terms.
