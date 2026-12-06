/*
 * AlexTool — Aincrad getkey helper.
 *
 * Passive by design: this script never replaces the page's own navigation and
 * never bounces the WebView to the config worker. It only
 *
 *   1. on a fresh getkey page (status "no_session"), taps the page's own
 *      "Continue to Step" button once so the real flow starts,
 *   2. watches the DOM while the user completes the ad/verification step,
 *   3. captures the access key the moment Aincrad renders it, and
 *   4. offers Aincrad's official fallback key if the ad provider is down.
 *
 * The old version navigated to a shared worker token; Aincrad answers that
 * token with "an anomaly was detected", which is exactly what broke the flow.
 */
(function () {
  'use strict';

  if (window.__alexAincradKeyLoaded) return;
  window.__alexAincradKeyLoaded = true;

  var CONFIG = {
    // Aincrad publishes this key in its official Telegram when the getkey ad
    // provider is unavailable ("If you're having trouble obtaining a key").
    fallbackKey: 'AINCRAD-CLIENT',
    brand: 'THE ALEX MODZ',
    telegram: 'https://t.me/alexmodzofc',
    strongKeyRe: /AINCRAD(?:-CLIENT|(?:-[A-Z0-9]{3,}){2,})/i,
    weakKeyRe: /AINCRAD-[A-Z0-9]{8,}/i,
    anomalyRe: /an anomaly\s*\(?\d*\)?\s*was detected|please start over/i,
    continueRe: /^(continue to step|continue|get a free key|start|proceed)$/i,
    watchMs: 180000,
    tickMs: 900
  };

  var state = {
    watchTimer: 0,
    startedAt: 0,
    clickedContinue: false,
    warnedPending: false,
    aliasReported: false,
    networkTapped: false,
    overlay: null,
    key: '',
    toast: null
  };

  /* ---------------------------- extraction ---------------------------- */

  function textOf(value) {
    return String(value == null ? '' : value)
      .replace(/<[^>]*>/g, ' ')
      .replace(/&nbsp;/gi, ' ')
      .replace(/&amp;/gi, '&')
      .replace(/&lt;/gi, '<')
      .replace(/&gt;/gi, '>')
      .replace(/&quot;/gi, '"')
      .replace(/&#39;/gi, "'")
      .replace(/\s+/g, ' ')
      .trim();
  }

  function bodyText() {
    var body = document.body;
    if (!body) return '';
    return body.innerText || body.textContent || '';
  }

  function matchKeyToken(value) {
    var text = textOf(value);
    if (!text) return '';
    var match = text.match(CONFIG.strongKeyRe) || text.match(CONFIG.weakKeyRe);
    return match ? match[0] : '';
  }

  function labelledKey(value) {
    var match = textOf(value).match(
      /(?:your\s*access\s*key|your\s*key|key)\s*(?:is|:|=)\s*([A-Za-z0-9][A-Za-z0-9._:-]{5,80})/i
    );
    if (!match) return '';
    return (/[0-9]/.test(match[1]) || match[1].length >= 12) ? match[1] : '';
  }

  function keyFromValue(value) {
    var text = textOf(value);
    if (!text) return '';
    var match = text.match(CONFIG.strongKeyRe) || text.match(CONFIG.weakKeyRe);
    if (match) return match[0];
    var labelled = labelledKey(text);
    if (labelled) return labelled;
    // A single token (no prose) that contains a digit/separator, or is long.
    if (/^[A-Za-z0-9][A-Za-z0-9._:-]{5,80}$/.test(text) &&
        (/[0-9._:-]/.test(text) || text.length >= 16)) return text;
    return '';
  }

  function extractKey(html) {
    if (!html) return '';

    var codeMatch = String(html).match(/font-mono[^>]*>([\s\S]*?)<\/code>/i);
    if (codeMatch) {
      var fromCode = keyFromValue(codeMatch[1]);
      if (fromCode) return fromCode;
    }

    try {
      var doc = new DOMParser().parseFromString(String(html), 'text/html');
      var nodes = doc.querySelectorAll(
        'code, pre, textarea, [data-key], [data-clipboard-text], input[value], ' +
        '#key, .key, .key-value, .keycode, .key-text, .key-box'
      );
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        var value = el.getAttribute('data-key') ||
          el.getAttribute('data-clipboard-text') ||
          el.value ||
          el.textContent || '';
        var key = keyFromValue(value);
        if (key) return key;
      }
      if (doc.body) {
        var bodyText = doc.body.textContent || '';
        var bodyKey = matchKeyToken(bodyText) || labelledKey(bodyText);
        if (bodyKey) return bodyKey;
      }
    } catch (e) { /* DOMParser is optional */ }

    return matchKeyToken(html);
  }

  // Prefer the live DOM (fast + avoids matching serialized page data).
  function extractFromDom() {
    var nodes = document.querySelectorAll(
      'code, pre, textarea, [data-key], [data-clipboard-text], input[value], ' +
      '#key, .key, .key-value, .keycode, .key-text, .key-box'
    );
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var key = keyFromValue(
        el.getAttribute('data-key') ||
        el.getAttribute('data-clipboard-text') ||
        (el.value != null ? el.value : '') ||
        el.textContent || ''
      );
      if (key) return key;
    }
    return '';
  }

  // Aincrad's React route serialises its loader state as "status","pending".
  function statusOf() {
    var html = document.documentElement ? document.documentElement.innerHTML : '';
    var m = html.match(/\\?"status\\?"\s*,\s*\\?"([a-z_]+)\\?"/);
    if (m) return m[1];
    var body = bodyText();
    if (CONFIG.anomalyRe.test(body)) return 'anomaly';
    if (/step completed|your key has been generated/i.test(body)) return 'completed';
    return '';
  }

  /* ------------------------------- UI ---------------------------------- */

  function overlay() {
    if (state.overlay && document.body && document.body.contains(state.overlay)) return state.overlay;
    if (!document.body) return null;
    var root = document.createElement('div');
    root.id = '__alexAincradOverlay';
    root.setAttribute('style', [
      'position:fixed', 'inset:0', 'z-index:2147483647',
      'background:rgba(4,7,12,.88)', 'display:flex', 'align-items:center',
      'justify-content:center', 'padding:20px',
      'font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif',
      'backdrop-filter:blur(6px)'
    ].join(';'));
    document.body.appendChild(root);
    state.overlay = root;
    return root;
  }

  function cardHtml() {
    return '' +
      '<div style="width:100%;max-width:390px;border-radius:22px;padding:1px;' +
      'background:linear-gradient(145deg,#3d3d3d,#101010 40%,#050505 65%,#383838);' +
      'box-shadow:0 24px 70px rgba(0,0,0,.75)">' +
      '<div id="__alexAincradCard" style="border-radius:21px;background:#0b0e14;' +
      'padding:26px 22px;color:#eef2ff;text-align:center"></div></div>';
  }

  function resetCard() {
    var root = overlay();
    if (!root) return null;
    root.innerHTML = cardHtml();
    return root.querySelector('#__alexAincradCard');
  }

  function closeOverlay() {
    if (state.overlay && state.overlay.parentNode) state.overlay.parentNode.removeChild(state.overlay);
    state.overlay = null;
  }

  function button(label, id) {
    return '<button id="' + id + '" style="display:block;width:100%;margin-top:10px;' +
      'border:0;border-radius:12px;padding:13px 16px;font-size:15px;font-weight:700;' +
      'cursor:pointer;background:#2563eb;color:#fff">' + label + '</button>';
  }

  function showToast(message) {
    if (!document.body) return;
    if (state.toast && state.toast.parentNode) state.toast.parentNode.removeChild(state.toast);
    var el = document.createElement('div');
    el.setAttribute('style', [
      'position:fixed', 'left:12px', 'right:12px', 'bottom:18px', 'z-index:2147483646',
      'background:rgba(11,14,20,.94)', 'color:#dbe7ff', 'border:1px solid #1e2a44',
      'border-radius:12px', 'padding:10px 14px', 'font-size:13px', 'line-height:1.35',
      'font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif',
      'text-align:center', 'pointer-events:none', 'box-shadow:0 10px 30px rgba(0,0,0,.55)'
    ].join(';'));
    el.textContent = message;
    document.body.appendChild(el);
    state.toast = el;
    setTimeout(function () {
      if (el.parentNode) el.parentNode.removeChild(el);
      if (state.toast === el) state.toast = null;
    }, 6000);
  }

  function formatExpiry() {
    try {
      return new Date(Date.now() + 24 * 60 * 60 * 1000).toLocaleString('en-GB', {
        timeZone: 'Asia/Dhaka',
        day: '2-digit', month: '2-digit', year: 'numeric',
        hour: '2-digit', minute: '2-digit'
      }) + ' (BD Time)';
    } catch (e) {
      return '24 hours';
    }
  }

  function copyKey(key) {
    function fallback() {
      try {
        var input = document.createElement('textarea');
        input.value = key;
        input.style.position = 'fixed';
        input.style.opacity = '0';
        document.body.appendChild(input);
        input.select();
        document.execCommand('copy');
        document.body.removeChild(input);
        return true;
      } catch (e) { return false; }
    }
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(key).catch(fallback);
    } else {
      fallback();
    }
  }

  function showKey(key, meta) {
    if (!key) return;
    var isFallback = !!(meta && meta.fallback);
    state.key = key;
    if (state.watchTimer) { clearInterval(state.watchTimer); state.watchTimer = 0; }

    var card = resetCard();
    if (!card) return;
    card.innerHTML = '' +
      '<div style="font-size:34px;line-height:1;margin-bottom:12px">🔑</div>' +
      '<div style="font-size:12px;letter-spacing:.18em;color:#7dd3fc;font-weight:700">' +
      CONFIG.brand + '</div>' +
      '<h2 style="margin:10px 0 6px;font-size:22px">' +
      (isFallback ? 'Official key' : 'Key received') + '</h2>' +
      '<p style="margin:0;color:#9aa7bd;font-size:14px">' +
      (isFallback
        ? 'The getkey ad service is down. This is Aincrad\'s official fallback key (unlimited devices).'
        : 'Copy the key and enter it in Aincrad.') + '</p>' +
      '<div style="margin:18px 0 8px;padding:14px 12px;border-radius:12px;' +
      'background:#05070c;border:1px solid #1e2a44;font-family:ui-monospace,SFMono-Regular,Menlo,monospace;' +
      'font-size:17px;font-weight:700;color:#7dd3fc;word-break:break-all">' +
      String(key).replace(/[<>&]/g, '') + '</div>' +
      '<div style="color:#7c8aa5;font-size:12px;margin-bottom:14px">' +
      (isFallback ? 'Unlimited devices · no expiry' : 'Expires ' + formatExpiry()) + '</div>' +
      button('Copy key', '__alexCopy') +
      button('Close', '__alexClose') +
      '<p style="margin:14px 0 0;color:#64748b;font-size:12px">Telegram: ' +
      '<a href="' + CONFIG.telegram + '" target="_blank" rel="noopener" ' +
      'style="color:#38bdf8;text-decoration:none">@alexmodzofc</a></p>';

    card.querySelector('#__alexCopy').onclick = function () {
      copyKey(key);
      this.textContent = 'Copied ✓';
      this.style.background = '#059669';
    };
    card.querySelector('#__alexClose').onclick = closeOverlay;
  }

  function showError(title, message, withFallback, retry) {
    var card = resetCard();
    if (!card) return;
    card.innerHTML = '' +
      '<div style="font-size:34px;line-height:1;margin-bottom:12px">⚠️</div>' +
      '<div style="font-size:12px;letter-spacing:.18em;color:#7dd3fc;font-weight:700">' +
      CONFIG.brand + '</div>' +
      '<h2 style="margin:10px 0 6px;font-size:22px">' + title + '</h2>' +
      '<p style="margin:0;color:#9aa7bd;font-size:14px">' + message + '</p>' +
      (retry ? button('Retry', '__alexRetry') : '') +
      (withFallback ? button('Use official key', '__alexFallback') : '') +
      button('Close', '__alexClose');
    if (retry) {
      card.querySelector('#__alexRetry').onclick = function () {
        closeOverlay();
        state.startedAt = Date.now();
        state.clickedContinue = false;
        state.warnedPending = false;
        start();
      };
    }
    if (withFallback) {
      card.querySelector('#__alexFallback').onclick = function () {
        showKey(CONFIG.fallbackKey, { fallback: true });
      };
    }
    card.querySelector('#__alexClose').onclick = closeOverlay;
  }

  /* ------------------------------ flow -------------------------------- */

  function findContinueButton() {
    var nodes = document.querySelectorAll('button, a, [role="button"]');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var label = textOf(el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || '');
      if (!CONFIG.continueRe.test(label)) continue;
      if (el.disabled || el.getAttribute('aria-disabled') === 'true') continue;
      if (typeof el.getClientRects === 'function' && el.getClientRects().length === 0) continue;
      return el;
    }
    return null;
  }

  // Aincrad's loader state contains the shortlink it created. Handing the
  // alias to the native layer lets it prepare the claim URL after the ad
  // window that Aincrad expects has elapsed.
  function reportAliasFrom(text) {
    if (state.aliasReported || !text) return;
    var match = String(text).match(/vplink\.in(?:\\?\/)([A-Za-z0-9_-]{3,40})/);
    if (!match) return;
    state.aliasReported = true;
    try {
      if (window.__AlexBridge && typeof window.__AlexBridge.alias === 'function') {
        window.__AlexBridge.alias(match[1]);
      }
    } catch (e) { /* bridge is optional outside the app */ }
  }

  function reportAlias() {
    if (state.aliasReported) return;
    var html = document.documentElement ? document.documentElement.innerHTML : '';
    reportAliasFrom(html);
  }

  // The shortlink is created by a fetch to /getkey.data; watch its response so
  // the claim timer starts even if the page navigates away immediately.
  function tapNetwork() {
    if (state.networkTapped) return;
    state.networkTapped = true;

    var originalFetch = window.fetch;
    if (typeof originalFetch === 'function') {
      window.fetch = function () {
        var promise = originalFetch.apply(this, arguments);
        try {
          promise.then(function (response) {
            try {
              if (response && response.clone && /getkey\.data/.test(response.url || '')) {
                response.clone().text().then(reportAliasFrom).catch(function () {});
              }
            } catch (e) { /* ignore */ }
          }).catch(function () {});
        } catch (e) { /* ignore */ }
        return promise;
      };
    }

    try {
      var open = XMLHttpRequest.prototype.open;
      var send = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.open = function (method, url) {
        this.__alexUrl = url;
        return open.apply(this, arguments);
      };
      XMLHttpRequest.prototype.send = function () {
        var xhr = this;
        xhr.addEventListener('load', function () {
          try {
            if (/getkey\.data/.test(xhr.__alexUrl || '')) reportAliasFrom(xhr.responseText);
          } catch (e) { /* ignore */ }
        });
        return send.apply(this, arguments);
      };
    } catch (e) { /* XMLHttpRequest is optional */ }
  }

  function tick() {
    var key = extractFromDom();
    if (key) { showKey(key); return; }

    reportAlias();

    if (CONFIG.anomalyRe.test(bodyText())) {
      if (state.watchTimer) { clearInterval(state.watchTimer); state.watchTimer = 0; }
      showError(
        'Key service unavailable',
        'Aincrad rejected this session ("an anomaly was detected"). ' +
        'The getkey ad provider is down, so use Aincrad\'s official fallback key.',
        true, true
      );
      return;
    }

    var status = statusOf();

    if (status === 'no_session' && !state.clickedContinue) {
      var btn = findContinueButton();
      if (btn) {
        state.clickedContinue = true;
        setTimeout(function () { try { btn.click(); } catch (e) {} }, 1200);
      }
    } else if (status === 'pending' && !state.warnedPending) {
      state.warnedPending = true;
      showToast('Preparing your key — this takes about a minute.');
    }

    if (Date.now() - state.startedAt > CONFIG.watchMs) {
      if (state.watchTimer) { clearInterval(state.watchTimer); state.watchTimer = 0; }
      showError(
        'Key not found',
        'The key did not appear yet. Complete the ad/verification step, or use ' +
        'Aincrad\'s official fallback key.',
        true, true
      );
    }
  }

  function start() {
    if (state.watchTimer) { clearInterval(state.watchTimer); state.watchTimer = 0; }
    state.startedAt = state.startedAt || Date.now();

    // If the page already renders a key, show it immediately.
    var key = extractFromDom();
    if (key) { showKey(key); return; }

    tapNetwork();

    // Worker host fallback: follow the plain-text URL once.
    var host = String(location.host || '').toLowerCase();
    if (host === 'zxi-file-loader.ah4734536.workers.dev') {
      var text = bodyText();
      var m = text.match(/https?:\/\/[^\s"'<>]+/);
      if (m) { location.href = m[0]; return; }
    }

    // Do we already have a terminal state?
    reportAlias();
    var status = statusOf();
    if (status === 'anomaly') {
      showError(
        'Key service unavailable',
        'Aincrad rejected this session ("an anomaly was detected"). ' +
        'Use Aincrad\'s official fallback key.',
        true, true
      );
      return;
    }
    if (status === 'pending') {
      showToast('Preparing your key — this takes about a minute.');
      state.warnedPending = true;
    }
    if (status === 'no_session') {
      var btn = findContinueButton();
      if (btn) {
        state.clickedContinue = true;
        setTimeout(function () { try { btn.click(); } catch (e) {} }, 1500);
      }
    }

    state.watchTimer = setInterval(tick, CONFIG.tickMs);
  }

  window.__alexAincradKey = {
    run: function () { closeOverlay(); state.startedAt = Date.now(); state.clickedContinue = false; state.warnedPending = false; state.aliasReported = false; start(); },
    extractKey: extractKey,
    showKey: showKey,
    status: statusOf,
    version: '2.2.0'
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start);
  } else {
    start();
  }
})();
