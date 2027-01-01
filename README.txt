IG Quick Copy v1.10 (Fixed Double-Skip on Suspended + Auto-Skip Can't Find Account / Incorrect Password)
========================================================================================================

Fixes in v1.10:
- Fixed double-skip bug: When "Account Suspended" popup appears, only the suspended ID is skipped (never skips the next ID while waiting for Refresh).
- Auto-detects Instagram "Can't find account" and "Incorrect Password" popups, skips that ID once, taps "Try again", and immediately fills the next ID.
- Fixed username field check so old username is cleanly overwritten after "Try again".
- Uses the same fixed signing key (app/igquickcopy-fixed.jks) -> Direct Update over v1.9 without uninstalling!
- All 11 approved devices preserved in allowed.json.
