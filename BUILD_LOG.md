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

## v1.66 — 2026-12-30
- Commit: a43547bf4c3c30a497609826b15b173c13a0eec8
- Changes: calendar day selection now opens a modal record window; the window provides the four requested tabs (기념일, 일정, 메모, 근무); solar and lunar dates are displayed side by side in each calendar cell.
- Unit tests: PASS (testDebugUnitTest -PtestApp=true).
- APK build: PASS (assembleDebug -PtestApp=true).
- Package/version verification: PASS — applicationId com.ryoo.easyhealth.test143, versionCode 66, versionName 1.66.
- Test signing: PASS — existing isolated test signing key restored from Actions cache; initial key-generation step skipped; APK certificate verification passed.
- Artifact: Easy-Health-1.66-Test (artifact ID 18211158141), containing Easy-Health-1.66-Test.apk and 설치안내.txt.
- Scope note: this is the isolated test package, separate from the production package and its data. The production signing-key recovery issue recorded in v1.60 remains separate and was not bypassed.

## v1.72 TEST
- Date: 2026-12-30
- Target: OMRON HEM-7140T1 BLE discovery and FE4A GATT connection inspection.
- Changes: recognize FE4A advertisements even when the device name is absent; register the connected device as OMRON HEM-7140T1; expose FE4A characteristic UUIDs/properties in connection status.
- Limitation: measurement-history command/response protocol is not yet verified; SYS/DIA/pulse import is not claimed as complete.
- Package: isolated test application `com.ryoo.easyhealth.test143`; production package/signing identity unchanged.
- Build result: pending GitHub Actions.


## v1.93 — 2027-01-01
- Base commit: e2e2816f08510f3707e3c139e343ca637605118b (Easy Health 1.92).
- Implementation commit: 2224c2c2da2f854bac6efeb7a7746a7b78e1bc63.
- Changes: use Indication for 0x2A35 when supported; inspect and subscribe to custom Omron/CAS GATT characteristics; request Current Time Service synchronization when writable; parse standard Weight Measurement 0x2A9D SFLOAT into kg; log read/write/notify/indicate payloads.
- Existing Contour Plus glucose service path retained.
- Build: GitHub Actions run 53074635422 (run #144), pending at log entry creation.
- Device verification: pending actual HEM-7140T1 and CAS BFA-S12 readings.


## v1.94 — 2027-01-01
- User validation: 1.93 still did not show blood pressure/weight readings in the UI.
- Root cause found in MainActivity: a successfully connected OMRON/scale was added to registered_devices but not enabled_devices; dashboard cards are filtered by both lists.
- Fix: automatically enable and persist OMRON HEM-7140T1 and scale display categories on connection.
- BLE fix: handle Android 13+ onCharacteristicChanged callback with the value payload; correct the standard blood pressure kPa/mmHg flag conversion.
- Version: versionCode 94 / versionName 1.94; isolated test applicationId remains com.ryoo.easyhealth.test143; existing cached test signing key required.
- Build status: triggered by MainActivity source update; awaiting Actions result and artifact verification.
