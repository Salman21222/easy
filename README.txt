IG Quick Copy v1.4 (Auto Login Fixed for Coinsta + Instagram WebView)
======================================================================

Fixes in v1.4:
- Deep WebView DOM scanning (depth 85, no parent visibility pruning) so Coinsta & Instagram WebView fields are always detected
- Excludes URL bar & Account Setup inputs from Instagram login form detection
- Verified input filling: Gesture tap + ACTION_SET_TEXT + automatic ACTION_PASTE fallback
- All 4 approved devices preserved in allowed.json
