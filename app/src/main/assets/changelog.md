# AlexTool — Changelog

## v1.2.46 (Build 67)

- Fixed the Split layout's bottom navigation row being squeezed behind the system navigation bar on devices that use 3-button navigation.
- Fixed the preview window's close button being invisible in the light theme.

## v1.2.45 (Build 66)

- Removed an obsolete extra tool along with its menu entry, screen, assets and all related code.

## v1.2.40 – v1.2.44 (Builds 61–65)

- Internal browser and reliability improvements.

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
