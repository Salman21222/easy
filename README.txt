IG Quick Copy v1.7 (MIUI/HyperOS Gesture + WebView Button Submit Fix)
=====================================================================

Fixes in v1.7:
- Fixed MIUI/HyperOS dispatchGesture (non-zero micro-stroke path + GestureResultCallback status: OK / Cnc / FAIL)
- Added Android 11+ ACTION_IME_ENTER form submission on Password and 2FA Code fields
- Fixed WebView ACTION_CLICK to target the actual <button>/<a> container without ever clicking the outer WebView
- Measured exact coordinates for "Log in" on "Log in or Sign up" (43% X, below "Open Instagram")
- Removed redundant gesture taps during text filling to eliminate gesture collisions
- All 4 approved devices preserved in allowed.json
