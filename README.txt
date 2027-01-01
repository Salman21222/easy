IG Quick Copy v1.5 (Fixed Instagram "Log in or sign up" Screen Tap)
===================================================================

Fixes in v1.5:
- Fixed tap offset on Instagram splash screen ("Log in or sign up"): uses smallest matching node + center tap + progressive gesture fallbacks
- Uses smallest-area matching for all WebView buttons (Log in, Continue, Not now) and alternates ACTION_CLICK / real gesture taps on retry
- Cleaner single-tap WebView input focus before SET_TEXT + PASTE fallback
- Auto-dismisses Instagram "Save your login info?" -> "Not now"
- All 4 approved devices preserved in allowed.json
