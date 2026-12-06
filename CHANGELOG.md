# AlexTool — Changelog

## v1.2.45 (Build 66)

- **Removed the Aincrad key feature completely.** The “Aincred Key” menu entry, the dedicated portal screen, its activity, assets and every line of related code are gone. AlexTool no longer contains the Aincrad/vplink key flow, its ad-step logic, or any of its scripts.

## v1.2.44 (Build 65)

- **Removed every third-party/legacy piece of the key flow.** The config worker (`zxi-file-loader…`), the shared worker token, the `0.js` asset and the hardcoded vplink origin IP are gone. The key system is AlexTool's own and goes through the site's normal browser flow.
- Key retrieval is now fully native: open `aincradmod.com/getkey`, send the same `POST /getkey.data` the page's own “Continue to Step” button sends (using the WebView's cookies), let the ad page run for the ~80 s the provider requires, then reopen the shortlink with the ad page as Referer. The VPLINK gate verifies itself and fills “Get Link” with the reward URL; the app opens that URL and reads the key from Aincrad's completed page.
- The app evaluates only a few tiny read-only snippets (read the page text, the gate link and the displayed key). No click injection, no injected script file, no DOM rewriting, no branding injection into the page.
- If Cloudflare blocks the automatic request, a toast asks you to tap the page's own “Continue to Step” button; the rest of the flow stays automatic.
- The key is shown in a native AlexTool dialog with a Copy button.
- The official `AINCRAD-CLIENT` fallback and all worker references were removed; failures now simply retry the gate.

## v1.2.43 (Build 64)

- **Aincrad getkey now returns a real key.** Root cause: vplink's `/links/go` answers `{"status":"success","url":"#"}` and the gateway stays on `pending`; the key is only released by the destination vplink stored for the shortlink (`aincradmod.com/getkey?token=…`), and only after the ad step has been shown for about a minute.
- The app now resolves that destination through vplink's origin (`eduuniversty` / `firstp` gate metadata, with the reference bypass's multi-hop referer dance) and opens it in the same WebView about 80 seconds after the shortlink appears. Aincrad then renders `completed` and the key.
- Verified end-to-end in a real browser: 35 s/45 s/60 s waits return `anomaly`, 75 s+ returns `completed` with a real `AINCRAD-…` key.
- The shortlink alias is picked up from navigation and from the page's loader state, so the claim timer starts even when the ad navigates away instantly.
- Kept Aincrad's official `AINCRAD-CLIENT` key as the labelled fallback if the ad provider is down.

## v1.2.42 (Build 63)

- Aincrad getkey now behaves like a real browser: `window.open()` (the ad popunder / new-tab steps) opens in its own popup WebView instead of replacing the main Aincrad page, so the shortlink tab is never lost.
- Rewrote `0.js` to be passive: on a fresh page it taps the page's own "Continue to Step" once, then only watches. It no longer fetches or navigates to the config worker's shared token, which Aincrad answered with "An anomaly was detected".
- The key is captured from the live page the moment Aincrad renders it, and the script distinguishes fresh `no_session`, in-progress `pending`, `completed` and `anomaly` states.
- If the getkey ad provider is down (`vplink` currently answers `url:"#"`), the result screen offers Aincrad's official fallback key `AINCRAD-CLIENT` (unlimited devices).
- Removed the spoofed referer on the initial navigation so Cloudflare sees a normal direct visit.

## v1.2.41 (Build 62)

- Aincrad getkey: the script now trusts the token the page already carries and never replaces a fresh session with the worker's shared (often already-used) token, which Aincrad answers with "An anomaly was detected".
- When the getkey ad provider is unavailable, the result screen offers Aincrad's official fallback key `AINCRAD-CLIENT` (unlimited devices) instead of a dead end.
- Hardened key extraction so prose such as "the key is detected automatically" is no longer mistaken for a key.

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
