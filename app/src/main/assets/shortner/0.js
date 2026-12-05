/*
 * AlexTool — Aincrad getkey helper (self-contained, no external runtime).
 *
 * Flow (reverse-engineered from the working v1.2.x extension):
 *   1. Ask the remote config worker for the current getkey URL.
 *   2. Open/fetch that URL with the page's own Cloudflare clearance.
 *   3. Read the key from the result page (font-mono <code> block or an
 *      AINCRAD-… token) and present it with a copy button.
 *
 * The script is deliberately defensive: the gateway changes domains and
 * ad providers often, so every step has a retry/fallback path.
 */
(function () {
  'use strict';

  if (window.__alexAincradKeyLoaded) return;
  window.__alexAincradKeyLoaded = true;

  var CONFIG = {
    worker: 'https://zxi-file-loader.ah4734536.workers.dev?file=zxi.txt&key=Hey&user=2',
    // Old page rendered the key inside <code class="… font-mono …">.
    codeKeyRe: /font-mono[^>]*>([\s\S]*?)<\/code>/i,
    // AINCRAD-XXXX-XXXX style key, with a long single-token fallback.
    strongKeyRe: /AINCRAD(?:-CLIENT|(?:-[A-Z0-9]{3,}){2,})/i,
    weakKeyRe: /AINCRAD-[A-Z0-9]{8,}/i,
    challengeRe: /just a moment|performing security verification|enable javascript and cookies|attention required/i,
    // Aincrad publishes this key in its own Telegram when the getkey ad
    // provider is unavailable ("If you're having trouble obtaining a key").
    fallbackKey: 'AINCRAD-CLIENT',
    anomalyRe: /an anomaly\s*\(?\d*\)?\s*was detected|please start over/i,
    telegram: 'https://t.me/alexmodzofc',
    brand: 'THE ALEX MODZ',
    retryDelay: 2000,
    challengeWait: 45000,
    domWatchMs: 120000
  };

  var KEY_NAMESPACE = '__alexAincradKey';
  var state = {
    running: false,
    retryTimer: 0,
    domTimer: 0,
    overlay: null,
    key: '',
    lastClickEl: null,
    lastClickAt: 0,
    lastPasswordSubmit: 0,
    toast: null
  };

  function sleep(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
  }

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

  // Match only the known AINCRAD token shapes (safe for whole-page scans).
  function matchKeyToken(value) {
    var text = textOf(value);
    if (!text) return '';
    var match = text.match(CONFIG.strongKeyRe) || text.match(CONFIG.weakKeyRe);
    return match ? match[0] : '';
  }

  // Extract from a focused element (code block, data-key, input value). Ad
  // providers change the key format, so a single clean token is accepted even
  // when it does not look like AINCRAD-XXXX; page-wide scans stay stricter.
  function labelledKey(value) {
    var match = textOf(value).match(
      /(?:your\s*key|key)\s*(?:is|:|=)\s*([A-Za-z0-9][A-Za-z0-9._:-]{5,80})/i
    );
    if (!match) return '';
    // Ignore prose such as "the key is detected automatically": a real key
    // contains a digit or is long enough to be unambiguous.
    return (/[0-9]/.test(match[1]) || match[1].length >= 12) ? match[1] : '';
  }

  function keyFromValue(value) {
    var text = textOf(value);
    if (!text) return '';
    var match = text.match(CONFIG.strongKeyRe) || text.match(CONFIG.weakKeyRe);
    if (match) return match[0];
    var labelled = labelledKey(text);
    if (labelled) return labelled;
    if (/^[A-Za-z0-9][A-Za-z0-9._:-]{5,80}$/.test(text) &&
        (/[0-9._:-]/.test(text) || text.length >= 16)) return text;
    return '';
  }

  function extractKey(html) {
    if (!html) return '';

    var codeMatch = String(html).match(CONFIG.codeKeyRe);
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

  function looksLikeChallenge(value) {
    return CONFIG.challengeRe.test(String(value || '').slice(0, 25000));
  }

  function findRedirect(html, base) {
    var source = String(html || '');
    var match = source.match(
      /<meta[^>]+http-equiv=["']?refresh["']?[^>]+content=["'][^"']*url=([^"'>]+)/i
    );
    if (!match) {
      match = source.match(/location\.(?:replace|assign|href)\s*(?:=|\()\s*["']([^"']+)["']/i);
    }
    if (!match) return '';
    try {
      return new URL(match[1], base).href;
    } catch (e) {
      return '';
    }
  }

  function fetchText(url) {
    return fetch(url, {
      credentials: 'same-origin',
      cache: 'no-store',
      redirect: 'follow',
      headers: {
        'Accept': 'text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8'
      }
    }).then(function (response) {
      return response.text().then(function (body) {
        return {
          ok: response.ok,
          status: response.status,
          url: response.url || url,
          text: body || ''
        };
      });
    });
  }

  function getTokenUrl() {
    return fetchText(CONFIG.worker).then(function (result) {
      var tokenUrl = textOf(result.text);
      if (!/^https?:\/\//i.test(tokenUrl)) {
        throw new Error('Key service did not return a getkey URL');
      }
      return tokenUrl;
    });
  }

  function currentToken() {
    var match = String(location.search || '').match(/[?&]token=([^&]+)/);
    if (!match) return '';
    try { return decodeURIComponent(match[1]); } catch (e) { return match[1]; }
  }

  function sameTokenPage(tokenUrl) {
    try {
      var target = new URL(tokenUrl);
      if (target.host !== location.host || target.pathname !== location.pathname) return false;
      var wanted = new URLSearchParams(target.search).get('token');
      var current = new URLSearchParams(location.search).get('token');
      return !!wanted && wanted === current;
    } catch (e) {
      return false;
    }
  }

  function watchDom(interactive) {
    if (state.domTimer) return;
    var started = Date.now();
    var ticks = 0;
    state.domTimer = setInterval(function () {
      var key = extractKey(document.documentElement ? document.documentElement.innerHTML : '');
      if (key) {
        clearInterval(state.domTimer);
        state.domTimer = 0;
        showKey(key);
        return;
      }

      // Aincrad shows this when the vplink/ad step could not be completed.
      var bodyText = document.body
        ? (document.body.innerText || document.body.textContent || '')
        : '';
      if (CONFIG.anomalyRe.test(bodyText)) {
        clearInterval(state.domTimer);
        state.domTimer = 0;
        showError(
          'Key service unavailable',
          'Aincrad rejected this session ("an anomaly was detected"). ' +
          'The getkey ad provider is currently down, so use Aincrad\'s official fallback key.',
          '', true
        );
        return;
      }

      // Keep advancing multi-step gateways while we wait for the key.
      if (interactive && ++ticks % 3 === 0) {
        autoInteract();
      }

      if (Date.now() - started > CONFIG.domWatchMs) {
        clearInterval(state.domTimer);
        state.domTimer = 0;
        if (!state.key) {
          showError(
            'Key not found',
            'The key did not appear. The getkey ad provider may be down - ' +
            'you can use Aincrad\'s official fallback key.',
            '', true
          );
        }
      }
    }, 1000);
  }

  function clickFirstButton(labels) {
    var nodes = document.querySelectorAll('button, a, input[type="submit"], input[type="button"], [role="button"]');
    var now = Date.now();
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var label = textOf(el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || '');
      if (!labels.test(label)) continue;
      if (el.disabled || el.getAttribute('aria-disabled') === 'true') continue;
      if (typeof el.getClientRects === 'function' && el.getClientRects().length === 0) continue;
      // Do not hammer the same element while a gate is loading.
      if (state.lastClickEl === el && now - state.lastClickAt < 5000) continue;
      state.lastClickEl = el;
      state.lastClickAt = now;
      setTimeout(function () {
        try { el.click(); } catch (e) { /* ignore */ }
      }, 700);
      return true;
    }
    return false;
  }

  function autoInteract() {
    var token = currentToken();
    var password = document.querySelector('input[type="password"]');
    if (password && token) {
      try {
        password.focus();
        if (password.value !== token) {
          password.value = token;
          password.dispatchEvent(new Event('input', { bubbles: true }));
          password.dispatchEvent(new Event('change', { bubbles: true }));
        }
        var form = password.closest ? password.closest('form') : null;
        var submit = (form && form.querySelector('button, input[type="submit"]')) ||
          document.querySelector('button[type="submit"], button');
        var now = Date.now();
        if (submit && now - state.lastPasswordSubmit > 15000) {
          state.lastPasswordSubmit = now;
          setTimeout(function () { try { submit.click(); } catch (e) {} }, 700);
          return true;
        }
      } catch (e) { /* ignore */ }
    }

    return clickFirstButton(/^(unlock|continue|get key|claim|generate|verify|next|start|proceed|open|access|submit)$/i);
  }

  function scheduleRetry(delay) {
    if (state.retryTimer) clearTimeout(state.retryTimer);
    state.retryTimer = setTimeout(function () {
      state.retryTimer = 0;
      runKeyFlow(false);
    }, delay || CONFIG.retryDelay);
  }

  async function runKeyFlow(force) {
    if (state.running && !force) return;
    state.running = true;
    if (state.retryTimer) { clearTimeout(state.retryTimer); state.retryTimer = 0; }

    try {
      // Fallback for the case where the gateway's CSP blocks the worker fetch:
      // open the worker URL itself, read the plain-text token URL, and follow it.
      if (String(location.host || '').toLowerCase() === 'zxi-file-loader.ah4734536.workers.dev') {
        var workerText = textOf(document.body ? (document.body.innerText || document.body.textContent) : '');
        var workerUrl = workerText.match(/https?:\/\/[^\s"'<>]+/);
        if (workerUrl) {
          location.href = workerUrl[0];
          return;
        }
      }

      var pageHtml = document.documentElement ? document.documentElement.innerHTML : '';
      if (looksLikeChallenge(pageHtml) || /just a moment/i.test(document.title || '')) {
        scheduleRetry(CONFIG.retryDelay);
        return;
      }

      var existing = extractKey(pageHtml);
      if (existing) {
        showKey(existing);
        return;
      }

      if (CONFIG.anomalyRe.test(textOf(pageHtml))) {
        showError(
          'Key service unavailable',
          'Aincrad rejected this session ("an anomaly was detected"). ' +
          'The getkey ad provider is currently down, so use Aincrad\'s official fallback key.',
          '', true
        );
        return;
      }

      // A page that already carries its own token is the live session. Never
      // replace it with the worker's shared token (that token is often stale
      // and Aincrad answers it with "an anomaly was detected").
      if (currentToken()) {
        closeOverlay();
        showToast('Complete the steps if shown - the key will appear automatically');
        watchDom(true);
        autoInteract();
        return;
      }

      showStatus('Connecting to key service…');
      var tokenUrl = await getTokenUrl();

      if (sameTokenPage(tokenUrl)) {
        // We are already on the token page: never cover it with a blocking
        // overlay, because ad/verification gates may need a real tap.
        closeOverlay();
        showToast('Complete the steps if shown - the key will appear automatically');
        watchDom(true);
        autoInteract();
        return;
      }

      showStatus('Fetching key…');
      var deadline = Date.now() + CONFIG.challengeWait;
      while (Date.now() < deadline) {
        var result = await fetchText(tokenUrl);
        if (looksLikeChallenge(result.text)) {
          showStatus('Verifying…');
          await sleep(1500);
          continue;
        }

        var key = extractKey(result.text);
        if (key) {
          showKey(key);
          return;
        }

        var next = findRedirect(result.text, tokenUrl);
        if (next && next !== tokenUrl) {
          var nextResult = await fetchText(next);
          if (!looksLikeChallenge(nextResult.text)) {
            key = extractKey(nextResult.text);
            if (key) {
              showKey(key);
              return;
            }
          }
        }
        break;
      }

      showStatus('Opening key page…');
      location.href = tokenUrl;
    } catch (error) {
      // If we are already on a token/getkey page, stay there and drive its
      // gate instead of bouncing to the worker.
      if (currentToken() && !looksLikeChallenge(document.documentElement ? document.documentElement.innerHTML : '')) {
        closeOverlay();
        showToast('Could not reach the key service - use the page below');
        watchDom(true);
        autoInteract();
        return;
      }

      // The worker has permissive CORS, but a strict CSP or an offline worker
      // can still block the fetch. Open the worker itself as a fallback; the
      // script then redirects to the token URL from its plain-text body.
      if (String(location.host || '').toLowerCase() !== 'zxi-file-loader.ah4734536.workers.dev') {
        try {
          location.href = CONFIG.worker;
          return;
        } catch (e) { /* fall through to the error card */ }
      }
      showError('Connection error', error && error.message ? error.message : String(error), '', true);
    } finally {
      state.running = false;
    }
  }

  /* ------------------------------ UI ------------------------------ */

  function overlay() {
    if (state.overlay && document.body && document.body.contains(state.overlay)) {
      return state.overlay;
    }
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
    if (state.overlay && state.overlay.parentNode) {
      state.overlay.parentNode.removeChild(state.overlay);
    }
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
    }, 5000);
  }

  function showStatus(message) {
    var card = resetCard();
    if (!card) return;
    card.innerHTML = '' +
      '<div style="font-size:34px;line-height:1;margin-bottom:12px">🔑</div>' +
      '<div style="font-size:12px;letter-spacing:.18em;color:#7dd3fc;font-weight:700">' +
      CONFIG.brand + '</div>' +
      '<h2 style="margin:10px 0 6px;font-size:22px">Aincrad Key</h2>' +
      '<p style="margin:0;color:#9aa7bd;font-size:14px">' + message + '</p>' +
      '<div style="margin:22px auto 0;width:34px;height:34px;border-radius:50%;' +
      'border:3px solid #1e293b;border-top-color:#38bdf8;animation:__alexSpin .8s linear infinite"></div>' +
      '<style>@keyframes __alexSpin{to{transform:rotate(360deg)}}</style>';
  }

  function showError(title, message, tokenUrl, withFallback) {
    var card = resetCard();
    if (!card) return;
    card.innerHTML = '' +
      '<div style="font-size:34px;line-height:1;margin-bottom:12px">⚠️</div>' +
      '<div style="font-size:12px;letter-spacing:.18em;color:#7dd3fc;font-weight:700">' +
      CONFIG.brand + '</div>' +
      '<h2 style="margin:10px 0 6px;font-size:22px">' + title + '</h2>' +
      '<p style="margin:0;color:#9aa7bd;font-size:14px">' + message + '</p>' +
      button('Retry', '__alexRetry') +
      (tokenUrl ? button('Open key page', '__alexOpen') : '') +
      (withFallback ? button('Use official key', '__alexFallback') : '') +
      button('Close', '__alexClose');
    card.querySelector('#__alexRetry').onclick = function () {
      closeOverlay();
      runKeyFlow(true);
    };
    if (tokenUrl) {
      card.querySelector('#__alexOpen').onclick = function () { location.href = tokenUrl; };
    }
    if (withFallback) {
      card.querySelector('#__alexFallback').onclick = function () {
        showKey(CONFIG.fallbackKey, { fallback: true });
      };
    }
    card.querySelector('#__alexClose').onclick = closeOverlay;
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
      } catch (e) {
        return false;
      }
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
    if (state.retryTimer) { clearTimeout(state.retryTimer); state.retryTimer = 0; }
    if (state.domTimer) { clearInterval(state.domTimer); state.domTimer = 0; }
    state.running = false;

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
      key.replace(/[<>&]/g, '') + '</div>' +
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

  /* ------------------------------ boot ------------------------------ */

  window[KEY_NAMESPACE] = {
    run: function () { runKeyFlow(true); },
    extractKey: extractKey,
    showKey: showKey,
    version: '2.0.0'
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { runKeyFlow(false); });
  } else {
    runKeyFlow(false);
  }
})();
