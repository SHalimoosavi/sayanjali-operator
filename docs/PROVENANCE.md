# Source provenance

## Purpose

This document records where code in this repository comes from, as evidenced by repository files. It is not legal advice.

## Source snapshot

This repository began as a snapshot of github.com/adra2n/freefall-android at commit d002366. The archive used for the first review had no git history.

## Components and evidence

| Component | Location | What the repository says | Licence evidence |
|---|---|---|---|
| Python brain | app/src/main/python/freefall/ | README.md says it is vendored from upstream Freefall (github.com/walidboulanouar/freefall), synced to upstream main 6557f21, with Android patches in brain/loop.py, brain/prompt.py, commands.py, platforms.py, safety/gate.py, server/session.py. | MIT licence file in that folder, "Copyright (c) 2026 Freefall contributors". |
| Kotlin client | app/src/main/java/run/freefall/android/ | core/Commands.kt says it is ported from upstream Rust clients/core/src/lines.rs. | No licence file covers the Kotlin code. Not verified. |
| Shizuku user service | DeviceControlService.kt | Header comment says the input primitives come from colonelpanic8/freefall (ShizukuControlUserService). | Not verified. |
| Key encryption and log export | README.md | README.md says "borrowed from xiafanb/freefall-android". | Not verified. |
| Accessibility screenshots, IME text commit, interaction touches | README.md | README.md says "borrowed from MuseDive" and "MuseDive-inspired". | Not verified. |
| Keep-alive pattern | README.md | README.md says "GKD-style". | No code attribution found. |
| Pointer pacing | app/src/main/python/freefall/point/dexter.py | Docstring says ported from Dexter's step player. | Not verified. |
| Gradle wrapper scripts | gradlew and gradlew.bat | Apache-2.0 headers in both files. | Apache-2.0 headers are present in both scripts. |

## Licence status

No project-wide licence is granted by this repository yet. The MIT licence in app/src/main/python/freefall/LICENSE applies to that package only. The project's own licence is not yet chosen and depends on verifying the Kotlin code's licence and a Founder decision. Pull requests from outside contributors are not accepted until a licence is chosen.

## Open questions

1. Licence of the Kotlin code in adra2n/freefall-android.
2. Licences of colonelpanic8/freefall, xiafanb/freefall-android and MuseDive.
3. Whether code or only ideas were taken from them.
4. Origin of the Dexter-derived code.
5. The project's own licence (Founder decision).

## Branding note

Freefall, Freehand, run.freefall.android, FREEFALL_* variables and ~/.freefall are inherited identifiers; renaming is planned for a later phase.
