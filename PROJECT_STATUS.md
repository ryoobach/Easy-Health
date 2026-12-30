# Easy Health — Project Status

- Repository: https://github.com/ryoobach/Easy-Health
- Active branch: feature/v1.41-health-schedule-diary
- Current test build: 1.66 (versionCode 66)
- Next test build: 1.67
- Last source/build commit: a43547bf4c3c30a497609826b15b173c13a0eec8
- Latest documentation commit: see branch HEAD.

## Current objective
Maintain the health-recording app and its calendar-based schedule/diary features.

## Confirmed calendar behavior in v1.66
- Solar date and lunar date appear side by side in each calendar day cell.
- Selecting a date opens a modal record-entry window for that date.
- The window has four tabs: 기념일, 일정, 메모, 근무.
- Anniversary, memo, and work entries are persisted by selected date; schedule entries use the existing appointment store and editor.

## Latest build and validation
- GitHub Actions run: https://github.com/ryoobach/Easy-Health/actions/runs/52680472128
- Result: success.
- Unit tests, APK assembly, package/version verification, isolated test-signature verification, and artifact upload: all passed.
- Artifact: Easy-Health-1.66-Test.
- Test application ID: com.ryoo.easyhealth.test143.
- Existing isolated test signing key was restored from Actions cache; no new key was generated.

## Signing and distribution constraint
The test APK is a separate package from production and does not share production app data. The production signing-key recovery issue documented in BUILD_LOG.md v1.60 remains unresolved; never substitute a new key for production updates.

## Next steps
- User installs and tests v1.66 calendar interactions and date-specific record persistence.
- Apply follow-up feedback in v1.67, preserving the current package ID and isolated test signing key for test-app updates.