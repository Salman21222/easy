IG Quick Copy (Floating Popup + Device ID Lock)
===============================================

Configured GitHub Approval File:
- Repo: Salman21222/easy (branch: main)
- File: allowed.json

How to Approve or Block a Device:
1. Open `allowed.json` in your GitHub repository and click the pencil (Edit) icon.
2. Add the user's Device ID under "allowed":
   - Unlimited access:
     "A9F4-82C1-77B0": { "name": "My Phone", "expiry": "forever" }
   - Temporary access (expires after date):
     "B2C3-44D5-99E1": { "name": "Friend", "expiry": "2027-02-15" }
3. Commit changes. The user taps "Verify Again" -> instant unlock!
4. To revoke/block someone, simply delete their Device ID from `allowed.json` and commit.

Tip: If you ever want to use a different GitHub repo, update GITHUB_OWNER and GITHUB_REPO in:
app/src/main/java/com/salmanstudio/igquickcopy/LicenseManager.kt
