package com.mhrgl.aipbx.engine

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import com.mhrgl.aipbx.model.CallStatus
import com.mhrgl.aipbx.model.ConnectionStatus
import com.mhrgl.aipbx.util.DiagnosticLogStore
import org.json.JSONObject
import java.io.ByteArrayInputStream

interface SipEngineListener {
    fun onConnectionStatusChanged(status: ConnectionStatus)
    fun onCallStatusChanged(status: CallStatus)
    fun onIncomingCall(callerName: String, callerNumber: String)
    /** A video call shows pictures (own camera or the other side's) or stopped. */
    fun onVideoActiveChanged(active: Boolean) {}
}

/** Video limits from the server (Admin -> Asterisk -> Video). */
data class VideoLimits(val width: Int, val height: Int, val fps: Int) {
    fun toJs(): String = "{w:$width,h:$height,fps:$fps}"
}

class SipWebRtcEngine(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    var listener: SipEngineListener? = null

    @Volatile
    var isEngineReady: Boolean = false
        private set

    @Volatile
    var isRestarting: Boolean = false
        private set

    private var pendingRegisterAction: (() -> Unit)? = null
    private var lastRegisterAction: (() -> Unit)? = null

    @Volatile
    var localRingbackAllowed: Boolean = false
        private set
    @Volatile
    var currentCallStatus: CallStatus = CallStatus.IDLE
        private set
    @Volatile
    var currentConnectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED
        private set

    @Volatile
    var activeCallerName: String = ""
        private set
    @Volatile
    var activeCallerNumber: String = ""
        private set

    /** The ringing incoming call offers video. */
    @Volatile
    var incomingHasVideo: Boolean = false
        private set

    /**
     * elapsedRealtime of the last successful REGISTER (initial JsSIP 'registered'
     * or a 2xx REGISTER refresh confirmed via newTransaction in aipbx-sip-core.js).
     * The watchdog compares it with the time of its own forced REGISTER to detect
     * a frozen JavaScript engine or dead socket.
     */
    @Volatile
    var lastRegisteredMs: Long = 0L
        private set

    /** The call shows video at the moment (the call screen then holds the WebView). */
    @Volatile
    var isVideoActive: Boolean = false
        private set

    init {
        handler.post { initWebView() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        try {
            val wv = WebView(context.applicationContext)
            // The SIP stack lives in this WebView's renderer. Android lowers the
            // priority of a renderer whose WebView is not visible and may freeze or
            // kill it; this one is never visible (except in a video call) but must
            // keep running for incoming calls to ring.
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                databaseEnabled = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                // File URL permissions are OFF (2026-09-05).
                // The content does not come over file:// but from the virtual
                // address https://appassets.androidplatform.net/... through
                // WebViewAssetLoader; none of these permissions are needed.
                // allowUniversalAccessFromFileURLs is also an item Google Play
                // scans for.
                allowFileAccess = false
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
            }

            val assetLoader = WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context.applicationContext))
                .build()

            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url
                    val allowed = isAllowedEngineUrl(url)
                    if (!allowed) {
                        Log.w(TAG, "Blocked WebView navigation to: $url")
                    }
                    return !allowed
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val url = request?.url
                    if (isAllowedEngineUrl(url)) {
                        assetLoader.shouldInterceptRequest(url!!)?.let { return it }
                    }
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Forbidden",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    Log.d(TAG, "WebView onPageFinished: $url")
                    triggerEngineReady()
                }

                // On an SSL error the load is CANCELLED — never allowed (never proceeded).
                //
                // The old code called handler->proceed and Google Play rejected
                // it as "Unsafe Implementation of WebView SSL Error Handler"
                // (2026-09-05). It was useless anyway: the only address the
                // WebView loads is https://appassets.androidplatform.net/...,
                // which WebViewAssetLoader intercepts and serves from the APK
                // assets, so no real TLS handshake happens. WSS and TURNS do not
                // trigger this callback either.
                //
                // If an error lands here, something is really wrong and it must
                // be visible; the log line is kept on purpose for diagnosis.
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    DiagnosticLogStore.e(TAG, "WebView SSL error (${error?.primaryError}) - load cancelled: ${error?.url}")
                    handler?.cancel()
                }

                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    DiagnosticLogStore.e(TAG, "WebView error ($errorCode): $description on $failingUrl")
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    val crashed = detail?.didCrash() ?: false
                    DiagnosticLogStore.e(TAG, "WebView render process gone! didCrash=$crashed. Recreating engine...")
                    isEngineReady = false
                    localRingbackAllowed = false
                    val hadCall = currentCallStatus != CallStatus.IDLE && currentCallStatus != CallStatus.ENDED
                    if (isVideoActive) {
                        isVideoActive = false
                        listener?.onVideoActiveChanged(false)
                    }
                    // The SIP stack lived in that process: nothing is registered any more.
                    currentConnectionStatus = ConnectionStatus.DISCONNECTED
                    listener?.onConnectionStatusChanged(ConnectionStatus.DISCONNECTED)
                    if (hadCall) {
                        currentCallStatus = CallStatus.ENDED
                        listener?.onCallStatusChanged(CallStatus.ENDED)
                        handler.postDelayed({
                            if (currentCallStatus == CallStatus.ENDED) {
                                currentCallStatus = CallStatus.IDLE
                                listener?.onCallStatusChanged(CallStatus.IDLE)
                            }
                        }, 500)
                    }
                    val gone = webView
                    webView = null
                    try {
                        (gone?.parent as? ViewGroup)?.removeView(gone)
                        gone?.destroy()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error destroying gone webView", e)
                    }
                    handler.postDelayed({
                        initWebView()
                    }, 500)
                    return true
                }
            }

            wv.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    val origin = request.origin
                    if (!isAllowedEngineOrigin(origin)) {
                        Log.w(TAG, "Denied WebView permission request from untrusted origin: $origin")
                        request.deny()
                        return
                    }
                    val granted = request.resources.orEmpty()
                        .filter { it in ALLOWED_MEDIA_PERMISSIONS }
                        .toTypedArray()
                    Log.d(TAG, "WebView onPermissionRequest: ${granted.joinToString()}")
                    if (granted.isNotEmpty()) {
                        request.grant(granted)
                    } else {
                        request.deny()
                    }
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    val msg = consoleMessage?.message() ?: return true
                    val line = consoleMessage.lineNumber()
                    when (consoleMessage.messageLevel()) {
                        ConsoleMessage.MessageLevel.ERROR -> DiagnosticLogStore.e(TAG, "[WebView JS] $msg (line $line)")
                        ConsoleMessage.MessageLevel.WARNING -> DiagnosticLogStore.w(TAG, "[WebView JS] $msg (line $line)")
                        else -> DiagnosticLogStore.d(TAG, "[WebView JS] $msg (line $line)")
                    }
                    return true
                }
            }

            wv.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            wv.loadUrl("https://appassets.androidplatform.net/assets/phone_engine.html")
            webView = wv
            isRestarting = false
            DiagnosticLogStore.i(TAG, "Headless WebRTC engine initialized")
        } catch (e: Exception) {
            isRestarting = false
            DiagnosticLogStore.e(TAG, "Failed to initialize WebView engine", e)
        }
    }

    private fun triggerEngineReady() {
        if (!isEngineReady) {
            isEngineReady = true
            Log.d(TAG, "Engine marked as READY. Executing pending or last register action...")
            handler.post {
                val act = pendingRegisterAction ?: lastRegisterAction
                act?.invoke()
                pendingRegisterAction = null
            }
        }
    }

    fun register(
        wsUrl: String,
        sipUsername: String,
        sipPassword: String,
        domain: String,
        displayName: String,
        turnUrl: String? = null,
        turnUser: String? = null,
        turnPass: String? = null,
        forceReconnect: Boolean = false
    ) {
        if (!isValidWssUrl(wsUrl)) {
            DiagnosticLogStore.e(TAG, "Rejected non-WSS or malformed SIP WebSocket URL")
            currentConnectionStatus = ConnectionStatus.DISCONNECTED
            handler.post { listener?.onConnectionStatusChanged(ConnectionStatus.DISCONNECTED) }
            return
        }
        fun buildScript(force: Boolean): String =
            "initUA(${JSONObject.quote(wsUrl)}, ${JSONObject.quote(sipUsername)}, ${JSONObject.quote(sipPassword)}, " +
                "${JSONObject.quote(domain)}, ${JSONObject.quote(displayName)}, " +
                "${turnUrl?.let { JSONObject.quote(it) } ?: "null"}, " +
                "${turnUser?.let { JSONObject.quote(it) } ?: "null"}, " +
                "${turnPass?.let { JSONObject.quote(it) } ?: "null"}, " +
                "$force);"

        val action = {
            Log.d(TAG, "Evaluating initUA script in WebView (forceReconnect=$forceReconnect)")
            webView?.evaluateJavascript(buildScript(forceReconnect), null)
            Unit
        }
        lastRegisterAction = {
            Log.d(TAG, "Evaluating initUA script in WebView (replay)")
            webView?.evaluateJavascript(buildScript(false), null)
            Unit
        }

        handler.post {
            if (isEngineReady) {
                action()
            } else {
                Log.d(TAG, "Engine not ready yet, queuing register action")
                pendingRegisterAction = action
            }
        }
    }

    /** [force]: send a REGISTER even when the engine believes it is registered (watchdog). */
    fun reRegister(force: Boolean = false) {
        handler.post {
            if (!isEngineReady) return@post
            Log.d(TAG, "Triggering reRegister in WebView (force=$force)")
            webView?.evaluateJavascript("if (typeof reRegister === 'function') reRegister($force);", null)
        }
    }

    /** The default network changed: a call in progress renews its ICE path (Wi-Fi <-> mobile). */
    fun onNetworkChanged() {
        handler.post {
            if (!isEngineReady) return@post
            webView?.evaluateJavascript("if (typeof onNetworkChanged === 'function') onNetworkChanged();", null)
        }
    }

    fun checkEngineStatus() {
        handler.post {
            if (!isEngineReady) return@post
            webView?.evaluateJavascript("if (typeof checkEngineStatus === 'function') checkEngineStatus();", null)
        }
    }

    fun makeCall(
        targetNumber: String,
        domain: String,
        turnUrl: String? = null,
        turnUser: String? = null,
        turnPass: String? = null,
        displayName: String? = null,
        video: VideoLimits? = null
    ) {
        activeCallerName = if (!displayName.isNullOrEmpty()) displayName else targetNumber
        activeCallerNumber = targetNumber
        localRingbackAllowed = false
        currentCallStatus = CallStatus.CONNECTING
        listener?.onCallStatusChanged(CallStatus.CONNECTING)

        handler.post {
            val script = "makeCall(${JSONObject.quote(targetNumber)}, ${JSONObject.quote(domain)}, " +
                    "${turnUrl?.let { JSONObject.quote(it) } ?: "null"}, " +
                    "${turnUser?.let { JSONObject.quote(it) } ?: "null"}, " +
                    "${turnPass?.let { JSONObject.quote(it) } ?: "null"}, ${video?.toJs() ?: "null"});"
            webView?.evaluateJavascript(script, null)
        }
    }

    fun answerCall(video: VideoLimits? = null) {
        localRingbackAllowed = false
        handler.post {
            webView?.evaluateJavascript("answerCall(${video?.toJs() ?: "null"});", null)
        }
    }

    fun toggleCamera(enabled: Boolean) {
        handler.post { webView?.evaluateJavascript("toggleCamera($enabled);", null) }
    }

    fun switchCamera() {
        handler.post { webView?.evaluateJavascript("switchCamera();", null) }
    }

    /**
     * Video calls: the engine's WebView (normally in no window) is placed in
     * the call screen's [container] so its video elements show; the call
     * and the SIP connection keep running in it unchanged.
     */
    fun attachVideoView(container: ViewGroup) {
        handler.post {
            val wv = webView ?: return@post
            if (wv.parent === container) return@post
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.setBackgroundColor(android.graphics.Color.BLACK)
            container.addView(wv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    /**
     * Back to no window (call ended or the call screen closes).
     *
     * Why the extra calls: when the call screen goes to the background (screen
     * off, home button) the WebView is told its window became invisible before
     * it is removed, and it keeps that state in no window. Chromium then treats
     * the page as hidden and throttles or stops its timers, so JsSIP stopped
     * refreshing the registration after a video call and calls no longer rang
     * (Android 1.0.65–1.0.69). Restoring "visible" returns it to the state it
     * had before the first video call.
     */
    fun detachVideoView(container: ViewGroup) {
        handler.post {
            val wv = webView ?: return@post
            if (wv.parent === container) container.removeView(wv)
            if (wv.parent == null) {
                wv.dispatchWindowVisibilityChanged(View.VISIBLE)
                wv.onResume()
                wv.resumeTimers()
            }
        }
    }

    /**
     * Throws the WebView away and starts a new one, which registers again with
     * the last credentials. For a JavaScript engine that stopped answering
     * (frozen renderer): it cannot be repaired from outside.
     */
    fun restart(reason: String) {
        handler.post {
            if (isRestarting) {
                Log.d(TAG, "Restart already in progress; ignoring duplicate request ($reason)")
                return@post
            }
            Log.w(TAG, "Restarting the engine: $reason")
            isRestarting = true
            isEngineReady = false
            pendingRegisterAction = null
            currentConnectionStatus = ConnectionStatus.DISCONNECTED
            listener?.onConnectionStatusChanged(ConnectionStatus.DISCONNECTED)
            val wv = webView
            webView = null
            try {
                (wv?.parent as? ViewGroup)?.removeView(wv)
                wv?.destroy()
            } catch (e: Exception) {
                Log.e(TAG, "Error destroying stuck WebView", e)
            }
            // initWebView → onEngineReady → lastRegisterAction (initUA) again.
            handler.postDelayed({ initWebView() }, 500)
        }
    }

    fun hangupCall() {
        localRingbackAllowed = false
        handler.post {
            webView?.evaluateJavascript("hangupCall();", null)
        }
        currentCallStatus = CallStatus.IDLE
        listener?.onCallStatusChanged(CallStatus.IDLE)
    }

    fun rejectCall() {
        localRingbackAllowed = false
        handler.post {
            webView?.evaluateJavascript("rejectCall();", null)
        }
        currentCallStatus = CallStatus.IDLE
        listener?.onCallStatusChanged(CallStatus.IDLE)
    }

    fun sendDtmf(digit: String) {
        handler.post {
            val script = "sendDtmf(${JSONObject.quote(digit)});"
            webView?.evaluateJavascript(script, null)
        }
    }

    fun toggleMute(isMuted: Boolean) {
        handler.post {
            webView?.evaluateJavascript("toggleMute($isMuted);", null)
        }
    }

    fun toggleHold(isHold: Boolean) {
        handler.post {
            webView?.evaluateJavascript("toggleHold($isHold);", null)
        }
        if (isHold) {
            currentCallStatus = CallStatus.ON_HOLD
            listener?.onCallStatusChanged(CallStatus.ON_HOLD)
        } else {
            currentCallStatus = CallStatus.ACTIVE
            listener?.onCallStatusChanged(CallStatus.ACTIVE)
        }
    }

    fun transferCall(targetNumber: String, domain: String) {
        handler.post {
            val clean = targetNumber.replace(Regex("[^0-9*#+]"), "")
            val script = "transferCall(${JSONObject.quote(clean)}, ${JSONObject.quote(domain)});"
            Log.d(TAG, "Evaluating transferCall script in WebView")
            webView?.evaluateJavascript(script, null)
        }
    }

    fun destroy() {
        handler.post {
            isRestarting = false
            isEngineReady = false
            pendingRegisterAction = null
            lastRegisterAction = null
            val wv = webView
            webView = null
            if (wv != null) {
                wv.evaluateJavascript("destroyUA();") {
                    handler.postDelayed({
                        try {
                            wv.destroy()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error destroying WebView", e)
                        }
                    }, 300)
                }
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun log(message: String?) {
            DiagnosticLogStore.d(TAG, "[JsSIP] ${message.orEmpty()}")
        }

        @JavascriptInterface
        fun onEngineReady() {
            DiagnosticLogStore.i(TAG, "AndroidBridge.onEngineReady received from JS")
            triggerEngineReady()
        }

        @JavascriptInterface
        fun onStatusChanged(status: String?) {
            val raw = status.orEmpty()
            if (raw == "CONNECTED") lastRegisteredMs = android.os.SystemClock.elapsedRealtime()
            val connStatus = when (raw) {
                "CONNECTED" -> ConnectionStatus.CONNECTED
                "CONNECTING" -> ConnectionStatus.CONNECTING
                else -> ConnectionStatus.DISCONNECTED
            }
            if (currentConnectionStatus != connStatus) {
                DiagnosticLogStore.i(TAG, "SIP status -> $connStatus (raw=$raw)")
            }
            currentConnectionStatus = connStatus
            handler.post { listener?.onConnectionStatusChanged(connStatus) }
        }

        @JavascriptInterface
        fun onAuthFailed(code: Int, cause: String?) {
            DiagnosticLogStore.w(TAG, "SIP authentication rejected (code=$code, cause=${cause.orEmpty()})")
            currentConnectionStatus = ConnectionStatus.DISCONNECTED
            handler.post { listener?.onConnectionStatusChanged(ConnectionStatus.DISCONNECTED) }
        }

        @JavascriptInterface
        fun onTransferState(state: String?, detail: String?) {
            DiagnosticLogStore.i(TAG, "SIP transfer state=${state.orEmpty()} detail=${detail.orEmpty()}")
        }

        @JavascriptInterface
        fun onHoldStateChanged(held: Boolean) {
            if (currentCallStatus == CallStatus.ACTIVE || currentCallStatus == CallStatus.ON_HOLD) {
                val next = if (held) CallStatus.ON_HOLD else CallStatus.ACTIVE
                if (currentCallStatus != next) {
                    currentCallStatus = next
                    handler.post { listener?.onCallStatusChanged(next) }
                }
            }
        }

        @JavascriptInterface
        fun onConsultStateChanged(state: String?, detail: String?) {
            DiagnosticLogStore.i(TAG, "SIP consult state=${state.orEmpty()} detail=${detail.orEmpty()}")
        }

        @JavascriptInterface
        fun onStatusQueryResponse(isRegistered: Boolean, isConnected: Boolean) {
            DiagnosticLogStore.d(TAG, "onStatusQueryResponse: isRegistered=$isRegistered, isConnected=$isConnected")
            if (isRegistered && currentConnectionStatus != ConnectionStatus.CONNECTED) {
                currentConnectionStatus = ConnectionStatus.CONNECTED
                handler.post { listener?.onConnectionStatusChanged(ConnectionStatus.CONNECTED) }
            } else if (!isConnected && currentConnectionStatus != ConnectionStatus.DISCONNECTED) {
                DiagnosticLogStore.w(TAG, "Watchdog detected socket disconnected: updating to DISCONNECTED")
                currentConnectionStatus = ConnectionStatus.DISCONNECTED
                handler.post { listener?.onConnectionStatusChanged(ConnectionStatus.DISCONNECTED) }
            } else if (!isRegistered && isConnected) {
                DiagnosticLogStore.d(TAG, "Socket connected but SIP not registered yet; triggering reRegister()")
                reRegister()
            }
        }

        @JavascriptInterface
        fun onCameraUnavailable() {
            handler.post {
                android.widget.Toast.makeText(context, com.mhrgl.aipbx.util.L10n.str(com.mhrgl.aipbx.R.string.err_camera_unavailable), android.widget.Toast.LENGTH_LONG).show()
            }
        }

        @JavascriptInterface
        fun setIncomingVideo(hasVideo: Boolean) {
            incomingHasVideo = hasVideo
        }

        @JavascriptInterface
        fun onVideoActive(active: Boolean) {
            isVideoActive = active
            handler.post { listener?.onVideoActiveChanged(active) }
        }

        @JavascriptInterface
        fun onIncomingCall(callerName: String?, callerNumber: String?) {
            val safeName = sanitizeCallerField(callerName)
            val safeNumber = sanitizeCallerField(callerNumber)
            DiagnosticLogStore.i(TAG, "Incoming call received (video=$incomingHasVideo)")
            activeCallerName = safeName
            activeCallerNumber = safeNumber
            localRingbackAllowed = false
            currentCallStatus = CallStatus.RINGING_INCOMING
            handler.post {
                listener?.onCallStatusChanged(CallStatus.RINGING_INCOMING)
                listener?.onIncomingCall(safeName, safeNumber)
            }
        }

        @JavascriptInterface
        fun onCallProgress() = onProgressWithRingback(true)

        @JavascriptInterface
        fun onProgressWithRingback(localTone: Boolean) {
            if (currentCallStatus == CallStatus.CONNECTING || currentCallStatus == CallStatus.RINGING_OUTGOING) {
                localRingbackAllowed = localTone
                currentCallStatus = CallStatus.RINGING_OUTGOING
                handler.post {
                    if (currentCallStatus == CallStatus.RINGING_OUTGOING) {
                        listener?.onCallStatusChanged(CallStatus.RINGING_OUTGOING)
                    }
                }
            }
        }

        @JavascriptInterface
        fun onCallConfirmed() {
            DiagnosticLogStore.i(TAG, "Call confirmed (ACTIVE)")
            if (currentCallStatus != CallStatus.ACTIVE) {
                currentCallStatus = CallStatus.ACTIVE
                handler.post { listener?.onCallStatusChanged(CallStatus.ACTIVE) }
            }
        }

        @JavascriptInterface
        fun onRemoteAudioPlaying() {
            // Early media (SIP 183) can play audio before 200 OK; rely on onCallConfirmed() for ACTIVE transition.
            Log.d(TAG, "Remote audio started playing in WebView (callStatus=$currentCallStatus)")
        }

        @JavascriptInterface
        fun onCallEnded(cause: String?) {
            val safeCause = cause.orEmpty().ifEmpty { "ENDED" }
            DiagnosticLogStore.i(TAG, "Call ended: cause=$safeCause")
            localRingbackAllowed = false
            currentCallStatus = CallStatus.ENDED
            handler.post {
                listener?.onCallStatusChanged(CallStatus.ENDED)
                // Return to idle after a brief moment
                handler.postDelayed({
                    if (currentCallStatus == CallStatus.ENDED) {
                        currentCallStatus = CallStatus.IDLE
                        listener?.onCallStatusChanged(CallStatus.IDLE)
                    }
                }, 1000)
            }
        }
    }

    companion object {
        private const val TAG = "SipWebRtcEngine"
        private const val APP_ASSETS_HOST = "appassets.androidplatform.net"
        private val ALLOWED_ASSET_PATHS = setOf(
            "/assets/phone_engine.html",
            "/assets/aipbx-sip-core.js",
            "/assets/jssip.min.js"
        )
        private val ALLOWED_MEDIA_PERMISSIONS = setOf(
            PermissionRequest.RESOURCE_AUDIO_CAPTURE,
            PermissionRequest.RESOURCE_VIDEO_CAPTURE
        )

        internal fun isValidWssUrl(rawUrl: String?): Boolean {
            val s = rawUrl?.trim() ?: return false
            if (s.isEmpty() || s.any { it.code < 0x20 || it.code == 0x7F }) return false
            val uri = runCatching { Uri.parse(s) }.getOrNull() ?: return false
            return uri.scheme.equals("wss", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null
        }

        private fun sanitizeCallerField(raw: String?): String =
            raw.orEmpty().replace(Regex("[\\r\\n\\x00-\\x1F\\x7F]"), " ").trim().take(128)

        private fun isAllowedEngineOrigin(origin: Uri?): Boolean =
            origin != null &&
                origin.scheme.equals("https", ignoreCase = true) &&
                origin.host.equals(APP_ASSETS_HOST, ignoreCase = true) &&
                origin.userInfo == null &&
                (origin.port == -1 || origin.port == 443)

        private fun isAllowedEngineUrl(url: Uri?): Boolean =
            isAllowedEngineOrigin(url) &&
                url?.path in ALLOWED_ASSET_PATHS
    }
}
