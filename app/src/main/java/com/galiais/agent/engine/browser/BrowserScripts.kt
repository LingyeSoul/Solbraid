package com.galiais.agent.engine.browser

import org.json.JSONObject

/**
 * Self-contained page scripts injected with evaluateJavascript.
 *
 * No addJavascriptInterface bridge is used: arbitrary web content must never be able
 * to call native methods. Refs are kept in a page-side WeakMap and become invalid
 * automatically when the document navigates.
 */
object BrowserScripts {
    val INIT_JS: String = """
        (function () {
          try {
            if (!window.__solbraidRefStore || typeof window.__solbraidRefStore.byEl === 'undefined') {
              Object.defineProperty(window, '__solbraidRefStore', {
                value: {byEl: new WeakMap(), byRef: new Map(), seq: 0},
                configurable: false,
                enumerable: false,
                writable: false
              });
            }
            if (!window.__solbraidDocId) {
              Object.defineProperty(window, '__solbraidDocId', {
                value: 'd' + Math.random().toString(36).slice(2) + Date.now().toString(36),
                configurable: false,
                enumerable: false,
                writable: false
              });
            }
            var NativeWebSocket = window.WebSocket;
            if (NativeWebSocket && !NativeWebSocket.__solbraidWrapped) {
              var wrappedWebSocket = function (url, protocols) {
                var parsed;
                try { parsed = new URL(String(url), location.href); } catch (e) { throw new Error('Solbraid: invalid WebSocket URL'); }
                var host = String(parsed.hostname || '').toLowerCase();
                var sameHost = host === String(location.hostname || '').toLowerCase() || host === '127.0.0.1' || host === 'localhost' || host === '::1';
                if (!sameHost) throw new Error('Solbraid: WebSocket to a non-local host is blocked');
                return protocols === undefined ? new NativeWebSocket(url) : new NativeWebSocket(url, protocols);
              };
              wrappedWebSocket.__solbraidWrapped = true;
              wrappedWebSocket.prototype = NativeWebSocket.prototype;
              ['CONNECTING', 'OPEN', 'CLOSING', 'CLOSED'].forEach(function (key) {
                if (NativeWebSocket[key] !== undefined) wrappedWebSocket[key] = NativeWebSocket[key];
              });
              Object.defineProperty(window, 'WebSocket', {
                value: wrappedWebSocket,
                configurable: false,
                enumerable: false,
                writable: false
              });
            }
          } catch (e) {}
        })();
    """.trimIndent()

    val CLEAR_REFS_JS: String = """
        (function () {
          try {
            var store = window.__solbraidRefStore;
            if (store) {
              store.byEl = new WeakMap();
              store.byRef = new Map();
              store.seq = 0;
            }
          } catch (e) {}
          return JSON.stringify({ok: true});
        })();
    """.trimIndent()

    private const val COMMON_HELPERS = """
        function sbVisible(el) {
          if (!el || !el.isConnected) return false;
          if (el.getAttribute('aria-hidden') === 'true' || el.inert) return false;
          var rect = el.getBoundingClientRect();
          if (rect.width < 2 || rect.height < 2) return false;
          if (el.checkVisibility) {
            try { return el.checkVisibility({checkOpacity: true, checkVisibilityCSS: true}); } catch (e) {}
          }
          var st = getComputedStyle(el);
          return st.display !== 'none' && st.visibility !== 'hidden' && Number(st.opacity) !== 0;
        }
        function sbText(el) {
          var t = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') ||
            el.getAttribute('alt') || el.innerText || el.value || '';
          return String(t).replace(/\s+/g, ' ').trim().slice(0, 200);
        }
        function sbRole(el) {
          var explicit = el.getAttribute('role');
          if (explicit) return explicit;
          var tag = el.tagName.toLowerCase();
          if (tag === 'a') return 'link';
          if (tag === 'button') return 'button';
          if (tag === 'select') return 'combobox';
          if (tag === 'textarea') return 'textbox';
          if (tag === 'summary') return 'button';
          if (tag === 'input') {
            var type = String(el.type || 'text').toLowerCase();
            if (type === 'checkbox') return 'checkbox';
            if (type === 'radio') return 'radio';
            if (type === 'submit' || type === 'button' || type === 'reset') return 'button';
            if (type === 'search') return 'searchbox';
            return 'textbox';
          }
          return '';
        }
        function sbSensitive(el) {
          var type = String(el.type || '').toLowerCase();
          var ac = String(el.getAttribute('autocomplete') || '').toLowerCase();
          var hint = String((el.name || '') + ' ' + (el.id || '')).toLowerCase();
          return type === 'password' ||
            /current-password|new-password|cc-number|cc-csc|cc-exp|one-time-code|authcode|securitycode|mfacode/.test(ac) ||
            /password|passwd|pwd|card|cvv|cvc|otp|authcode|securitycode|mfa|2fa|验证码|动态码|短信码|卡号/.test(hint);
        }
        function sbRef(el) {
          var store = window.__solbraidRefStore;
          if (!store) return null;
          var ref = store.byEl.get(el);
          if (!ref) {
            ref = 'e' + (++store.seq);
            store.byEl.set(el, ref);
            store.byRef.set(ref, typeof WeakRef === 'function' ? new WeakRef(el) : {deref: function () { return el; }});
          }
          return ref;
        }
        function sbResolveRef(ref) {
          var store = window.__solbraidRefStore;
          if (!store || !ref) return null;
          var holder = store.byRef.get(ref);
          if (!holder) return null;
          try { return holder.deref ? holder.deref() : null; } catch (e) { return null; }
        }
        function sbFormFacts(el) {
          var form = el && (el.form || (el.closest ? el.closest('form') : null));
          var facts = {hasPassword: false, hasPayment: false, isSearch: false, hasSubmit: false};
          if (!form) {
            facts.isSearch = !!(el && (el.getAttribute('role') === 'search' || el.type === 'search'));
            return facts;
          }
          facts.hasSubmit = true;
          facts.isSearch = form.getAttribute('role') === 'search' || !!form.querySelector('input[type="search"]');
          var fields = form.querySelectorAll('input,textarea,select');
          for (var i = 0; i < fields.length; i++) {
            var f = fields[i];
            var ac = String(f.getAttribute('autocomplete') || '').toLowerCase();
            var hint = String((f.name || '') + ' ' + (f.id || '')).toLowerCase();
            if (f.type === 'password' || /current-password|new-password/.test(ac) || /password|passwd|pwd/.test(hint)) facts.hasPassword = true;
            if (/cc-number|cc-csc|cc-exp|one-time-code/.test(ac) || /card|cvv|cvc|otp|验证码|卡号/.test(hint)) facts.hasPayment = true;
          }
          return facts;
        }
        function sbDescribe(el) {
          if (!el) return '';
          return (el.tagName || '').toLowerCase() + ' ' + sbText(el);
        }
    """

    fun snapshotScript(args: JSONObject): String = """
        (function (args) {
          $COMMON_HELPERS
          var max = Math.max(1, Math.min(400, Number(args.maxElements) || 160));
          var full = String(args.mode || 'full') !== 'interactive';
          var find = String(args.find || '').trim().toLowerCase();
          var selector = 'a[href],button,input,textarea,select,summary,[role="button"],[role="link"],[role="textbox"],[role="searchbox"],[role="checkbox"],[role="radio"],[role="combobox"],[role="menuitem"],[role="tab"],[role="switch"],[contenteditable="true"],[onclick]';
          var items = [];
          var seen = {};
          function add(el, kind) {
            if (items.length >= max || !sbVisible(el)) return;
            var ref = sbRef(el);
            if (!ref || seen[ref]) return;
            var text = sbText(el);
            var role = sbRole(el) || kind || el.tagName.toLowerCase();
            if (find && (text + ' ' + role + ' ' + (el.href || '')).toLowerCase().indexOf(find) < 0) return;
            seen[ref] = true;
            var rect = el.getBoundingClientRect();
            var rec = {
              ref: ref, role: role, tag: el.tagName.toLowerCase(), text: text,
              x: Math.round(rect.left + rect.width / 2), y: Math.round(rect.top + rect.height / 2),
              w: Math.round(rect.width), h: Math.round(rect.height)
            };
            if (el.type) rec.type = String(el.type).toLowerCase();
            if (el.href) rec.href = String(el.href).slice(0, 300);
            if (el.name) rec.name = String(el.name).slice(0, 80);
            if (el.placeholder) rec.placeholder = String(el.placeholder).slice(0, 80);
            if (el.disabled) rec.disabled = true;
            if (el.checked) rec.checked = true;
            if (el.multiple) rec.multiple = true;
            if (el.getAttribute('aria-expanded')) rec.expanded = el.getAttribute('aria-expanded');
            if (sbSensitive(el)) rec.sensitive = true;
            else if (el.value != null && String(el.value).length <= 200) rec.value = String(el.value);
            if (el.tagName.toLowerCase() === 'select') {
              rec.options = Array.prototype.slice.call(el.options || [], 0, 12).map(function (o) {
                return {text: String(o.text || '').slice(0, 80), value: String(o.value || '').slice(0, 80), selected: !!o.selected, disabled: !!o.disabled};
              });
            }
            if (el.isContentEditable) rec.editable = true;
            items.push(rec);
          }
          Array.prototype.forEach.call(document.querySelectorAll(selector), function (el) { add(el, 'text'); });
          if (full) {
            var textSelector = 'h1,h2,h3,h4,h5,h6,p,li,blockquote,pre,td,th,[role="heading"],[role="paragraph"]';
            Array.prototype.forEach.call(document.querySelectorAll(textSelector), function (el) {
              if (items.length >= max || !sbVisible(el)) return;
              var text = String(el.innerText || '').replace(/\s+/g, ' ').trim();
              if (text.length < 2) return;
              add(el, 'text');
              var last = items[items.length - 1];
              if (last) last.text = text.slice(0, 240);
            });
          }
          var bodyText = document.body ? String(document.body.innerText || '').replace(/\n{3,}/g, '\n\n').trim() : '';
          if (!full) bodyText = '';
          return JSON.stringify({
            ok: true, title: document.title || '', url: location.href, readyState: document.readyState,
            viewport: {w: window.innerWidth, h: window.innerHeight},
            scroll: {x: Math.round(window.scrollX), y: Math.round(window.scrollY)},
            elements: items, text: bodyText.slice(0, 12000), truncated: items.length >= max,
            docId: window.__solbraidDocId || ''
          });
        })(${args})
    """.trimIndent()

    fun clickScript(args: JSONObject): String = """
        (function (args) {
          $COMMON_HELPERS
          var el = sbResolveRef(args.ref || '');
          if (!el && args.selector) { try { el = document.querySelector(String(args.selector)); } catch (e) {} }
          if (!el && args.x !== null && args.x !== undefined && args.y !== null && args.y !== undefined &&
              Number.isFinite(Number(args.x)) && Number.isFinite(Number(args.y))) {
            el = document.elementFromPoint(Number(args.x), Number(args.y));
          }
          if (!el || !el.isConnected) return JSON.stringify({ok: false, error: '未找到目标元素，请重新执行 browserSnapshot'});
          el.scrollIntoView({block: 'center', inline: 'center'});
          var rect = el.getBoundingClientRect();
          var x = Math.round(rect.left + rect.width / 2);
          var y = Math.round(rect.top + rect.height / 2);
          var top = document.elementFromPoint(x, y);
          if (top && top !== el && !el.contains(top)) {
            return JSON.stringify({ok: false, error: '目标元素被遮挡，请先关闭遮挡层', cover: sbDescribe(top)});
          }
          if (el.disabled) return JSON.stringify({ok: false, error: '目标元素已禁用'});
          var facts = sbFormFacts(el);
          var meta = {tag: el.tagName.toLowerCase(), text: sbText(el), href: el.href || '', facts: facts};
          if (args.dryRun === true) return JSON.stringify(Object.assign({ok: true, dryRun: true}, meta));
          var type = String(el.type || '').toLowerCase();
          try {
            if (el.tagName === 'A' || el.tagName === 'BUTTON' || type === 'checkbox' || type === 'radio' || type === 'submit' || type === 'button' || type === 'reset') {
              el.click();
            } else {
              var opts = {bubbles: true, cancelable: true, composed: true, clientX: x, clientY: y, view: window, button: 0};
              if (typeof PointerEvent === 'function') {
                el.dispatchEvent(new PointerEvent('pointerdown', opts));
                el.dispatchEvent(new PointerEvent('pointerup', opts));
              }
              el.dispatchEvent(new MouseEvent('mousedown', opts));
              el.dispatchEvent(new MouseEvent('mouseup', opts));
              el.dispatchEvent(new MouseEvent('click', opts));
            }
          } catch (e) {
            try { el.click(); } catch (e2) { return JSON.stringify({ok: false, error: '点击失败：' + String(e2 && e2.message || e2)}); }
          }
          return JSON.stringify(Object.assign({ok: true, url: location.href, willNavigate: !!el.closest && !!el.closest('a[href]')}, meta));
        })(${args})
    """.trimIndent()

    fun typeScript(args: JSONObject): String = """
        (function (args) {
          $COMMON_HELPERS
          var el = sbResolveRef(args.ref || '');
          if (!el && args.selector) { try { el = document.querySelector(String(args.selector)); } catch (e) {} }
          if (!el || !el.isConnected) return JSON.stringify({ok: false, error: '未找到输入元素，请重新执行 browserSnapshot'});
          if (sbSensitive(el)) return JSON.stringify({ok: false, sensitive: true, error: '密码/支付/验证码字段需要用户接管，Agent 不能输入'});
          var text = String(args.text == null ? '' : args.text);
          el.scrollIntoView({block: 'center', inline: 'center'});
          try { el.focus(); } catch (e) {}
          var facts = sbFormFacts(el);
          if (args.dryRun === true) return JSON.stringify({ok: true, dryRun: true, tag: el.tagName.toLowerCase(), facts: facts});
          try {
            if (el.isContentEditable) {
              el.textContent = '';
              if (!document.execCommand('insertText', false, text)) el.textContent = text;
            } else if (el.tagName === 'SELECT') {
              return JSON.stringify({ok: false, error: '下拉框请使用 browserSelect 或点击选项'});
            } else {
              var proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
              var setter = Object.getOwnPropertyDescriptor(proto, 'value');
              if (setter && setter.set) setter.set.call(el, text); else el.value = text;
              el.dispatchEvent(new Event('input', {bubbles: true, composed: true}));
              el.dispatchEvent(new Event('change', {bubbles: true}));
            }
          } catch (e) {
            return JSON.stringify({ok: false, error: '输入失败：' + String(e && e.message || e)});
          }
          var submitted = false;
          if (args.submit === true) {
            var form = el.form || (el.closest ? el.closest('form') : null);
            if (form && form.requestSubmit) {
              try { form.requestSubmit(); submitted = true; } catch (e) {}
            }
            if (!submitted) {
              el.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true}));
              el.dispatchEvent(new KeyboardEvent('keyup', {key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true}));
              submitted = true;
            }
          }
          return JSON.stringify({ok: true, tag: el.tagName.toLowerCase(), chars: text.length, submitted: submitted, url: location.href, facts: facts});
        })(${args})
    """.trimIndent()

    fun readScript(args: JSONObject): String = """
        (function (args) {
          var max = Math.max(1000, Math.min(50000, Number(args.maxChars) || 16000));
          var offset = Math.max(0, Number(args.offset) || 0);
          var body = document.body ? String(document.body.innerText || '').replace(/\r/g, '').trim() : '';
          var links = Array.prototype.slice.call(document.querySelectorAll('a[href]'), 0, 60).map(function (a) {
            return {text: String(a.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 100), href: a.href};
          });
          return JSON.stringify({ok: true, title: document.title || '', url: location.href, text: body.slice(offset, offset + max), totalChars: body.length, offset: offset, truncated: offset + max < body.length, links: links, readyState: document.readyState});
        })(${args})
    """.trimIndent()

    fun waitScript(args: JSONObject): String = """
        (function (args) {
          var selector = String(args.selector || '').trim();
          var text = String(args.text || '').trim();
          var gone = args.gone === true;
          var body = document.body ? String(document.body.innerText || '') : '';
          var selectorMatch = false;
          if (selector) { try { selectorMatch = !!document.querySelector(selector); } catch (e) { selectorMatch = false; } }
          var textMatch = text ? body.indexOf(text) >= 0 : false;
          var matched = selector ? (gone ? !selectorMatch : selectorMatch) : text ? (gone ? !textMatch : textMatch) : document.readyState === 'complete';
          return JSON.stringify({ok: true, matched: matched, readyState: document.readyState, url: location.href, selectorMatched: selectorMatch, textMatched: textMatch});
        })(${args})
    """.trimIndent()

    fun scrollScript(args: JSONObject): String = """
        (function (args) {
          $COMMON_HELPERS
          var el = sbResolveRef(args.ref || '');
          if (el) {
            el.scrollIntoView({block: 'center', inline: 'center'});
          } else {
            var dir = String(args.direction || '').toLowerCase();
            if (dir === 'top') window.scrollTo({top: 0, left: window.scrollX, behavior: 'instant'});
            else if (dir === 'bottom') window.scrollTo({top: document.body ? document.body.scrollHeight : document.documentElement.scrollHeight, left: window.scrollX, behavior: 'instant'});
            else window.scrollBy(Number(args.deltaX) || 0, Number(args.deltaY) || (dir === 'up' ? -500 : 500));
          }
          return JSON.stringify({ok: true, x: Math.round(window.scrollX), y: Math.round(window.scrollY), url: location.href});
        })(${args})
    """.trimIndent()

    fun pageStateScript(): String = """
        (function () {
          return JSON.stringify({ok: true, title: document.title || '', url: location.href, readyState: document.readyState, viewport: {w: window.innerWidth, h: window.innerHeight}});
        })();
    """.trimIndent()
}
