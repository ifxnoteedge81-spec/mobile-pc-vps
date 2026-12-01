package com.example.whatsapp

import android.annotation.SuppressLint
import android.content.Context
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.example.security.NetworkAuditLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Persistent Desktop-Mode WhatsApp Web Bridge (`https://web.whatsapp.com`).
 * Extracts connected Owner phone automatically from WA Web storage, handles direct phone
 * deep-links (`send?phone=...`) for scheduled/manual sending, and observes both incoming
 * messages and Owner-typed bot commands cleanly without double firing.
 */
class WhatsAppWebBridge(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val auditLogger: NetworkAuditLogger
) {
    private val _linkStatus = MutableStateFlow(WaLinkStatus.DISCONNECTED)
    val linkStatus: StateFlow<WaLinkStatus> = _linkStatus.asStateFlow()

    private val _pairingCode = MutableStateFlow("")
    val pairingCode: StateFlow<String> = _pairingCode.asStateFlow()

    private val _detectedOwnerPhone = MutableStateFlow("")
    val detectedOwnerPhone: StateFlow<String> = _detectedOwnerPhone.asStateFlow()

    private val _statusDetail = MutableStateFlow("Tap 'Open Link Portal' to pair WhatsApp via QR or 8-digit phone link code.")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    private val _activeChatName = MutableStateFlow("")
    val activeChatName: StateFlow<String> = _activeChatName.asStateFlow()

    private var webView: WebView? = null
    private var attachedContainer: FrameLayout? = null
    private var observerBootstrapped = false
    private var reconnectAttempts = 0
    private var permanentDisconnect = false

    @Volatile
    private var listener: BridgeListener? = null

    interface BridgeListener {
        fun onChatsSynced(chats: List<WaSyncedChat>)
        fun onIncomingMessage(message: WaIncomingMessage)
        fun onUnreadChatDetected(chatName: String, isGroup: Boolean)
        fun onStatusChanged(status: WaLinkStatus, detail: String)
        fun onOwnerPhoneDetected(phoneDigits: String) {}
    }

    fun setListener(l: BridgeListener) {
        listener = l
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun ensureInitialized(loadIfNeeded: Boolean = true): WebView {
        val existing = webView
        if (existing != null) {
            if (loadIfNeeded && existing.url.isNullOrBlank()) {
                _linkStatus.value = WaLinkStatus.LOADING
                existing.loadUrl(WA_WEB_URL)
            }
            return existing
        }

        val wv = WebView(appContext.applicationContext).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            runCatching {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = DESKTOP_CHROME_UA
            }

            addJavascriptInterface(JsWaReceiver(), "AndroidWaBridge")

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress >= 90 && !observerBootstrapped) {
                        injectObserverScript(view)
                    }
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url?.toString().orEmpty()
                    return !(url.startsWith("https://web.whatsapp.com") || url.startsWith("https://www.whatsapp.com"))
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    observerBootstrapped = false
                    injectObserverScript(view)
                    auditLogger.log("web.whatsapp.com", "WA Web Page Loaded", "Ready", 0L)
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    observerBootstrapped = false
                    if (view != null && view === webView) {
                        val parent = view.parent as? ViewGroup
                        parent?.removeView(view)
                        runCatching { view.destroy() }
                        webView = null
                    }
                    _linkStatus.value = WaLinkStatus.LOADING
                    _statusDetail.value = "WhatsApp Web background renderer recycled by Android — recovering safely..."
                    auditLogger.log("web.whatsapp.com", "WA Web Renderer Recycled", "Recovered without crash", 0L)
                    scheduleTransientReconnect()
                    return true
                }
            }
        }

        webView = wv
        wv.onResume()
        wv.resumeTimers()
        if (loadIfNeeded) {
            _linkStatus.value = WaLinkStatus.LOADING
            _statusDetail.value = "Connecting to WhatsApp Web Linked Devices..."
            wv.loadUrl(WA_WEB_URL)
        }
        return wv
    }

    private fun scheduleTransientReconnect() {
        if (permanentDisconnect) return
        if (reconnectAttempts >= WaAntiBanCalculator.MAX_RECONNECT_ATTEMPTS) {
            _linkStatus.value = WaLinkStatus.ERROR
            _statusDetail.value = "Reconnect paused after ${WaAntiBanCalculator.MAX_RECONNECT_ATTEMPTS} attempts. Tap Reload when network is back."
            return
        }
        reconnectAttempts++
        val delayMs = WaAntiBanCalculator.computeReconnectBackoffMs(reconnectAttempts)
        scope.launch(Dispatchers.Main) {
            delay(delayMs)
            if (!permanentDisconnect && _linkStatus.value != WaLinkStatus.LINKED) {
                val wv = ensureInitialized(loadIfNeeded = false)
                _linkStatus.value = WaLinkStatus.LOADING
                _statusDetail.value = "Reconnecting WhatsApp Web (attempt $reconnectAttempts/${WaAntiBanCalculator.MAX_RECONNECT_ATTEMPTS})..."
                wv.loadUrl(WA_WEB_URL)
            }
        }
    }

    fun attachToContainer(container: FrameLayout) {
        val wv = ensureInitialized(loadIfNeeded = true)
        wv.onResume()
        wv.resumeTimers()
        val oldParent = wv.parent as? ViewGroup
        if (oldParent === container) return
        oldParent?.removeView(wv)
        container.removeAllViews()
        container.addView(wv)
        attachedContainer = container
    }

    fun detachFromContainer(container: FrameLayout) {
        if (attachedContainer === container) {
            container.removeAllViews()
            attachedContainer = null
        }
        // Explicitly keep JS timers & WebSocket active in background while detached from UI
        runCatching {
            webView?.onResume()
            webView?.resumeTimers()
        }
    }

    fun pulseKeepAlive() {
        if (permanentDisconnect) return
        val wv = webView ?: return
        runCatching {
            wv.onResume()
            wv.resumeTimers()
            if (wv.url.isNullOrBlank()) {
                _linkStatus.value = WaLinkStatus.LOADING
                wv.loadUrl(WA_WEB_URL)
                return
            }
            wv.evaluateJavascript(
                "(function(){ if(!window.__waAndroidBotInstalled || window.__waBotScriptVer !== 2) return 'MISSING'; window.__waKeepAliveTick && window.__waKeepAliveTick(); return 'OK'; })();"
            ) { raw ->
                val clean = raw?.trim()?.trim('"').orEmpty()
                if (clean != "OK") {
                    observerBootstrapped = false
                    injectObserverScript(wv)
                }
            }
        }
    }

    fun reloadSession() {
        scope.launch(Dispatchers.Main) {
            permanentDisconnect = false
            reconnectAttempts = 0
            observerBootstrapped = false
            val wv = ensureInitialized(loadIfNeeded = false)
            _linkStatus.value = WaLinkStatus.LOADING
            _statusDetail.value = "Reloading WhatsApp Web session..."
            wv.loadUrl(WA_WEB_URL)
        }
    }

    fun clearSessionAndRelink() {
        scope.launch(Dispatchers.Main) {
            permanentDisconnect = false
            reconnectAttempts = 0
            observerBootstrapped = false
            _pairingCode.value = ""
            _detectedOwnerPhone.value = ""
            runCatching {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
            }
            val wv = ensureInitialized(loadIfNeeded = false)
            wv.clearCache(true)
            _linkStatus.value = WaLinkStatus.WAITING_PAIRING
            _statusDetail.value = "Session reset. Scan QR or enter phone number to get a fresh Link Code."
            wv.loadUrl(WA_WEB_URL)
        }
    }

    suspend fun triggerPhoneLinkCode(phoneWithCountryCode: String): Result<String> = withContext(Dispatchers.Main) {
        val wv = ensureInitialized(loadIfNeeded = true)
        val cleanDigits = phoneWithCountryCode.replace(Regex("[^0-9+]"), "").trim()
        if (cleanDigits.length < 7) {
            return@withContext Result.failure(IllegalArgumentException("Enter full phone number with country code, e.g. +88017XXXXXXXX"))
        }

        val clickLinkBtnJs = """
            (function() {
                const btns = Array.from(document.querySelectorAll('button, [role=button], span, a'));
                const target = btns.find(el => {
                    const t = (el.innerText || el.textContent || '').toLowerCase();
                    return t.includes('link with phone number') || t.includes('ফোন নম্বর দিয়ে লিংক');
                });
                if (target) { target.click(); return 'CLICKED_LINK_BTN'; }
                const input = document.querySelector('input[type="text"], input[aria-label*="phone" i], input[aria-label*="Type your phone" i]');
                return input ? 'ALREADY_ON_PHONE_INPUT' : 'NOT_FOUND';
            })();
        """.trimIndent()
        evalJs(wv, clickLinkBtnJs)
        delay(850)

        val phoneQuoted = JSONObject.quote(cleanDigits)
        val submitPhoneJs = """
            (function() {
                const inp = document.querySelector('input[aria-label*="Type your phone" i], input[aria-label*="phone" i], form input[type="text"], input[type="tel"]');
                if (!inp) return 'NO_PHONE_INPUT';
                inp.focus();
                const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')?.set;
                if (setter) setter.call(inp, $phoneQuoted);
                else inp.value = $phoneQuoted;
                inp.dispatchEvent(new Event('input', {bubbles: true}));
                inp.dispatchEvent(new Event('change', {bubbles: true}));
                setTimeout(() => {
                    const nextBtn = Array.from(document.querySelectorAll('button, [role=button]'))
                        .find(b => ((b.innerText || '').trim().toLowerCase() === 'next' || (b.innerText || '').toLowerCase().includes('পরবর্তী')));
                    if (nextBtn) nextBtn.click();
                }, 250);
                return 'SUBMITTED';
            })();
        """.trimIndent()
        val submitState = evalJs(wv, submitPhoneJs)?.trim('"').orEmpty()
        if (submitState == "NO_PHONE_INPUT") {
            return@withContext Result.failure(IllegalStateException("Phone link form not visible yet. Wait a second on QR screen and retry."))
        }

        repeat(10) {
            delay(450)
            val readCodeJs = """
                (function() {
                    const codeHolder = document.querySelector('[data-link-code]');
                    if (codeHolder) {
                        const attr = codeHolder.getAttribute('data-link-code');
                        if (attr) return attr;
                    }
                    const spans = Array.from(document.querySelectorAll('[aria-details] span, [data-testid*="link"] span, div[aria-label*="code" i] span'));
                    const chars = spans.map(s => (s.innerText || '').trim()).filter(t => t.length === 1 && /^[A-Z0-9-]$/i.test(t));
                    if (chars.length >= 8) return chars.slice(0, 8).join('');
                    const bodyTxt = document.body ? document.body.innerText : '';
                    const m = bodyTxt.match(/\b([A-Z0-9]{4}[-\s]?[A-Z0-9]{4})\b/);
                    return m ? m[1] : '';
                })();
            """.trimIndent()
            val code = evalJs(wv, readCodeJs)?.trim()?.trim('"').orEmpty()
            if (code.length >= 8 && !code.equals("null", ignoreCase = true)) {
                val formatted = code.replace(" ", "").let {
                    if (!it.contains("-") && it.length == 8) "${it.substring(0, 4)}-${it.substring(4)}" else it
                }
                _pairingCode.value = formatted
                _statusDetail.value = "WhatsApp Link Code: $formatted (Enter in WhatsApp > Linked Devices > Link with phone number)"
                return@withContext Result.success(formatted)
            }
        }
        Result.success("Requested — check the Link Portal screen for your 8-character WhatsApp code.")
    }

    suspend fun syncChatListNow(): Result<Int> = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext Result.failure(IllegalStateException("WhatsApp Web not initialized"))
        val res = evalJs(wv, "window.__waSyncChats ? window.__waSyncChats() : 0")
        val count = res?.toIntOrNull() ?: 0
        Result.success(count)
    }

    suspend fun openChatAndReadMessages(
        chatName: String,
        emitUnreadOnOpen: Boolean = false
    ): Result<List<String>> = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext Result.failure(IllegalStateException("WhatsApp Web not initialized"))
        if (_linkStatus.value != WaLinkStatus.LINKED) {
            return@withContext Result.failure(IllegalStateException("WhatsApp Web is not linked yet."))
        }

        if (emitUnreadOnOpen) {
            val chatEsc = JSONObject.quote(chatName.trim())
            val digitsEsc = JSONObject.quote(WaAccessGuard.extractPhoneDigits(chatName).takeLast(10))
            evalJs(
                wv,
                """
                (function() {
                    window.__waPendingUnreadChats = window.__waPendingUnreadChats || {};
                    window.__waPendingUnreadChats[$chatEsc.toLowerCase()] = Date.now();
                    if ($digitsEsc && $digitsEsc.length >= 7) {
                        window.__waPendingUnreadChats[$digitsEsc] = Date.now();
                    }
                })();
                """.trimIndent()
            )
        }

        val opened = openChatInternal(wv, chatName)
        if (!opened) {
            return@withContext Result.failure(IllegalStateException("Chat '$chatName' not found in WhatsApp Web."))
        }
        delay(320)
        if (emitUnreadOnOpen) {
            evalJs(wv, "window.__waScanActiveNow && window.__waScanActiveNow();")
        }
        val lines = readActiveMessagesInternal(wv)
        Result.success(lines)
    }

    suspend fun markChatRead(chatName: String): Boolean = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext false
        if (_linkStatus.value != WaLinkStatus.LINKED) return@withContext false
        val currentActive = _activeChatName.value.trim()
        val samePhone = WaAccessGuard.looksLikePhoneTarget(chatName) && WaAccessGuard.phoneMatches(currentActive, chatName)
        if (!currentActive.equals(chatName.trim(), ignoreCase = true) && !samePhone) {
            openChatInternal(wv, chatName)
        } else true
    }

    suspend fun setComposingPresence(chatName: String, composing: Boolean): Boolean = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext false
        if (_linkStatus.value != WaLinkStatus.LINKED) return@withContext false
        val js = if (composing) {
            """
            (function() {
                const box = document.querySelector('#main footer [contenteditable="true"][data-tab], #main footer [contenteditable="true"], [data-testid="conversation-compose-box-input"]');
                if (!box) return 'NO_BOX';
                box.focus();
                if (!(box.innerText || '').trim()) {
                    box.dispatchEvent(new InputEvent('beforeinput', {bubbles:true, cancelable:true, inputType:'insertText', data:' '}));
                    document.execCommand('insertText', false, ' ');
                    setTimeout(() => { document.execCommand('delete', false, null); }, 120);
                }
                return 'COMPOSING';
            })();
            """.trimIndent()
        } else {
            """
            (function() {
                const box = document.querySelector('#main footer [contenteditable="true"][data-tab], #main footer [contenteditable="true"]');
                if (box) box.blur();
                return 'PAUSED';
            })();
            """.trimIndent()
        }
        evalJs(wv, js) != null
    }

    private fun isSameChatActive(chatName: String): Boolean {
        val currentActive = _activeChatName.value.trim()
        if (currentActive.equals(chatName.trim(), ignoreCase = true)) return true
        return WaAccessGuard.looksLikePhoneTarget(chatName) &&
            WaAccessGuard.phoneMatches(currentActive, chatName)
    }

    private suspend fun ensureChatOpen(wv: WebView, chatName: String): Boolean {
        if (isSameChatActive(chatName)) return true
        val opened = openChatInternal(wv, chatName)
        if (opened) delay(360)
        return opened
    }

    suspend fun sendMessageToChat(
        chatName: String,
        message: String,
        quoteDomMessageId: String = ""
    ): Result<String> = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext Result.failure(IllegalStateException("WhatsApp Web not linked yet."))
        if (_linkStatus.value != WaLinkStatus.LINKED) {
            return@withContext Result.failure(IllegalStateException("WhatsApp Web is not linked yet."))
        }

        if (!ensureChatOpen(wv, chatName)) {
            return@withContext Result.failure(IllegalStateException("Could not open chat '$chatName' in WhatsApp Web."))
        }

        if (quoteDomMessageId.isNotBlank()) {
            val qEsc = JSONObject.quote(quoteDomMessageId)
            val triggerQuoteJs = """
                (function() {
                    const targetId = $qEsc;
                    const row = Array.from(document.querySelectorAll('#main [data-id]')).find(e => e.getAttribute('data-id') === targetId);
                    if (!row) return 'NO_ROW';
                    row.scrollIntoView({block:'center'});
                    const inner = row.querySelector('[data-testid="msg-container"], .focusable-list-item, .copyable-text') || row;
                    const r = inner.getBoundingClientRect();
                    const cx = Math.round(r.left + r.width * 0.5);
                    const cy = Math.round(r.top + r.height * 0.5);
                    [row, inner].forEach(el => {
                        el.dispatchEvent(new PointerEvent('pointerover', {bubbles:true, clientX:cx, clientY:cy}));
                        el.dispatchEvent(new PointerEvent('pointerenter', {bubbles:true, clientX:cx, clientY:cy}));
                        el.dispatchEvent(new MouseEvent('mouseover', {bubbles:true, clientX:cx, clientY:cy}));
                        el.dispatchEvent(new MouseEvent('mouseenter', {bubbles:true, clientX:cx, clientY:cy}));
                        el.dispatchEvent(new MouseEvent('mousemove', {bubbles:true, clientX:cx, clientY:cy}));
                    });
                    const replyBtn = row.querySelector('[data-icon*="reply" i], [aria-label*="Reply" i], [title*="Reply" i]');
                    if (replyBtn) {
                        (replyBtn.closest('button,[role=button]') || replyBtn).click();
                        return 'QUOTED_DIRECT';
                    }
                    // Reliable native WA Web fallback: double-click message bubble to quote
                    inner.dispatchEvent(new MouseEvent('dblclick', {bubbles:true, cancelable:true, view:window, clientX:cx, clientY:cy}));
                    const hasQuoteNow = !!document.querySelector('#main footer [data-testid*="quoted"], #main footer [aria-label*="Cancel reply" i], #main footer [data-icon="x"], #main footer button[aria-label*="Close" i]');
                    if (hasQuoteNow) return 'QUOTED_DBLCLICK';
                    const chev = row.querySelector('[data-icon*="down" i], [aria-label*="Context menu" i], [data-testid*="down"]');
                    if (chev) {
                        (chev.closest('button,[role=button]') || chev).click();
                        return 'MENU_OPENED';
                    }
                    inner.dispatchEvent(new MouseEvent('contextmenu', {bubbles:true, cancelable:true, view:window, clientX:cx, clientY:cy}));
                    return 'MENU_OPENED';
                })();
            """.trimIndent()
            val qRes = evalJs(wv, triggerQuoteJs)?.trim('"').orEmpty()
            if (qRes == "MENU_OPENED") {
                repeat(7) {
                    delay(90)
                    val clicked = evalJs(
                        wv,
                        """
                        (function() {
                            const items = Array.from(document.querySelectorAll('[role=menuitem], [role=button], li'));
                            const rItem = items.find(el => {
                                const t = (el.innerText || el.getAttribute('aria-label') || '').trim().toLowerCase();
                                return t === 'reply' || t === 'উত্তর' || t.startsWith('reply ');
                            });
                            if (rItem) { rItem.click(); return 'QUOTED_MENU'; }
                            return '';
                        })();
                        """.trimIndent()
                    )?.trim('"').orEmpty()
                    if (clicked == "QUOTED_MENU") return@repeat
                }
            }
            // Wait briefly and verify quote bar appeared
            repeat(6) {
                delay(70)
                val bar = evalJs(
                    wv,
                    "!!document.querySelector('#main footer [data-testid*=\"quoted\"], #main footer [aria-label*=\"Cancel reply\" i], #main footer button[aria-label*=\"Close\" i], #main footer [data-icon=\"x\"]')"
                )?.trim()
                if (bar == "true") return@repeat
            }
        }

        val msgEsc = JSONObject.quote(message)
        val typeJs = """
            (function() {
                const box = document.querySelector('#main footer [contenteditable="true"][data-tab], #main footer [contenteditable="true"], [data-testid="conversation-compose-box-input"], div[aria-placeholder*="Type a message" i][contenteditable="true"]');
                if (!box) return JSON.stringify({ok:false, err:'Compose box not found'});
                box.focus();
                try {
                    const sel = window.getSelection();
                    const range = document.createRange();
                    range.selectNodeContents(box);
                    sel.removeAllRanges();
                    sel.addRange(range);
                    let inserted = false;
                    try {
                        box.dispatchEvent(new InputEvent('beforeinput', {bubbles:true, cancelable:true, inputType:'insertText', data:$msgEsc}));
                        inserted = document.execCommand('insertText', false, $msgEsc);
                    } catch(_) {}
                    if (!inserted || !(box.innerText || '').trim()) {
                        const dt = new DataTransfer();
                        dt.setData('text/plain', $msgEsc);
                        box.dispatchEvent(new ClipboardEvent('paste', {bubbles:true, cancelable:true, clipboardData:dt}));
                    }
                    if (!(box.innerText || '').trim()) {
                        box.textContent = $msgEsc;
                        box.dispatchEvent(new InputEvent('input', {bubbles:true, data:$msgEsc, inputType:'insertText'}));
                    }
                } catch(e) {
                    box.textContent = $msgEsc;
                    box.dispatchEvent(new InputEvent('input', {bubbles:true, data:$msgEsc, inputType:'insertText'}));
                }
                return JSON.stringify({ok:true, len:(box.innerText || '').trim().length});
            })();
        """.trimIndent()

        val typeRaw = evalJs(wv, typeJs).orEmpty()
        if (!typeRaw.contains("\"ok\":true")) {
            return@withContext Result.failure(IllegalStateException("WhatsApp Web compose failed: $typeRaw"))
        }

        delay(170)
        val clickSendJs = """
            (function() {
                const sendBtn = document.querySelector('[data-testid="send"], button[aria-label="Send" i], span[data-icon="wds-ic-send-filled"], span[data-icon="send"]');
                if (sendBtn) {
                    const clickable = sendBtn.closest('button, [role=button]') || sendBtn;
                    clickable.click();
                    return JSON.stringify({ok:true, method:'button'});
                }
                const box = document.querySelector('#main footer [contenteditable="true"][data-tab], #main footer [contenteditable="true"], [data-testid="conversation-compose-box-input"]');
                if (box) {
                    box.focus();
                    box.dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
                    box.dispatchEvent(new KeyboardEvent('keypress', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
                    box.dispatchEvent(new KeyboardEvent('keyup', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
                    return JSON.stringify({ok:true, method:'enter'});
                }
                return JSON.stringify({ok:false, err:'Send button not found'});
            })();
        """.trimIndent()

        val sendRaw = evalJs(wv, clickSendJs).orEmpty()
        return@withContext if (sendRaw.contains("\"ok\":true")) {
            Result.success("Sent via Linked WhatsApp Web to $chatName")
        } else {
            Result.failure(IllegalStateException("WhatsApp Web send failed: $sendRaw"))
        }
    }

    suspend fun sendReactionToMessage(
        chatName: String,
        domMessageId: String,
        emoji: String
    ): Result<String> = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext Result.failure(IllegalStateException("WhatsApp Web not linked"))
        if (_linkStatus.value != WaLinkStatus.LINKED) {
            return@withContext Result.failure(IllegalStateException("WhatsApp Web not linked"))
        }
        if (!ensureChatOpen(wv, chatName)) {
            return@withContext Result.failure(IllegalStateException("Chat '$chatName' not found"))
        }
        val idEsc = JSONObject.quote(domMessageId)
        val emojiEsc = JSONObject.quote(emoji)

        // Step 1: Trigger hover on the inner message wrapper & open the reaction bar (direct button or context menu)
        val openState = evalJs(
            wv,
            """
            (function() {
                const targetId = $idEsc;
                let row = targetId ? Array.from(document.querySelectorAll('#main [data-id]')).find(e => e.getAttribute('data-id') === targetId) : null;
                if (!row) {
                    const ins = Array.from(document.querySelectorAll('#main .message-in'));
                    row = ins.length ? (ins[ins.length - 1].closest('[data-id]') || ins[ins.length - 1]) : null;
                }
                if (!row) return 'NO_ROW';
                row.scrollIntoView({block:'center'});
                const inner = row.querySelector('[data-testid="msg-container"], .focusable-list-item, .copyable-text') || row;
                const r = inner.getBoundingClientRect();
                const cx = Math.round(r.left + r.width * 0.5);
                const cy = Math.round(r.top + r.height * 0.5);
                [row, inner].forEach(el => {
                    el.dispatchEvent(new PointerEvent('pointerover', {bubbles:true, clientX:cx, clientY:cy}));
                    el.dispatchEvent(new PointerEvent('pointerenter', {bubbles:true, clientX:cx, clientY:cy}));
                    el.dispatchEvent(new MouseEvent('mouseover', {bubbles:true, clientX:cx, clientY:cy}));
                    el.dispatchEvent(new MouseEvent('mouseenter', {bubbles:true, clientX:cx, clientY:cy}));
                    el.dispatchEvent(new MouseEvent('mousemove', {bubbles:true, clientX:cx, clientY:cy}));
                });
                return 'HOVERED';
            })();
            """.trimIndent()
        )?.trim('"').orEmpty()
        if (openState == "NO_ROW") {
            return@withContext Result.failure(IllegalStateException("Message row not found for reaction"))
        }

        var pickerTriggerClicked = false
        repeat(6) { attempt ->
            delay(90)
            val stepRes = evalJs(
                wv,
                """
                (function() {
                    const targetId = $idEsc;
                    let row = targetId ? Array.from(document.querySelectorAll('#main [data-id]')).find(e => e.getAttribute('data-id') === targetId) : null;
                    if (!row) {
                        const ins = Array.from(document.querySelectorAll('#main .message-in'));
                        row = ins.length ? (ins[ins.length - 1].closest('[data-id]') || ins[ins.length - 1]) : null;
                    }
                    if (!row) return 'NO_ROW';
                    const reactBtn = row.querySelector('[data-icon*="reaction" i], [data-icon*="emoji" i], [data-icon*="smiley" i], [aria-label*="React" i], [data-testid="reactions-menu"]');
                    if (reactBtn) {
                        (reactBtn.closest('button,[role=button]') || reactBtn).click();
                        return 'REACT_OPENED';
                    }
                    if ($attempt === 2) {
                        const chev = row.querySelector('[data-icon*="down" i], [aria-label*="Context menu" i]');
                        if (chev) { (chev.closest('button,[role=button]') || chev).click(); return 'CTX_OPENED'; }
                        const inner = row.querySelector('[data-testid="msg-container"], .copyable-text') || row;
                        inner.dispatchEvent(new MouseEvent('contextmenu', {bubbles:true, cancelable:true, view:window}));
                        return 'CTX_OPENED';
                    }
                    const menuReact = Array.from(document.querySelectorAll('[role=menuitem], [role=button], li')).find(el => {
                        const t = (el.innerText || el.getAttribute('aria-label') || '').trim().toLowerCase();
                        return t === 'react' || t.includes('react to') || t.includes('প্রতিক্রিয়া');
                    });
                    if (menuReact) {
                        menuReact.click();
                        return 'REACT_OPENED';
                    }
                    return 'WAIT';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
            if (stepRes == "REACT_OPENED") {
                pickerTriggerClicked = true
                return@repeat
            }
        }

        if (!pickerTriggerClicked) {
            return@withContext Result.failure(IllegalStateException("React button unavailable on current WhatsApp Web DOM"))
        }

        // Step 2: Poll emoji tray / dialog buttons and click exact emoji
        repeat(10) {
            delay(100)
            val picked = evalJs(
                wv,
                """
                (function() {
                    const target = $emojiEsc;
                    const btns = Array.from(document.querySelectorAll('[role=dialog] button, [role=application] button, [data-animate-dropdown-nib] button, [data-testid*="reaction"] button, [aria-label*="React" i] button, button[aria-label]'));
                    const hit = btns.find(b => {
                        const txt = b.innerText || '';
                        const aria = b.getAttribute('aria-label') || '';
                        const title = b.getAttribute('title') || '';
                        const imgAlt = b.querySelector('img')?.getAttribute('alt') || '';
                        return txt.includes(target) || aria.includes(target) || title.includes(target) || imgAlt.includes(target);
                    });
                    if (hit) { hit.click(); return 'REACTED'; }
                    return 'WAIT';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
            if (picked == "REACTED") {
                return@withContext Result.success("Reacted with $emoji")
            }
        }
        Result.failure(IllegalStateException("Emoji '$emoji' not found in reaction tray"))
    }

    suspend fun sendGroupMentionMessage(
        groupName: String,
        mentionTarget: String,
        message: String
    ): Result<String> = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext Result.failure(IllegalStateException("WhatsApp Web not linked"))
        if (_linkStatus.value != WaLinkStatus.LINKED) {
            return@withContext Result.failure(IllegalStateException("WhatsApp Web not linked"))
        }
        if (!ensureChatOpen(wv, groupName)) {
            return@withContext Result.failure(IllegalStateException("Group '$groupName' not found"))
        }
        val cleanTarget = mentionTarget.trim().removePrefix("@").trim()
        // Do NOT include trailing space here: typing "@name" (without trailing space) keeps WA Web mention listbox open
        val firstToken = cleanTarget.split(Regex("\\s+")).firstOrNull()?.take(18).orEmpty()
        val mentionTriggerEsc = JSONObject.quote("@$firstToken")
        val targetLowerEsc = JSONObject.quote(cleanTarget.lowercase())
        val phoneTailEsc = JSONObject.quote(WaAccessGuard.extractPhoneDigits(cleanTarget).takeLast(8))

        val typedState = evalJs(
            wv,
            """
            (function() {
                const box = document.querySelector('#main footer [contenteditable="true"][data-tab], #main footer [contenteditable="true"], [data-testid="conversation-compose-box-input"]');
                if (!box) return 'NO_BOX';
                box.focus();
                box.dispatchEvent(new InputEvent('beforeinput', {bubbles:true, cancelable:true, inputType:'insertText', data:$mentionTriggerEsc}));
                document.execCommand('insertText', false, $mentionTriggerEsc);
                box.dispatchEvent(new KeyboardEvent('keydown', {key:'@', bubbles:true}));
                return 'TYPED_MENTION';
            })();
            """.trimIndent()
        )?.trim('"').orEmpty()
        if (typedState != "TYPED_MENTION") {
            return@withContext Result.failure(IllegalStateException("Compose box missing for mention"))
        }

        var mentionPicked = false
        repeat(8) {
            delay(120)
            val pickRes = evalJs(
                wv,
                """
                (function() {
                    const t = $targetLowerEsc;
                    const tail = $phoneTailEsc;
                    const items = Array.from(document.querySelectorAll('[role=listbox] [role=option], [data-testid="mention-list"] [role=listitem], [data-testid*="mention"] [role=button], [role=listbox] [role=listitem]'));
                    if (!items.length) return 'WAIT';
                    const hit = items.find(el => {
                        const txt = (el.innerText || '').toLowerCase();
                        if (t && txt.includes(t)) return true;
                        return tail && tail.length >= 6 && txt.replace(/[^0-9]/g, '').includes(tail);
                    }) || items[0];
                    hit.click();
                    return 'PICKED';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
            if (pickRes == "PICKED") {
                mentionPicked = true
                return@repeat
            }
        }

        if (!mentionPicked) {
            // Add trailing space so text continues cleanly even if picker did not match
            evalJs(
                wv,
                """
                (function() {
                    const box = document.querySelector('#main footer [contenteditable="true"][data-tab], #main footer [contenteditable="true"]');
                    if (box) { box.focus(); document.execCommand('insertText', false, ' '); }
                })();
                """.trimIndent()
            )
        }
        delay(130)
        val msgEsc = JSONObject.quote(" ${message.trim()}")
        val finalRaw = evalJs(
            wv,
            """
            (function() {
                const box = document.querySelector('#main footer [contenteditable="true"][data-tab], #main footer [contenteditable="true"], [data-testid="conversation-compose-box-input"]');
                if (!box) return 'NO_BOX';
                box.focus();
                box.dispatchEvent(new InputEvent('beforeinput', {bubbles:true, cancelable:true, inputType:'insertText', data:$msgEsc}));
                document.execCommand('insertText', false, $msgEsc);
                const sendBtn = document.querySelector('[data-testid="send"], button[aria-label="Send" i], span[data-icon="wds-ic-send-filled"], span[data-icon="send"]');
                if (sendBtn) { (sendBtn.closest('button,[role=button]') || sendBtn).click(); return 'SENT'; }
                box.dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
                return 'SENT';
            })();
            """.trimIndent()
        )?.trim('"').orEmpty()
        return@withContext if (finalRaw == "SENT") {
            Result.success(
                if (mentionPicked) "Mentioned $mentionTarget in $groupName"
                else "Sent @mention text to $mentionTarget in $groupName"
            )
        } else {
            Result.failure(IllegalStateException("Mention send status: $finalRaw"))
        }
    }

    suspend fun kickGroupMember(groupName: String, memberTarget: String): Result<String> = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext Result.failure(IllegalStateException("WhatsApp Web not linked"))
        if (_linkStatus.value != WaLinkStatus.LINKED) {
            return@withContext Result.failure(IllegalStateException("WhatsApp Web not linked"))
        }
        if (!ensureChatOpen(wv, groupName)) {
            return@withContext Result.failure(IllegalStateException("Group '$groupName' not found in WhatsApp Web"))
        }

        // Open Group Info panel via header click
        evalJs(
            wv,
            """
            (function() {
                const hdr = document.querySelector('#main header [data-testid="conversation-info-header"], #main header [role=button], #main header span[title], #main header');
                if (hdr) hdr.click();
            })();
            """.trimIndent()
        )

        val targetLowerEsc = JSONObject.quote(memberTarget.trim().lowercase())
        val phoneTailEsc = JSONObject.quote(WaAccessGuard.extractPhoneDigits(memberTarget).takeLast(10))
        val searchTermEsc = JSONObject.quote(
            WaAccessGuard.extractPhoneDigits(memberTarget).takeIf { it.length >= 6 } ?: memberTarget.trim()
        )

        // Wait for Group Info drawer/aside and expand "View all" or use member search if present
        var memberClicked = false
        var attemptedSearch = false
        repeat(10) { attempt ->
            delay(160)
            val res = evalJs(
                wv,
                """
                (function() {
                    const panel = document.querySelector('[data-testid="drawer-right"], aside, [aria-label*="Group info" i]');
                    const root = panel || document.body;
                    if (!$attemptedSearch) {
                        const viewAll = Array.from(root.querySelectorAll('button, [role=button], span')).find(el => {
                            const txt = (el.innerText || '').trim().toLowerCase();
                            return txt.startsWith('view all') || txt.includes('সব দেখুন') || txt.includes('search members');
                        });
                        if (viewAll) { viewAll.click(); return 'VIEW_ALL_CLICKED'; }
                        const searchBox = root.querySelector('input[type="text"], [contenteditable="true"][aria-label*="Search" i]');
                        if (searchBox) {
                            searchBox.focus();
                            document.execCommand('insertText', false, $searchTermEsc);
                            return 'SEARCH_TYPED';
                        }
                    }
                    const t = $targetLowerEsc;
                    const tail = $phoneTailEsc;
                    const rows = Array.from(root.querySelectorAll('[role=listitem], [role=button], [data-testid="cell-frame-container"]'));
                    const hit = rows.find(r => {
                        const txt = (r.innerText || '').toLowerCase();
                        if (!txt || txt.length > 220) return false;
                        if (t && txt.includes(t)) return true;
                        return tail.length >= 8 && txt.replace(/[^0-9]/g, '').includes(tail);
                    });
                    if (!hit) return 'WAIT';
                    hit.scrollIntoView({block:'center'});
                    hit.dispatchEvent(new MouseEvent('mouseover', {bubbles:true}));
                    hit.dispatchEvent(new MouseEvent('contextmenu', {bubbles:true, cancelable:true, view:window}));
                    const menuBtn = hit.querySelector('[data-icon*="down" i], [aria-label*="menu" i]');
                    if (menuBtn) (menuBtn.closest('button,[role=button]') || menuBtn).click();
                    else hit.click();
                    return 'MEMBER_CLICKED';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
            if (res == "VIEW_ALL_CLICKED" || res == "SEARCH_TYPED") {
                attemptedSearch = true
            } else if (res == "MEMBER_CLICKED") {
                memberClicked = true
                return@repeat
            }
        }

        if (!memberClicked) {
            return@withContext Result.failure(IllegalStateException("গ্রুপ মেম্বার '$memberTarget' গ্রুপ ইনফো লিস্টে খুঁজে পাওয়া যায়নি।"))
        }

        var removeClicked = false
        repeat(8) {
            delay(120)
            val res = evalJs(
                wv,
                """
                (function() {
                    const items = Array.from(document.querySelectorAll('[role=menuitem], [role=button], li'));
                    const rm = items.find(el => {
                        const txt = (el.innerText || el.getAttribute('aria-label') || '').trim().toLowerCase();
                        return txt.startsWith('remove ') || txt === 'remove' || txt.includes('সরান');
                    });
                    if (!rm) return 'WAIT';
                    rm.click();
                    return 'REMOVE_CLICKED';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
            if (res == "REMOVE_CLICKED") {
                removeClicked = true
                return@repeat
            }
        }
        if (!removeClicked) {
            return@withContext Result.failure(IllegalStateException("কিক করা যায়নি: এই অ্যাকাউন্টটি সম্ভবত গ্রুপ অ্যাডমিন নয় অথবা Remove মেনু আসেনি।"))
        }

        var confirmed = false
        repeat(10) {
            delay(120)
            val res = evalJs(
                wv,
                """
                (function() {
                    const okBtns = Array.from(document.querySelectorAll('[role=dialog] button, [data-animate-modal-popup] button, button'));
                    const ok = okBtns.find(b => {
                        const t = (b.innerText || '').trim().toLowerCase();
                        return t === 'remove' || t === 'ok' || t === 'সরান';
                    });
                    if (ok) { ok.click(); return 'CONFIRMED'; }
                    return 'WAIT';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
            if (res == "CONFIRMED") {
                confirmed = true
                return@repeat
            }
        }
        return@withContext if (confirmed) {
            Result.success("Removed '$memberTarget' from '$groupName'")
        } else {
            Result.failure(IllegalStateException("Remove কমান্ড দেওয়া হয়েছে কিন্তু কনফার্ম বাটন পাওয়া যায়নি।"))
        }
    }

    suspend fun deleteOffendingMessage(chatName: String, domMessageId: String, bodyPreview: String): Result<String> =
        withContext(Dispatchers.Main) {
            val wv = webView ?: return@withContext Result.failure(IllegalStateException("WhatsApp Web unavailable"))
            if (_linkStatus.value != WaLinkStatus.LINKED) {
                return@withContext Result.failure(IllegalStateException("WhatsApp Web not linked"))
            }
            if (!ensureChatOpen(wv, chatName)) {
                return@withContext Result.failure(IllegalStateException("Chat '$chatName' not found for delete"))
            }
            val idEsc = JSONObject.quote(domMessageId)
            val prevEsc = JSONObject.quote(bodyPreview.take(40))

            // Step 1: Locate target bubble, trigger full hover + open context menu
            val openMenuRes = evalJs(
                wv,
                """
                (function() {
                    const targetId = $idEsc;
                    const prev = $prevEsc;
                    let target = targetId ? Array.from(document.querySelectorAll('#main [data-id]')).find(e => e.getAttribute('data-id') === targetId) : null;
                    if (!target) {
                        const rows = Array.from(document.querySelectorAll('#main [data-id], #main .message-in'));
                        for (let i = rows.length - 1; i >= Math.max(0, rows.length - 15); i--) {
                            const txt = (rows[i].innerText || '').trim();
                            if (prev && txt.includes(prev)) { target = rows[i].closest('[data-id]') || rows[i]; break; }
                        }
                        if (!target && rows.length > 0) target = rows[rows.length - 1].closest('[data-id]') || rows[rows.length - 1];
                    }
                    if (!target) return 'TARGET_NOT_FOUND';
                    target.scrollIntoView({block:'center'});
                    const inner = target.querySelector('[data-testid="msg-container"], .focusable-list-item, .copyable-text') || target;
                    const r = inner.getBoundingClientRect();
                    const cx = Math.round(r.left + r.width * 0.5);
                    const cy = Math.round(r.top + r.height * 0.5);
                    [target, inner].forEach(el => {
                        el.dispatchEvent(new PointerEvent('pointerover', {bubbles:true, clientX:cx, clientY:cy}));
                        el.dispatchEvent(new PointerEvent('pointerenter', {bubbles:true, clientX:cx, clientY:cy}));
                        el.dispatchEvent(new MouseEvent('mouseover', {bubbles:true, clientX:cx, clientY:cy}));
                        el.dispatchEvent(new MouseEvent('mouseenter', {bubbles:true, clientX:cx, clientY:cy}));
                    });
                    const chev = target.querySelector('[data-icon*="down" i], [aria-label*="Context menu" i], [data-testid*="down"]');
                    if (chev) {
                        (chev.closest('button,[role=button]') || chev).click();
                        return 'MENU_CLICKED';
                    }
                    inner.dispatchEvent(new MouseEvent('contextmenu', {bubbles:true, cancelable:true, view:window, clientX:cx, clientY:cy}));
                    return 'MENU_CTX';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
            if (openMenuRes == "TARGET_NOT_FOUND") {
                return@withContext Result.failure(IllegalStateException("Offending message not found in DOM"))
            }

            // Step 2: Poll for Delete menu item (and retry chevron click once if needed)
            var deleteItemClicked = false
            repeat(10) { attempt ->
                delay(100)
                val res = evalJs(
                    wv,
                    """
                    (function() {
                        if ($attempt === 2) {
                            const targetId = $idEsc;
                            const row = targetId ? Array.from(document.querySelectorAll('#main [data-id]')).find(e => e.getAttribute('data-id') === targetId) : null;
                            const chev = row ? row.querySelector('[data-icon*="down" i], [aria-label*="Context menu" i]') : null;
                            if (chev) (chev.closest('button,[role=button]') || chev).click();
                        }
                        const menuItems = Array.from(document.querySelectorAll('[role=menuitem], [role=button], li[role=menuitem], div[role=menuitem]'));
                        const delItem = menuItems.find(el => {
                            const t = (el.innerText || el.getAttribute('aria-label') || '').trim().toLowerCase();
                            return t === 'delete' || t === 'delete message' || t === 'মুছুন' || t === 'মেসেজ মুছুন';
                        });
                        if (delItem) { delItem.click(); return 'DEL_ITEM_CLICKED'; }
                        return 'WAIT';
                    })();
                    """.trimIndent()
                )?.trim('"').orEmpty()
                if (res == "DEL_ITEM_CLICKED") {
                    deleteItemClicked = true
                    return@repeat
                }
            }
            if (!deleteItemClicked) {
                return@withContext Result.failure(IllegalStateException("Delete menu item did not open"))
            }

            // Step 3: Poll confirmation modal ("Delete for everyone" priority, then "Delete for me")
            var confirmedKind = ""
            repeat(12) {
                delay(100)
                val res = evalJs(
                    wv,
                    """
                    (function() {
                        const btns = Array.from(document.querySelectorAll('[role=dialog] button, [data-animate-modal-popup] button, button, [role=button]'));
                        const delEveryone = btns.find(b => {
                            const t = (b.innerText || '').trim().toLowerCase();
                            return t.includes('delete for everyone') || t.includes('সবার জন্য মুছুন');
                        });
                        const delMe = btns.find(b => {
                            const t = (b.innerText || '').trim().toLowerCase();
                            return t.includes('delete for me') || t.includes('আমার জন্য মুছুন');
                        });
                        const delSimple = btns.find(b => {
                            const t = (b.innerText || '').trim().toLowerCase();
                            return t === 'delete' || t === 'মুছুন';
                        });
                        if (delEveryone) { delEveryone.click(); return 'DELETED_FOR_EVERYONE'; }
                        if (delMe) { delMe.click(); return 'DELETED_FOR_ME'; }
                        if (delSimple) { delSimple.click(); return 'DELETED_CONFIRM'; }
                        return 'WAIT';
                    })();
                    """.trimIndent()
                )?.trim('"').orEmpty()
                if (res.startsWith("DELETED_")) {
                    confirmedKind = res
                    return@repeat
                }
            }
            if (confirmedKind.isNotBlank()) {
                Result.success("Auto-deleted offending message ($confirmedKind)")
            } else {
                Result.failure(IllegalStateException("Delete confirmation button did not appear"))
            }
        }

    private suspend fun openChatInternal(wv: WebView, chatName: String): Boolean {
        val nameEsc = JSONObject.quote(chatName.trim())
        val phoneTailEsc = JSONObject.quote(
            WaAccessGuard.extractPhoneDigits(chatName).let { if (it.length >= 8) it.takeLast(10) else "" }
        )
        val searchQueryEsc = JSONObject.quote(
            WaAccessGuard.extractPhoneDigits(chatName).takeIf { WaAccessGuard.looksLikePhoneTarget(chatName) && it.length >= 8 }
                ?.takeLast(10) ?: chatName.trim()
        )
        val directClickJs = """
            (function() {
                const target = $nameEsc.toLowerCase();
                const phoneTail = $phoneTailEsc;
                const items = Array.from(document.querySelectorAll('#pane-side [role=listitem], #pane-side [role=row], #pane-side [data-testid="cell-frame-container"]'));
                const hit = items.find(el => {
                    const txt = (el.innerText || '').toLowerCase();
                    if (txt.includes(target)) return true;
                    if (phoneTail && phoneTail.length >= 8) {
                        const digits = txt.replace(/[^0-9]/g, '');
                        return digits.includes(phoneTail);
                    }
                    return false;
                });
                if (hit) {
                    hit.click();
                    return 'OPENED_VISIBLE';
                }
                const search = document.querySelector('#side [contenteditable="true"], [data-testid="chat-list-search"]');
                if (!search) return 'NOT_FOUND';
                search.focus();
                document.execCommand('selectAll', false, null);
                document.execCommand('insertText', false, $searchQueryEsc);
                return 'SEARCHING';
            })();
        """.trimIndent()
        val first = evalJs(wv, directClickJs)?.trim('"').orEmpty()
        if (first == "OPENED_VISIBLE") return true
        if (first == "SEARCHING") {
            delay(500)
            val pickSearchJs = """
                (function() {
                    const target = $nameEsc.toLowerCase();
                    const phoneTail = $phoneTailEsc;
                    const items = Array.from(document.querySelectorAll('#pane-side [role=listitem], #pane-side [role=row], #pane-side [data-testid="cell-frame-container"]'));
                    const hit = items.find(el => {
                        const txt = (el.innerText || '').toLowerCase();
                        if (txt.includes(target)) return true;
                        if (phoneTail && phoneTail.length >= 8) {
                            const digits = txt.replace(/[^0-9]/g, '');
                            return digits.includes(phoneTail);
                        }
                        return false;
                    });
                    if (hit) {
                        hit.click();
                        setTimeout(() => {
                            const clearBtn = document.querySelector('#side [aria-label*="Cancel search" i], #side [data-icon="x-alt"], #side button[aria-label*="Back" i]');
                            if (clearBtn) clearBtn.click();
                        }, 140);
                        return 'OPENED_SEARCH';
                    }
                    return 'NOT_FOUND';
                })();
            """.trimIndent()
            if (evalJs(wv, pickSearchJs)?.trim('"') == "OPENED_SEARCH") return true
        }

        // Direct phone number fallback via https://web.whatsapp.com/send?phone=<digits>
        val phoneForUrl = WaAccessGuard.formatPhoneForWaUrl(chatName)
        if (phoneForUrl != null) {
            observerBootstrapped = false
            wv.loadUrl("$WA_WEB_URL/send?phone=$phoneForUrl")
            repeat(18) {
                delay(400)
                val ready = evalJs(
                    wv,
                    "!!document.querySelector('#main footer [contenteditable=\"true\"], [data-testid=\"conversation-compose-box-input\"]')"
                )?.trim()
                if (ready == "true") {
                    injectObserverScript(wv)
                    return true
                }
            }
        }
        return false
    }

    private suspend fun readActiveMessagesInternal(wv: WebView): List<String> {
        val js = """
            (function() {
                const rows = Array.from(document.querySelectorAll('#main .message-in, #main .message-out')).slice(-15);
                const list = rows.map(r => {
                    const isOut = r.classList.contains('message-out');
                    const copyable = r.querySelector('.copyable-text');
                    const pre = copyable ? (copyable.getAttribute('data-pre-plain-text') || '') : '';
                    const txt = (r.querySelector('.selectable-text')?.innerText || r.innerText || '').replace(/\s+/g, ' ').trim();
                    return (isOut ? '[Me] ' : pre + ' ') + txt;
                });
                return JSON.stringify(list);
            })();
        """.trimIndent()
        val raw = evalJs(wv, js) ?: return emptyList()
        return runCatching {
            val unescaped = JSONObject("{\"v\":$raw}").getString("v")
            val arr = JSONArray(unescaped)
            List(arr.length()) { idx -> arr.optString(idx) }
        }.getOrDefault(emptyList())
    }

    private fun injectObserverScript(wv: WebView?) {
        if (wv == null || observerBootstrapped) return
        observerBootstrapped = true
        val script = """
            (function() {
                if (window.__waAndroidBotInstalled && window.__waBotScriptVer === 2) return;
                window.__waAndroidBotInstalled = true;
                window.__waBotScriptVer = 2;
                const seenMsgKeys = new Set();
                const lastPreviewByChat = {};
                let lastOwnerPhoneSent = '';

                function detectSelfPhone() {
                    try {
                        const raw = localStorage.getItem('last-wid-md') || localStorage.getItem('last-wid') || '';
                        const clean = raw.replace(/"/g, '').split(':')[0].split('@')[0].replace(/[^0-9]/g, '');
                        if (clean.length >= 7 && clean !== lastOwnerPhoneSent) {
                            lastOwnerPhoneSent = clean;
                            window.AndroidWaBridge.onOwnerPhoneDetected(clean);
                        }
                    } catch(e) {}
                }

                function isSelfChatName(name) {
                    const lower = (name || '').toLowerCase();
                    if (!lower) return false;
                    if (lower === 'you' || lower.includes('message yourself') || lower.includes('(you)')) return true;
                    const tail = lastOwnerPhoneSent && lastOwnerPhoneSent.length >= 8 ? lastOwnerPhoneSent.slice(-8) : '';
                    const digits = lower.replace(/[^0-9]/g, '');
                    return !!(tail && digits.includes(tail));
                }

                function looksLikeCommandOrCopilot(preview) {
                    const p = (preview || '').trim();
                    if (!p) return false;
                    if (p.startsWith('.')) return true;
                    const lower = p.toLowerCase();
                    return lower.includes('অটো') || lower.includes('antilink') || lower.includes('অ্যান্টি') ||
                        lower.includes('স্ট্যাটাস') || lower.includes('টেকওভার') || lower.includes('নোট');
                }

                function checkLoginState() {
                    const pane = document.querySelector('#pane-side');
                    if (pane) {
                        detectSelfPhone();
                        window.AndroidWaBridge.onLinkStatus('LINKED', 'WhatsApp Web Linked & Monitoring 24/7');
                        window.__waSyncChats();
                        return true;
                    }
                    const qr = document.querySelector('canvas[aria-label*="Scan" i], [data-testid="qrcode"]');
                    const linkPhone = Array.from(document.querySelectorAll('button, span')).some(e => (e.innerText || '').toLowerCase().includes('link with phone'));
                    if (qr || linkPhone) {
                        window.AndroidWaBridge.onLinkStatus('WAITING_PAIRING', 'Scan QR code or tap Link w/ Phone Code');
                    }
                    return false;
                }

                window.__waPendingUnreadChats = window.__waPendingUnreadChats || {};

                function consumePendingUnreadFlag(headerTitle) {
                    const lower = headerTitle.toLowerCase();
                    const digits = headerTitle.replace(/[^0-9]/g, '');
                    const tail = digits.length >= 8 ? digits.slice(-10) : '';
                    const now = Date.now();
                    let matched = false;
                    for (const k of Object.keys(window.__waPendingUnreadChats)) {
                        const ts = window.__waPendingUnreadChats[k] || 0;
                        if (now - ts > 30000) {
                            delete window.__waPendingUnreadChats[k];
                            continue;
                        }
                        if (k === lower || (tail && k === tail) || lower.includes(k) || k.includes(lower)) {
                            delete window.__waPendingUnreadChats[k];
                            matched = true;
                        }
                    }
                    return matched;
                }

                window.__waSyncChats = function() {
                    const rows = Array.from(document.querySelectorAll('#pane-side [role=listitem], #pane-side [role=row], #pane-side [data-testid="cell-frame-container"]')).slice(0, 35);
                    const chats = [];
                    rows.forEach(row => {
                        const titleEl = row.querySelector('span[title], [data-testid="cell-frame-title"] span');
                        const name = (titleEl?.getAttribute('title') || titleEl?.innerText || '').trim();
                        if (!name) return;
                        const unreadBadge = row.querySelector('[aria-label*="unread" i], [data-testid="icon-unread-count"], span[aria-label*="অপঠিত"]');
                        const unreadTxt = unreadBadge ? (unreadBadge.innerText || unreadBadge.getAttribute('aria-label') || '1') : '0';
                        const unread = parseInt((unreadTxt.match(/\d+/) || ['0'])[0], 10) || 0;
                        const hasGroupIcon = !!row.querySelector('[data-icon="default-group"], [data-icon="group"]');
                        const previewEl = row.querySelector('[data-testid="last-msg-status"]')?.parentElement || row.querySelectorAll('span[dir="ltr"], span[dir="auto"]')[1];
                        const preview = (previewEl?.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 100);
                        const colonInPreview = preview.includes(': ') && !preview.startsWith('http');
                        const isGroup = hasGroupIcon || colonInPreview;
                        const prevPreview = lastPreviewByChat[name];
                        lastPreviewByChat[name] = preview;

                        chats.push({ name, unread, isGroup, preview });
                        const selfPreviewChanged = prevPreview !== undefined &&
                            prevPreview !== preview &&
                            isSelfChatName(name) &&
                            looksLikeCommandOrCopilot(preview);

                        if (unread > 0 || selfPreviewChanged) {
                            window.__waPendingUnreadChats[name.toLowerCase()] = Date.now();
                            const digits = name.replace(/[^0-9]/g, '');
                            if (digits.length >= 8) window.__waPendingUnreadChats[digits.slice(-10)] = Date.now();
                            window.AndroidWaBridge.onUnreadDetected(name, isGroup);
                        }
                    });
                    window.AndroidWaBridge.onChatsSynced(JSON.stringify(chats));
                    return chats.length;
                };

                function extractPhoneFromDomId(domId) {
                    if (!domId) return '';
                    const m = domId.match(/_(\d{7,15})@(?:c\.us|s\.whatsapp\.net|lid)/i);
                    return m ? m[1] : '';
                }

                function scanActiveMessages() {
                    const headerTitle = (document.querySelector('#main header span[title]')?.getAttribute('title') || document.querySelector('#main header span[dir="auto"]')?.innerText || '').trim();
                    if (!headerTitle) return;
                    const isGroup = !!document.querySelector('#main header [data-icon="default-group"]') || !!document.querySelector('#main .message-in [data-testid="author"]');
                    const inMsgs = Array.from(document.querySelectorAll('#main .message-in')).slice(-4);
                    const outMsgs = Array.from(document.querySelectorAll('#main .message-out')).slice(-2);
                    const msgs = [...inMsgs, ...outMsgs];
                    const wasPrimed = !!window.__waActiveChatPrimed[headerTitle];
                    const pendingUnread = consumePendingUnreadFlag(headerTitle);
                    const isSelfHeader = isSelfChatName(headerTitle);

                    const contextRows = Array.from(document.querySelectorAll('#main .message-in, #main .message-out')).slice(-10).map(r => {
                        const out = r.classList.contains('message-out');
                        const t = (r.querySelector('.selectable-text')?.innerText || '').replace(/\s+/g, ' ').trim();
                        return (out ? 'Me: ' : 'Them: ') + t;
                    }).filter(x => x.length > 5);

                    const latestInNode = inMsgs.length > 0 ? inMsgs[inMsgs.length - 1] : null;
                    const latestOutNode = outMsgs.length > 0 ? outMsgs[outMsgs.length - 1] : null;
                    msgs.forEach(m => {
                        const isOut = m.classList.contains('message-out');
                        const rowWrap = m.closest('[data-id]') || m;
                        const domId = rowWrap.getAttribute('data-id') || '';
                        if (domId.includes('@newsletter')) return;
                        if (domId.includes('@broadcast') && !domId.includes('status@broadcast')) return;

                        const copyable = m.querySelector('.copyable-text');
                        const prePlain = copyable ? (copyable.getAttribute('data-pre-plain-text') || '') : '';
                        let sender = isOut ? 'You' : headerTitle;
                        if (!isOut) {
                            const authorEl = m.querySelector('[data-testid="author"], span[aria-label$=":"]');
                            if (authorEl) sender = (authorEl.innerText || '').trim();
                            else if (prePlain.includes('] ')) sender = prePlain.split('] ')[1].replace(/:$/, '').trim() || headerTitle;
                        }
                        const senderBadgeText = Array.from(m.querySelectorAll('span')).map(s => (s.innerText || '').trim().toLowerCase())
                            .some(t => t === 'admin' || t === 'group admin' || t === 'অ্যাডমিন');

                        const isSticker = !!m.querySelector('[data-testid="sticker"], img[alt*="sticker" i], canvas[aria-label*="sticker" i]');
                        const imgEl = m.querySelector('img[src]');
                        const vidEl = m.querySelector('video');
                        const audEl = m.querySelector('[data-testid="audio-play"], audio, [data-icon="ptt-play"]');
                        const mediaType = isSticker ? 'STICKER' : (vidEl ? 'VIDEO' : (imgEl && !isSticker ? 'IMAGE' : (audEl ? 'AUDIO' : 'NONE')));
                        const mediaWidth = imgEl ? (imgEl.naturalWidth || 0) : (vidEl ? (vidEl.videoWidth || 0) : 0);
                        const mediaHeight = imgEl ? (imgEl.naturalHeight || 0) : (vidEl ? (vidEl.videoHeight || 0) : 0);
                        const stickerExif = isSticker ? (imgEl?.getAttribute('alt') || '') : '';
                        const quotedText = (m.querySelector('[data-testid="quoted-message"]')?.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 120);
                        const isForwarded = (m.innerText || '').toLowerCase().includes('forwarded');
                        const linkEl = m.querySelector('a[href]');
                        const textNode = m.querySelector('.selectable-text');
                        let body = (textNode ? textNode.innerText : (linkEl ? linkEl.href : '')).trim();
                        if (!body && mediaType === 'STICKER') body = '[Sticker]';
                        else if (!body && mediaType === 'IMAGE') body = '[Photo]';
                        else if (!body && mediaType === 'VIDEO') body = '[Video]';
                        else if (!body && mediaType === 'AUDIO') body = '[Audio]';
                        if (!body) return;

                        const ownerDigits = lastOwnerPhoneSent || '';
                        const mentionHitsOwner = !!(ownerDigits && body.replace(/[^0-9]/g, '').includes(ownerDigits.slice(-8))) ||
                            body.toLowerCase().includes('@you') ||
                            !!m.querySelector('[data-testid="quoted-message"] [data-testid="author"]')?.innerText?.toLowerCase()?.includes('you');

                        const key = headerTitle + '|' + (domId || (isOut ? 'out' : 'in')) + '|' + body.slice(0, 60);
                        if (seenMsgKeys.has(key)) return;
                        seenMsgKeys.add(key);
                        if (seenMsgKeys.size > 500) {
                            const first = seenMsgKeys.values().next().value;
                            seenMsgKeys.delete(first);
                        }

                        const allowUnprimedUnread = !wasPrimed && (
                            (pendingUnread && !isOut && m === latestInNode) ||
                            ((isSelfHeader || pendingUnread) && isOut && m === latestOutNode && looksLikeCommandOrCopilot(body))
                        );
                        if (!wasPrimed && !allowUnprimedUnread) return;

                        window.AndroidWaBridge.onIncomingDomMessage(JSON.stringify({
                            chatName: headerTitle,
                            senderName: sender,
                            senderPhone: extractPhoneFromDomId(domId),
                            isGroup: isGroup,
                            isFromMe: isOut,
                            body: body,
                            hasLink: !!linkEl,
                            isSticker: isSticker,
                            isForwarded: isForwarded,
                            domId: domId,
                            mediaType: mediaType,
                            mediaWidth: mediaWidth,
                            mediaHeight: mediaHeight,
                            stickerExif: stickerExif,
                            quotedText: quotedText,
                            isMentioningMe: mentionHitsOwner,
                            isQuotingMe: !!quotedText,
                            senderIsAdmin: senderBadgeText,
                            context: contextRows
                        }));
                    });
                    window.__waActiveChatPrimed[headerTitle] = true;
                }

                window.__waActiveChatPrimed = window.__waActiveChatPrimed || {};
                window.__waScanActiveNow = scanActiveMessages;
                window.__waKeepAliveTick = function() {
                    window.__waLastPulseAt = Date.now();
                    checkLoginState();
                    scanActiveMessages();
                };
                if (!window.__waObserverAttached) {
                    window.__waObserverAttached = true;
                    const obs = new MutationObserver(() => {
                        checkLoginState();
                        scanActiveMessages();
                    });
                    obs.observe(document.body, { childList: true, subtree: true });
                    setInterval(() => {
                        checkLoginState();
                        scanActiveMessages();
                    }, 1500);
                }
                checkLoginState();
            })();
        """.trimIndent()
        wv.evaluateJavascript(script, null)
    }

    private suspend fun evalJs(wv: WebView, js: String): String? {
        return withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine { cont ->
                wv.evaluateJavascript(js) { res ->
                    if (cont.isActive) cont.resume(res)
                }
            }
        }
    }

    private inner class JsWaReceiver {
        @JavascriptInterface
        fun onOwnerPhoneDetected(phoneDigits: String) {
            val clean = WaAccessGuard.extractPhoneDigits(phoneDigits)
            if (clean.length >= 7) {
                _detectedOwnerPhone.value = clean
                listener?.onOwnerPhoneDetected(clean)
            }
        }

        @JavascriptInterface
        fun onLinkStatus(statusStr: String, detail: String) {
            val st = runCatching { WaLinkStatus.valueOf(statusStr) }.getOrDefault(WaLinkStatus.LOADING)
            if (st == WaLinkStatus.LINKED) {
                reconnectAttempts = 0
                permanentDisconnect = false
            }
            _linkStatus.value = st
            _statusDetail.value = detail
            listener?.onStatusChanged(st, detail)
        }

        @JavascriptInterface
        fun onChatsSynced(jsonArrStr: String) {
            runCatching {
                val arr = JSONArray(jsonArrStr)
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val name = obj.optString("name").trim()
                        if (name.isBlank()) continue
                        val isGroup = obj.optBoolean("isGroup", false)
                        add(
                            WaSyncedChat(
                                chatKey = WaChatKeyHelper.normalize(name, isGroup),
                                displayName = name,
                                isGroup = isGroup,
                                unreadCount = obj.optInt("unread", 0),
                                lastPreview = obj.optString("preview")
                            )
                        )
                    }
                }
                listener?.onChatsSynced(list)
            }
        }

        @JavascriptInterface
        fun onUnreadDetected(chatName: String, isGroup: Boolean) {
            listener?.onUnreadChatDetected(chatName, isGroup)
        }

        @JavascriptInterface
        fun onIncomingDomMessage(jsonStr: String) {
            runCatching {
                val obj = JSONObject(jsonStr)
                val chatName = obj.optString("chatName").trim()
                val body = obj.optString("body").trim()
                if (chatName.isBlank() || body.isBlank()) return
                _activeChatName.value = chatName
                val ctxArr = obj.optJSONArray("context")
                val ctx = if (ctxArr != null) List(ctxArr.length()) { ctxArr.optString(it) } else emptyList()
                val domId = obj.optString("domId", "")
                listener?.onIncomingMessage(
                    WaIncomingMessage(
                        chatName = chatName,
                        senderName = obj.optString("senderName", chatName),
                        isGroup = obj.optBoolean("isGroup", false),
                        body = body,
                        hasLink = obj.optBoolean("hasLink", false) || WaModerationDetector.containsLink(body),
                        isSticker = obj.optBoolean("isSticker", false) || WaModerationDetector.looksLikeStickerText(body),
                        isForwarded = obj.optBoolean("isForwarded", false),
                        isFromMe = obj.optBoolean("isFromMe", false),
                        senderPhoneHint = obj.optString("senderPhone", ""),
                        domMessageId = domId,
                        sourceChannel = "WA_WEB",
                        recentContextLines = ctx,
                        isMentioningMe = obj.optBoolean("isMentioningMe", false),
                        isQuotingMe = obj.optBoolean("isQuotingMe", false),
                        isStory = domId.contains("status@broadcast"),
                        mediaType = obj.optString("mediaType", "NONE"),
                        mediaWidth = obj.optInt("mediaWidth", 0),
                        mediaHeight = obj.optInt("mediaHeight", 0),
                        stickerEmojiOrExif = obj.optString("stickerExif", ""),
                        quotedText = obj.optString("quotedText", ""),
                        senderIsAdmin = obj.optBoolean("senderIsAdmin", false),
                        remoteJidHint = domId
                    )
                )
            }
        }
    }

    companion object {
        const val WA_WEB_URL = "https://web.whatsapp.com"
        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
    }
}
