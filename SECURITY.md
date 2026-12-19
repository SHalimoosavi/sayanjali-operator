# Security policy

## Project status

This is pre-release research software. It has not undergone an independent security audit. Android accessibility, screen capture, microphone, overlay, Shizuku, and optional root capabilities can expose sensitive information or affect device state.

## Reporting a vulnerability

Please do not publish exploitable details, credentials, personal data, screenshots containing private information, or live API keys in public issues. Contact the repository maintainer privately through GitHub's security advisory/reporting facility where available. If private reporting is unavailable, open a minimal issue asking for a private contact route without including exploit details.

Include the affected revision, Android version/device class, impact, and a minimal reproduction that uses synthetic data. Allow maintainers reasonable time to investigate before public disclosure.

## Safe-use guidance

- Do not test with banking, payment, password-manager, identity, health, or other sensitive apps open.
- Keep the app in `guide` or `dry-run` during initial evaluation; retain confirmations.
- Do not enable root or Shizuku unless a reviewed test specifically requires it.
- Treat screen contents, accessibility nodes, OCR, audio, and model output as untrusted and potentially sensitive.
- Never commit API keys, signing keys, tokens, personal data, or unredacted logs.
- Do not use this software for unattended or irreversible actions.
