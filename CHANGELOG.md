# AlexTool — Changelog

## v1.2.40 (Build 61)

- Aincrad getkey: switched to the new `aincradmod.com` gateway after the old `aincradmods.com` domain was suspended.
- Replaced the obfuscated `0.js` with a clean, self-contained key script: resolves the current token URL from the config worker, retries Cloudflare verification, extracts the key from the result page, and handles password/continue gateways.
- Removed the native request interceptor that prevented Cloudflare's managed challenge from completing.

## v1.2.31 (Build 52)

- Security hardening: full code obfuscation enabled (decompiled code is unreadable), anti-debugger protection added, and debug flag disabled in release builds.
- In-app update checker now fully functional (fetches `Stable.json` / `Beta.json` from the repository).

## v1.2.28 (Build 50)

- Fixed "LINK USED" / session reuse error in Link Toolkit: alextrick bypass links now open in one fresh tab without restoring the previous session, keeping the same referer, headers, and session.

## v1.2.27 (Build 49)

- UserScripts dialog theme fixed: input fields now follow the app theme (no more black/white input clash).
- alextrick request headers fixed: `Referer` and `Origin` headers are now sent correctly, matching the original site.

## v1.2.26 (Build 48)

- UserScripts menu entry moved out of Settings and placed directly in the main menu.

## v1.2.25 (Build 47)

- Fixed WebView content overlap: page content is no longer hidden behind the address bar.

## v1.2.24 (Build 46)

- Initial stable release of AlexTool.
