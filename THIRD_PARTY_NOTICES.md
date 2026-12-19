# Third-party notices and attribution

This file records only notices and dependency metadata observed in the imported source. It is not a complete software bill of materials or a legal determination.

## Bundled Python Freefall package

The package at `app/src/main/python/freefall/` contains an MIT license file. Its text is copied verbatim to the repository-root `NOTICE`. The notice names “Freefall contributors” and copyright year 2026. Its scope must not be assumed to extend to the Kotlin application or unrelated third-party components.

## Dependencies identified in build metadata

The Android build declares the following dependencies. Their versions are recorded here for traceability; individual license texts and the complete transitive dependency license set have not yet been verified.

- OkHttp: `com.squareup.okhttp3:okhttp:4.12.0`
- Shizuku API and provider: `dev.rikka.shizuku:api:13.1.5`, `dev.rikka.shizuku:provider:13.1.5`
- Vosk Android: `com.alphacephei:vosk-android:0.3.75`
- Google ML Kit Chinese text recognition: `com.google.mlkit:text-recognition-chinese:16.0.1`
- Google ML Kit text recognition: `com.google.mlkit:text-recognition:16.0.1`
- JUnit: `junit:junit:4.13.2`
- JSON for JVM tests: `org.json:json:20240303`
- Bundled Python requirements declared in Gradle: Pillow `11.0.0`, websockets `15.0.1`, httpx `0.29.0`.

## Referenced projects and borrowed patterns

The imported README attributes or references implementation patterns to:

- [Freefall](https://github.com/walidboulanouar/freefall)
- [MuseDive](https://github.com/MuseDive)
- [GKD](https://github.com/gkd-kit)
- [colonelpanic8/freefall](https://github.com/colonelpanic8/freefall)
- [xiafanb/freefall-android](https://github.com/xiafanb/freefall-android)

The precise source files, revisions, and applicable license obligations for each borrowed pattern have not been mapped. Do not treat this list as proof that all imported Kotlin code is licensed for redistribution. Complete a file-level provenance and license review before publishing binaries or redistributing code.
