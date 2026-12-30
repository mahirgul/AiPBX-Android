package com.mhrgl.aipbx.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ApiClient
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.data.parseQrServerHost
import com.mhrgl.aipbx.databinding.ActivityLoginBinding
import com.mhrgl.aipbx.model.OtpRequiredException
import com.mhrgl.aipbx.service.SessionExpiry
import com.mhrgl.aipbx.util.DisclaimerPrompt
import com.mhrgl.aipbx.util.L10n
import kotlinx.coroutines.launch

class LoginActivity : BaseActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var prefs: AppPreferences
    private val apiClient = ApiClient()

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val content = result.contents
        if (!content.isNullOrEmpty()) {
            handleScannedQr(content)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPreferences.getInstance(this)

        // Prevent external apps from launching exported LoginActivity to spoof session-expired banners over an active session.
        if (prefs.isLoggedIn && intent?.data == null) {
            startActivity(Intent(this, DialerActivity::class.java))
            finish()
            return
        }

        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        DisclaimerPrompt.showIfNeeded(this)

        // Edge-to-edge WindowInsets support
        applyEdgeToEdgeInsets(binding.root, consumeIme = true)

        if (!prefs.isLoggedIn && intent.getBooleanExtra(SessionExpiry.EXTRA_SESSION_EXPIRED, false)) {
            showError(L10n.str(R.string.session_expired_text))
        }

        binding.tvCurrentServer.text = prefs.serverUrl
        binding.tvBrandTitle.text = prefs.brandTitle
        binding.tvBrandSubtitle.text = prefs.brandSubtitle.ifEmpty { getString(R.string.default_brand_sub) }
        showBrand()
        // The company may have changed its logo since this server was set up.
        prefs.serverUrl.takeIf { it.isNotBlank() }?.let { url ->
            lifecycleScope.launch {
                apiClient.ping(url).onSuccess { info ->
                    if (BrandLook.update(this@LoginActivity, prefs, apiClient, info)) showBrand()
                }
            }
        }

        binding.tvVersion.text = AuthUiHelper.formatVersionLabel(this)

        binding.btnLanguage.text = "🌐 " + L10n.displayName()
        binding.btnLanguage.setOnClickListener { L10n.showPicker(this) }
        binding.btnChangeServer.setOnClickListener {
            startActivity(Intent(this, ServerSetupActivity::class.java))
            finish()
        }

        binding.tvPrivacyPolicy.setOnClickListener {
            try {
                val url = getString(R.string.privacy_policy_url)
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
                // Browser not found
            }
        }

        binding.btnLogin.setOnClickListener {
            val username = binding.etUsername.text.toString().trim()
            val password = binding.etPassword.text.toString()

            if (username.isEmpty() || password.isEmpty()) {
                showError(getString(R.string.err_enter_credentials))
                return@setOnClickListener
            }

            performLogin(username, password)
        }

        binding.btnGoogleLogin.setOnClickListener {
            val serverUrl = prefs.serverUrl.trim().trimEnd('/')
            if (!serverUrl.startsWith("https://", ignoreCase = true)) {
                showError(getString(R.string.err_set_server_first))
                return@setOnClickListener
            }
            try {
                val googleAuthUrl = "$serverUrl/auth/google?mobile=1"
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(googleAuthUrl))
                startActivity(intent)
            } catch (e: Exception) {
                showError(getString(R.string.err_browser, e.message))
            }
        }

        binding.btnQrLogin.setOnClickListener {
            qrScanLauncher.launch(AuthUiHelper.buildQrScanOptions(this, R.string.qr_prompt_login))
        }

        handleAuthDeepLink(intent)
    }

    private fun handleScannedQr(qrData: String) {
        val payload = AuthUiHelper.parseQrLoginPayload(this, qrData, ::showError) ?: return
        // Always confirm & sign out previous session if already logged in (even on the same server)
        // or when connecting to a different server.
        if (!prefs.isLoggedIn && payload.serverUrl.equals(prefs.serverUrl.trim().trimEnd('/'), ignoreCase = true)) {
            performQrLogin(payload.serverUrl, payload.qrToken, replaceSession = false)
        } else {
            confirmServerThen(payload.serverUrl) { replace ->
                performQrLogin(payload.serverUrl, payload.qrToken, replace)
            }
        }
    }

    private fun performQrLogin(serverUrl: String, qrToken: String, replaceSession: Boolean = false) {
        AuthUiHelper.performQrLogin(
            activity = this,
            prefs = prefs,
            apiClient = apiClient,
            serverUrl = serverUrl,
            qrToken = qrToken,
            replaceSession = replaceSession,
            setLoading = { loading ->
                binding.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
                if (loading) binding.tvError.visibility = View.GONE
                binding.btnLogin.isEnabled = !loading
                binding.btnQrLogin.isEnabled = !loading
            },
            onServerUpdated = { updatedUrl ->
                binding.tvCurrentServer.text = updatedUrl
            },
            onError = ::showError
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthDeepLink(intent)
    }

    private fun handleAuthDeepLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (!uri.scheme.equals("aipbx", ignoreCase = true)) return
        // The same link (e.g. after a screen rotation) must not be handled twice.
        intent.data = null

        when (uri.host?.lowercase()) {
            // Invitation email / mobile sign-in page: aipbx://login?server=…&token=…
            "login" -> {
                val serverUrl = uri.getQueryParameter("server")?.trim()?.trimEnd('/') ?: ""
                val token = uri.getQueryParameter("token")?.trim() ?: ""
                if (parseQrServerHost(serverUrl) == null || token.isEmpty()) {
                    showError(getString(R.string.err_login_link))
                    return
                }
                confirmServerThen(serverUrl) { replace -> performQrLogin(serverUrl, token, replace) }
            }
            // Returning from Google sign-in: aipbx://auth?success=1&code=…
            // The server no longer sends the sign-in data (token + SIP password) in the URL;
            // a single-use code is exchanged on the server where we STARTED the sign-in.
            //
            // Any web page can open this address. A link from someone else, carrying
            // a code of their own account, must not silently replace the session on
            // this phone (calls and chat would then go to that account), and its
            // "error" text must not appear as if this app had written it.
            // This callback has no bound nonce, so confirmation is always required.
            "auth" -> {
                if (uri.getQueryParameter("success") == "1") {
                    val code = uri.getQueryParameter("code")
                    val serverUrl = prefs.serverUrl.trim().trimEnd('/')
                    if (code.isNullOrEmpty() || parseQrServerHost(serverUrl) == null) {
                        showError(getString(R.string.err_google_incomplete))
                    } else {
                        confirmServerThen(serverUrl) { replace -> performQrLogin(serverUrl, code, replace) }
                    }
                } else {
                    showError(getString(R.string.err_google_login))
                }
            }
        }
    }

    private fun confirmServerThen(serverUrl: String, onConfirmed: (replaceSession: Boolean) -> Unit) {
        AuthUiHelper.confirmServerThen(
            activity = this,
            prefs = prefs,
            serverUrl = serverUrl,
            onError = ::showError,
            onConfirmed = onConfirmed
        )
    }

    private fun performLogin(user: String, pass: String, otp: String? = null) {
        binding.progressBar.visibility = View.VISIBLE
        binding.tvError.visibility = View.GONE
        binding.btnLogin.isEnabled = false

        lifecycleScope.launch {
            val result = apiClient.login(prefs.serverUrl, user, pass, otp)
            binding.progressBar.visibility = View.GONE
            binding.btnLogin.isEnabled = true

            result.onSuccess { response ->
                AuthUiHelper.completeLoginSession(this@LoginActivity, prefs, response)
            }.onFailure { error ->
                if (error is OtpRequiredException) {
                    askOtp(user, pass, error.message ?: "")
                } else {
                    showError(error.localizedMessage ?: getString(R.string.err_login_failed))
                }
            }
        }
    }

    /** Accounts with two-step verification: asks for the 6-digit code from the authenticator app. */
    private fun askOtp(user: String, pass: String, message: String) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            hint = "123456"
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.otp_title))
            .setMessage(message)
            .setView(container)
            .setPositiveButton(getString(R.string.btn_login_short)) { _, _ ->
                val code = input.text.toString().trim()
                if (code.length == 6) performLogin(user, pass, code) else showError(getString(R.string.err_otp_6_digits))
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
        input.requestFocus()
    }


    private fun showError(msg: String) {
        binding.tvError.text = msg
        binding.tvError.visibility = View.VISIBLE
    }

    private fun showBrand() {
        BrandLook.applyLogo(binding.ivLoginLogo, prefs)
        BrandLook.applyColor(prefs, binding.tvBrandTitle, binding.btnLogin)
    }
}
