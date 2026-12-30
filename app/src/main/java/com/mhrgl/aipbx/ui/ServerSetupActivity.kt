package com.mhrgl.aipbx.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ApiClient
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.databinding.ActivityServerSetupBinding
import com.mhrgl.aipbx.util.DiagnosticLogBuffer
import com.mhrgl.aipbx.util.DisclaimerPrompt
import com.mhrgl.aipbx.util.L10n
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServerSetupActivity : BaseActivity() {

    private lateinit var binding: ActivityServerSetupBinding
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

        // Check for previous crash log
        checkCrashReport()

        // If user already configured server and is logged in, jump directly to Dialer
        if (prefs.isLoggedIn) {
            startActivity(Intent(this, DialerActivity::class.java))
            finish()
            return
        }

        binding = ActivityServerSetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        DisclaimerPrompt.showIfNeeded(this)

        // Edge-to-edge WindowInsets support
        applyEdgeToEdgeInsets(binding.root, consumeIme = true)

        binding.btnQrScan.setOnClickListener {
            qrScanLauncher.launch(AuthUiHelper.buildQrScanOptions(this, R.string.qr_prompt_setup))
        }

        binding.etServerUrl.setText(prefs.serverUrl)
        binding.tvVersion.text = AuthUiHelper.formatVersionLabel(this)
        binding.btnLanguage.text = "🌐 " + L10n.displayName()
        binding.btnLanguage.setOnClickListener { L10n.showPicker(this) }

        binding.btnConnect.setOnClickListener {
            val url = binding.etServerUrl.text.toString().trim()
            if (!url.startsWith("https://", ignoreCase = true)) {
                showError(getString(R.string.err_invalid_url))
                return@setOnClickListener
            }
            testServerConnection(url)
        }
    }

    private fun testServerConnection(url: String) {
        binding.progressBar.visibility = View.VISIBLE
        binding.tvError.visibility = View.GONE
        binding.btnConnect.isEnabled = false

        lifecycleScope.launch {
            val result = apiClient.ping(url)
            binding.progressBar.visibility = View.GONE
            binding.btnConnect.isEnabled = true

            result.onSuccess { info ->
                prefs.serverUrl = url
                info.brandTitle?.ifEmpty { null }?.let { prefs.brandTitle = it }
                    ?: info.siteTitle?.ifEmpty { null }?.let { prefs.brandTitle = it }
                info.brandSub?.ifEmpty { null }?.let { prefs.brandSubtitle = it }
                BrandLook.update(this@ServerSetupActivity, prefs, apiClient, info)

                // Navigate to Login screen
                val intent = Intent(this@ServerSetupActivity, LoginActivity::class.java)
                startActivity(intent)
                finish()
            }.onFailure { error ->
                showError("${getString(R.string.err_connection_failed)}\n(${error.localizedMessage})")
            }
        }
    }

    private fun checkCrashReport() {
        val crashFile = File(filesDir, "last_crash.txt")
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                try {
                    if (crashFile.exists()) {
                        val txt = DiagnosticLogBuffer.sanitize(crashFile.readText())
                        crashFile.delete()
                        txt
                    } else null
                } catch (_: Exception) {
                    null
                }
            }
            if (!report.isNullOrBlank() && !isFinishing && !isDestroyed) {
                AlertDialog.Builder(this@ServerSetupActivity)
                    .setTitle(getString(R.string.crash_report_title))
                    .setMessage(report)
                    .setPositiveButton(getString(R.string.ui_close), null)
                    .show()
            }
        }
    }

    private fun handleScannedQr(qrData: String) {
        val payload = AuthUiHelper.parseQrLoginPayload(this, qrData, ::showError) ?: return
        AuthUiHelper.confirmServerThen(
            activity = this,
            prefs = prefs,
            serverUrl = payload.serverUrl,
            onError = ::showError
        ) { replace ->
            AuthUiHelper.performQrLogin(
                activity = this,
                prefs = prefs,
                apiClient = apiClient,
                serverUrl = payload.serverUrl,
                qrToken = payload.qrToken,
                replaceSession = replace,
                setLoading = { loading ->
                    binding.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
                    if (loading) binding.tvError.visibility = View.GONE
                    binding.btnConnect.isEnabled = !loading
                    binding.btnQrScan.isEnabled = !loading
                },
                onError = ::showError
            )
        }
    }


    private fun showError(msg: String) {
        binding.tvError.text = msg
        binding.tvError.visibility = View.VISIBLE
    }
}
