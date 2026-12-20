# Changelog

## [Unreleased]

### Added
- Provenance, notice and security documents.
- CI with Gradle wrapper validation.
- Unit tests for confirmation routing.

### Changed
- Build Python is resolved from a Gradle property, an environment variable or PATH.
- Confirmations are no longer disabled when the overlay permission is missing; they are denied.
- `sms` opens the system composer and the user taps Send.

### Removed
- The SEND_SMS permission and silent SMS sending.
- Machine-specific build paths.
