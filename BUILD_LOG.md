# Easy Health Build Log

## v1.60
- Date: 2026-12-02
- Commit: 49313846915687fef8e678df2fef35a6463493ee
- Changes: trapezoidal glucose integration; 90-day window; equal 50/50 influence for recent 30 days and previous 60 days; 12-hour default maximum interval; shared A1c calculation for home and report displays.
- Unit tests: PASS (`testDebugUnitTest`).
- Kotlin compilation: PASS.
- APK build: FAIL at `validateSigningDebug`.
- Failure: `~/.android/debug.keystore` was not found in the GitHub Actions runner.
- Safety: did not generate a replacement signing key because that could prevent the existing phone installation from updating in place.
- Next step: restore the original established signing key, then rebuild. Preserve version 1.60 until a successful build is produced.
- Note: BUILD_GUIDELINES.md was not present in the repository file listing; FEEDBACK.md was reviewed before implementation.
