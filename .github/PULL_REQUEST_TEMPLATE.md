## Summary

<!-- Briefly describe what this PR changes and why. -->

## Type of Change

- [ ] Bug fix
- [ ] New feature (gated behind `DeveloperFeaturePolicy` if experimental)
- [ ] Provider / attachment compatibility improvement
- [ ] Documentation / CI / repository hygiene
- [ ] Security or database migration fix

## Verification & Honesty Check

Specify exact commands run and whether behavior was verified via unit/Robolectric tests, emulator, or physical hardware:

- [ ] `./gradlew :app:testDebugUnitTest` passed
- [ ] `./gradlew :app:lintDebug` passed
- [ ] `./gradlew :app:assembleDebug` passed
- [ ] Verified on Android Emulator (optional — specify API level)
- [ ] Verified on Physical Device / Live API (optional — specify device/provider; never claim live verification if only mocked)

## Security, Privacy & Architecture Checklist

- [ ] Zero real API keys, bearer tokens, `.jks`/`.keystore` files, `.env`, or `local.properties` included
- [ ] Zero `Log.*` / `println` calls added in `app/src/main/`
- [ ] No API keys or masked previews stored in Room SQLite, `SharedPreferences`, or `BuildConfig`
- [ ] All URL, redirect, and header changes validated via `EndpointValidator`
- [ ] If Room entities changed: `SCHEMA_VERSION` incremented, schema JSON exported, explicit `Migration` + `TrayiDatabaseMigrationTest` added (no destructive fallback)
- [ ] If experimental/dev-only behavior added: registered in `DeveloperFeaturePolicy` with Developer Mode OFF default verified
- [ ] Relevant documentation updated (`README.md`, `docs/*`, `CHANGELOG.md`, etc.)
