package com.mhrgl.aipbx.data

import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.util.L10n
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray
import com.mhrgl.aipbx.model.*
import java.io.File
import java.util.concurrent.TimeUnit

class ApiClient(private val prefsProvider: (() -> AppPreferences?)? = null) {

    companion object {
        /** Called when the server rejects the saved session even after a refresh; set by AiPbxApp. */
        @Volatile
        var onSessionRejected: ((AuthSession, String?) -> Unit)? = null
    }

    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    // Certificate validation is left to the PLATFORM — there is no bypass here.
    private inline fun <reified T> safeFromJson(body: String): T? =
        if (body.isBlank()) null else try {
            gson.fromJson(body, T::class.java)
        } catch (_: Exception) {
            null
        }

    private val rawClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            // The server answers (errors, role names) in the language picked in the app.
            .addInterceptor(Interceptor { chain ->
                val lang = try { L10n.current() } catch (e: Exception) { L10n.EN }
                chain.proceed(chain.request().newBuilder().header("X-App-Language", lang).build())
            })
            .build()
    }

    // Mobile session requests go directly to the configured API. A redirect
    // can otherwise produce another request after OkHttp strips Authorization.
    private val sessionTransport by lazy {
        mobileSessionTransport(rawClient)
    }

    private val refreshInterceptor by lazy {
        SessionRefreshInterceptor(sessionTransport, { prefsProvider?.invoke() }) { session, reason ->
            onSessionRejected?.invoke(session, reason)
        }
    }

    private val client: OkHttpClient by lazy {
        sessionTransport.newBuilder().addInterceptor(refreshInterceptor).build()
    }

    suspend fun refreshSavedSession(expected: AuthSession): Boolean = withContext(Dispatchers.IO) {
        if (expected.serverUrl.toHttpUrlOrNull()?.isHttps != true) return@withContext false
        val prefs = prefsProvider?.invoke() ?: return@withContext false
        refreshInterceptor.refreshIfCurrent(prefs, expected) != null
    }

    suspend fun ping(baseUrl: String): Result<ServerInfo> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/ping.php")
            val request = Request.Builder()
                .url(endpoint)
                .get()
                .build()

            sessionTransport.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception(L10n.str(R.string.api_no_response, response.code)))
                }
                val info = safeFromJson<ServerInfo>(body)
                if (info != null && info.success) {
                    Result.success(info)
                } else {
                    Result.failure(Exception(L10n.str(R.string.api_invalid_response)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** A small public file of the server (the brand logo); null when missing or larger than [maxBytes]. */
    suspend fun download(url: String, maxBytes: Int = 2 * 1024 * 1024): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val endpoint = url.toHttpUrlOrNull() ?: return@withContext null
            if (!endpoint.isHttps) return@withContext null
            sessionTransport.newCall(Request.Builder().url(endpoint).get().build()).execute().use { response ->
                val body = response.body ?: return@use null
                if (!response.isSuccessful || body.contentLength() > maxBytes) return@use null
                val bytes = body.byteStream().readNBytesCompat(maxBytes + 1)
                if (bytes.size > maxBytes) null else bytes
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    suspend fun login(baseUrl: String, userOrExt: String, pass: String, otp: String? = null): Result<LoginResponse> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/api/mobile/login.php")

                val jsonBody = JSONObject().apply {
                    put("username", userOrExt.trim())
                    put("password", pass.trim())
                    put("device_name", "Android-${android.os.Build.MODEL}")
                    if (!otp.isNullOrBlank()) put("otp", otp.trim())
                }.toString()

                val request = Request.Builder()
                    .url(endpoint)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                sessionTransport.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val result: LoginResponse? = safeFromJson<LoginResponse>(body)
                    if (response.isSuccessful && result != null && result.success) {
                        Result.success(result)
                    } else if (result?.otpRequired == true) {
                        Result.failure(com.mhrgl.aipbx.model.OtpRequiredException(result.error ?: L10n.str(R.string.api_otp_required)))
                    } else {
                        val errMsg = result?.error ?: L10n.str(R.string.api_login_failed, response.code)
                        Result.failure(Exception(errMsg))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun googleLogin(baseUrl: String, idToken: String): Result<LoginResponse> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/api/mobile/google_login.php")

                val jsonBody = JSONObject().apply {
                    put("id_token", idToken.trim())
                    put("device_name", "Android-${android.os.Build.MODEL}")
                }.toString()

                val request = Request.Builder()
                    .url(endpoint)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                sessionTransport.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val result = safeFromJson<LoginResponse>(body)
                    if (response.isSuccessful && result != null && result.success) {
                        Result.success(result)
                    } else {
                        val errMsg = result?.error ?: L10n.str(R.string.api_google_failed, response.code)
                        Result.failure(Exception(errMsg))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun qrLogin(baseUrl: String, qrToken: String): Result<LoginResponse> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/api/mobile/qr_login.php")

                val jsonBody = JSONObject().apply {
                    put("qr_token", qrToken.trim())
                    put("device_name", "Android-${android.os.Build.MODEL}")
                }.toString()

                val request = Request.Builder()
                    .url(endpoint)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                sessionTransport.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val result = safeFromJson<LoginResponse>(body)
                    if (response.isSuccessful && result != null && result.success) {
                        Result.success(result)
                    } else {
                        val errMsg = result?.error ?: L10n.str(R.string.api_qr_failed, response.code)
                        Result.failure(Exception(errMsg))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }



    /** Messages of the user's own mailbox, newest first. */
    suspend fun getVoicemail(baseUrl: String, token: String): Result<VoicemailResponse> = withContext(Dispatchers.IO) {
        try {
            val request = mobileBearerRequest(httpsEndpoint(baseUrl, "/api/mobile/voicemail.php"), token)
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val result = safeFromJson<VoicemailResponse>(response.body?.string() ?: "")
                if (response.isSuccessful && result != null && result.success) Result.success(result)
                else Result.failure(Exception(result?.error ?: L10n.str(R.string.vm_load_failed)))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** action "heard" (returns the message's new id) or "delete". */
    suspend fun voicemailAction(baseUrl: String, token: String, action: String, id: String): Result<VoicemailResponse> =
        withContext(Dispatchers.IO) {
            try {
                val body = JSONObject().put("action", action).put("id", id).toString()
                val request = mobileBearerRequest(httpsEndpoint(baseUrl, "/api/mobile/voicemail.php"), token)
                    .post(body.toRequestBody(jsonMediaType))
                    .build()
                client.newCall(request).execute().use { response ->
                    val result = safeFromJson<VoicemailResponse>(response.body?.string() ?: "")
                    if (response.isSuccessful && result != null && result.success) Result.success(result)
                    else Result.failure(Exception(result?.error ?: "HTTP ${response.code}"))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /**
     * Downloads a message's recording into [target] with this client (session
     * header and the app's TLS settings, which the system media player would not use).
     */
    suspend fun downloadVoicemail(baseUrl: String, token: String, id: String, target: File): Result<File> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/api/mobile/voicemail.php")
                    .newBuilder()
                    .addQueryParameter("action", "play")
                    .addQueryParameter("id", id)
                    .build()
                val request = mobileBearerRequest(endpoint, token).get().build()
                client.newCall(request).execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful || body == null) return@withContext Result.failure(Exception("HTTP ${response.code}"))
                    target.outputStream().use { out -> body.byteStream().copyTo(out) }
                }
                Result.success(target)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun getCallHistory(
        baseUrl: String,
        token: String,
        filter: String = "all",
        query: String? = null,
        limit: Int = 50
    ): Result<CallHistoryResponse> = withContext(Dispatchers.IO) {
        try {
            val endpointBuilder = httpsEndpoint(baseUrl, "/api/mobile/call_history.php")
                .newBuilder()
                .addQueryParameter("filter", filter)
                .addQueryParameter("limit", limit.toString())
            if (!query.isNullOrBlank()) {
                endpointBuilder.addQueryParameter("q", query)
            }
            val request = mobileBearerRequest(endpointBuilder.build(), token)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val result = safeFromJson<CallHistoryResponse>(body)
                if (response.isSuccessful && result != null && result.success) {
                    Result.success(result)
                } else {
                    Result.failure(Exception(L10n.str(R.string.api_history_failed, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Removes calls from the user's own call history (#10), or all of them
     * with [callKeys] = null. Only the list changes: the server keeps the
     * call records (reports, recordings).
     */
    suspend fun hideCalls(
        baseUrl: String,
        token: String,
        callKeys: List<String>?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/call_history.php")
            val payload = JSONObject().apply {
                if (callKeys == null) {
                    put("action", "clear")
                } else {
                    put("action", "hide")
                    put("call_keys", JSONArray(callKeys))
                }
            }.toString()
            val request = mobileBearerRequest(endpoint, token)
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) Result.success(Unit)
                else Result.failure(Exception("HTTP ${response.code}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getContacts(
        baseUrl: String,
        token: String
    ): Result<ContactsResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/contacts.php")
            val request = mobileBearerRequest(endpoint, token)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val result = safeFromJson<ContactsResponse>(body)
                if (response.isSuccessful && result != null && result.success) {
                    Result.success(result)
                } else {
                    Result.failure(Exception(L10n.str(R.string.api_contacts_failed, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getFeatures(
        baseUrl: String,
        token: String
    ): Result<FeaturesResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/features.php")
            val request = mobileBearerRequest(endpoint, token)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val result = safeFromJson<FeaturesResponse>(body)
                if (response.isSuccessful && result != null && result.success) {
                    Result.success(result)
                } else {
                    Result.failure(Exception(L10n.str(R.string.api_features_failed, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAgentStatus(
        baseUrl: String,
        token: String
    ): Result<AgentStatusResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/agent.php")
            val request = mobileBearerRequest(endpoint, token).get().build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val result = safeFromJson<AgentStatusResponse>(body)
                if (response.isSuccessful && result != null && result.success) {
                    Result.success(result)
                } else {
                    Result.failure(Exception(result?.error ?: L10n.str(R.string.api_features_failed, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun postAgentAction(
        baseUrl: String,
        token: String,
        action: String,
        reason: String? = null,
        queueName: String? = null,
        login: Boolean? = null
    ): Result<AgentStatusResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/agent.php")
            val jsonBody = JSONObject().apply {
                put("action", action)
                if (!reason.isNullOrBlank()) put("reason", reason)
                if (!queueName.isNullOrBlank()) put("queue_name", queueName)
                if (login != null) put("login", login)
            }.toString()
            val request = mobileBearerRequest(endpoint, token)
                .post(jsonBody.toRequestBody(jsonMediaType))
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val result = safeFromJson<AgentStatusResponse>(body)
                if (response.isSuccessful && result != null && result.success) {
                    Result.success(result)
                } else {
                    Result.failure(Exception(result?.error ?: L10n.str(R.string.api_settings_failed, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateFeatures(
        baseUrl: String,
        token: String,
        dndEnabled: Boolean,
        callForwardNumber: String,
        cfBusyNumber: String = "",
        cfNoAnswerNumber: String = "",
        cfNoAnswerTimeout: Int = 20,
        phoneMode: String = "both"
    ): Result<FeaturesResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/features.php")

            val jsonBody = JSONObject().apply {
                put("dnd_enabled", dndEnabled)
                put("call_forward_number", callForwardNumber.trim())
                put("cf_busy_number", cfBusyNumber.trim())
                put("cf_noanswer_number", cfNoAnswerNumber.trim())
                put("cf_noanswer_timeout", cfNoAnswerTimeout)
                put("allowed_phone_mode", phoneMode)
            }.toString()

            val request = mobileBearerRequest(endpoint, token)
                .post(jsonBody.toRequestBody(jsonMediaType))
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val result = safeFromJson<FeaturesResponse>(body)
                if (response.isSuccessful && result != null && result.success) {
                    Result.success(result)
                } else {
                    Result.failure(Exception(result?.message ?: L10n.str(R.string.api_settings_failed, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun registerFcmToken(
        baseUrl: String,
        token: String,
        fcmToken: String,
        deviceId: String? = null,
        deviceName: String? = null
    ): Result<FcmTokenResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/fcm_token.php")

            val jsonBody = JSONObject().apply {
                put("fcm_token", fcmToken.trim())
                put("device_id", deviceId ?: android.os.Build.ID)
                put("device_name", deviceName ?: "Android-${android.os.Build.MODEL}")
                put("platform", "android")
                put("app_version", com.mhrgl.aipbx.BuildConfig.VERSION_NAME)
            }.toString()

            val request = mobileBearerRequest(endpoint, token)
                .post(jsonBody.toRequestBody(jsonMediaType))
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val result = safeFromJson<FcmTokenResponse>(body)
                if (response.isSuccessful && result != null && result.success) {
                    Result.success(result)
                } else {
                    Result.failure(Exception(L10n.str(R.string.api_fcm_token_failed, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun unregisterFcmToken(
        baseUrl: String,
        token: String,
        deviceId: String? = null,
        fcmToken: String? = null
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/fcm_token.php")

            val jsonBody = JSONObject().apply {
                if (!deviceId.isNullOrEmpty()) put("device_id", deviceId)
                if (!fcmToken.isNullOrEmpty()) put("fcm_token", fcmToken)
            }.toString()

            val request = mobileBearerRequest(endpoint, token)
                .delete(jsonBody.toRequestBody(jsonMediaType))
                .build()

            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Result.success(true)
                } else {
                    Result.failure(Exception("Failed to unregister FCM token: ${response.code}"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun refreshToken(baseUrl: String, token: String): Result<LoginResponse> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/api/mobile/refresh.php")

                val request = mobileBearerRequest(endpoint, token)
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val result = safeFromJson<LoginResponse>(body)
                    if (response.isSuccessful && result != null && result.success) {
                        Result.success(result)
                    } else {
                        val errMsg = result?.error ?: L10n.str(R.string.api_token_failed, response.code)
                        if (response.code == 401 || response.code == 403) {
                            Result.failure(com.mhrgl.aipbx.model.SessionExpiredException(errMsg))
                        } else {
                            Result.failure(Exception(errMsg))
                        }
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    // --- CHAT API METHODS ---

    suspend fun getChatConversations(baseUrl: String, token: String): Result<List<ChatConversation>> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations")

                val request = mobileBearerRequest(endpoint, token)
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<ChatConversationsResponse>(body)
                    if (response.isSuccessful && res != null && res.success) {
                        Result.success(res.conversations ?: emptyList())
                    } else {
                        Result.failure(Exception(L10n.str(R.string.api_chats_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /** Sends a text message over the chat REST API (no WebSocket needed); returns the saved message id. */
    suspend fun sendChatText(baseUrl: String, token: String, convId: Int, text: String): Result<Long> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/messages")
                val payload = JSONObject().apply {
                    put("conversation_id", convId)
                    put("msg_type", "text")
                    put("message", text)
                }.toString()
                val request = mobileBearerRequest(endpoint, token)
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val json = try { JSONObject(body) } catch (e: Exception) { null }
                    if (response.isSuccessful && json?.optBoolean("success") == true) {
                        Result.success(json.optJSONObject("message")?.optLong("id") ?: 0L)
                    } else {
                        Result.failure(Exception(json?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /** Marks a conversation read up to [lastMessageId] over the chat REST API. */
    suspend fun markChatRead(baseUrl: String, token: String, convId: Int, lastMessageId: Long): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/read")
                val payload = JSONObject().apply {
                    put("conversation_id", convId)
                    put("last_message_id", lastMessageId)
                }.toString()
                val request = mobileBearerRequest(endpoint, token)
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) Result.success(Unit) else Result.failure(Exception("HTTP ${response.code}"))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun getChatMessages(baseUrl: String, token: String, convId: Int, limit: Int = 50, beforeId: Long = 0): Result<List<ChatMessage>> =
        withContext(Dispatchers.IO) {
            try {
                val endpointBuilder = httpsEndpoint(baseUrl, "/chat/api/messages")
                    .newBuilder()
                    .addQueryParameter("conversation_id", convId.toString())
                    .addQueryParameter("limit", limit.toString())
                if (beforeId > 0) {
                    endpointBuilder.addQueryParameter("before_id", beforeId.toString())
                }

                val request = mobileBearerRequest(endpointBuilder.build(), token)
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<ChatMessagesResponse>(body)
                    if (response.isSuccessful && res != null && res.success) {
                        Result.success(res.messages ?: emptyList())
                    } else {
                        Result.failure(Exception(L10n.str(R.string.api_messages_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun createDirectChat(baseUrl: String, token: String, targetExt: String): Result<ChatConversation> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/direct")
                val jsonBody = JSONObject().put("target_extension", targetExt).toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<DirectChatResponse>(body)
                    if (response.isSuccessful && res != null && res.success && res.conversation != null) {
                        Result.success(res.conversation)
                    } else {
                        Result.failure(Exception(L10n.str(R.string.api_chat_create_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun uploadChatFile(baseUrl: String, token: String, file: File, mimeType: String): Result<ChatUploadResponse> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/upload")

                val mediaType = mimeType.toMediaTypeOrNull()
                val requestBody = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("file", file.name, file.asRequestBody(mediaType))
                    .build()

                val request = mobileBearerRequest(endpoint, token)
                    .post(requestBody)
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<ChatUploadResponse>(body)
                    if (response.isSuccessful && res != null && res.success) {
                        Result.success(res)
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_upload_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun createGroupChat(
        baseUrl: String,
        token: String,
        title: String,
        description: String? = null,
        avatarUrl: String? = null,
        members: List<String>
    ): Result<ChatConversation> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/group")
                val jsonArr = JSONArray()
                members.forEach { jsonArr.put(it) }

                val jsonBody = JSONObject().apply {
                    put("title", title)
                    if (!description.isNullOrEmpty()) put("description", description)
                    if (!avatarUrl.isNullOrEmpty()) put("avatar_url", avatarUrl)
                    put("members", jsonArr)
                }.toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<GroupChatResponse>(body)
                    if (response.isSuccessful && res != null && res.success && res.conversation != null) {
                        Result.success(res.conversation)
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_group_create_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun getGroupDetails(baseUrl: String, token: String, convId: Int): Result<ChatConversation> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/group")
                    .newBuilder()
                    .addQueryParameter("conversation_id", convId.toString())
                    .build()

                val request = mobileBearerRequest(endpoint, token)
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<GroupChatResponse>(body)
                    if (response.isSuccessful && res != null && res.success && res.conversation != null) {
                        Result.success(res.conversation)
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_group_details_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun updateGroupInfo(
        baseUrl: String,
        token: String,
        convId: Int,
        title: String,
        avatarUrl: String? = null,
        description: String? = null
    ): Result<ChatConversation> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/group/update")

                val jsonBody = JSONObject().apply {
                    put("conversation_id", convId)
                    put("title", title)
                    if (avatarUrl != null) put("avatar_url", avatarUrl)
                    if (description != null) put("description", description)
                }.toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<GroupChatResponse>(body)
                    if (response.isSuccessful && res != null && res.success && res.conversation != null) {
                        Result.success(res.conversation)
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_group_update_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun addGroupMembers(
        baseUrl: String,
        token: String,
        convId: Int,
        extensions: List<String>
    ): Result<List<String>> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/group/members/add")
                val jsonArr = JSONArray()
                extensions.forEach { jsonArr.put(it) }

                val jsonBody = JSONObject().apply {
                    put("conversation_id", convId)
                    put("extensions", jsonArr)
                }.toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<GroupMembersAddedResponse>(body)
                    if (response.isSuccessful && res != null && res.success) {
                        Result.success(res.added ?: emptyList())
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_members_add_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun removeGroupMember(baseUrl: String, token: String, convId: Int, extension: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/group/members/remove")

                val jsonBody = JSONObject().apply {
                    put("conversation_id", convId)
                    put("extension", extension)
                }.toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<GenericChatActionResponse>(body)
                    if (response.isSuccessful && res != null && res.success) {
                        Result.success(true)
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_member_remove_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun updateGroupMemberRole(baseUrl: String, token: String, convId: Int, extension: String, role: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/group/members/role")

                val jsonBody = JSONObject().apply {
                    put("conversation_id", convId)
                    put("extension", extension)
                    put("role", role)
                }.toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<GenericChatActionResponse>(body)
                    if (response.isSuccessful && res != null && res.success) {
                        Result.success(true)
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_role_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun leaveGroup(baseUrl: String, token: String, convId: Int): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/group/leave")

                val jsonBody = JSONObject().apply {
                    put("conversation_id", convId)
                }.toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<GenericChatActionResponse>(body)
                    if (response.isSuccessful && res != null && res.success) {
                        Result.success(true)
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_leave_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /**
     * Deletes your own chat message (REST, so the reason of a refusal comes
     * back). A message that is already deleted counts as success.
     */
    suspend fun deleteChatMessage(baseUrl: String, token: String, messageId: Long): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/messages/delete")
                val jsonBody = JSONObject().apply { put("message_id", messageId) }.toString()
                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful || response.code == 409 -> Result.success(true)
                        response.code == 403 -> Result.failure(Exception(L10n.str(R.string.err_message_delete_not_allowed)))
                        else -> Result.failure(Exception(L10n.str(R.string.api_message_delete_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun deleteGroup(baseUrl: String, token: String, convId: Int): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/group/delete")

                val jsonBody = JSONObject().apply {
                    put("conversation_id", convId)
                }.toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = safeFromJson<GenericChatActionResponse>(body)
                    if (response.isSuccessful && res != null && res.success) {
                        Result.success(true)
                    } else {
                        Result.failure(Exception(res?.error ?: L10n.str(R.string.api_group_delete_failed, response.code)))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun startOrJoinChatCall(
        baseUrl: String,
        token: String,
        conversationId: Int? = null,
        video: Boolean = false,
        callId: Long? = null
    ): Result<ChatCallResponse> =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = httpsEndpoint(baseUrl, "/chat/api/conversations/call")
                val jsonBody = JSONObject().apply {
                    if (callId != null && callId > 0L) {
                        put("call_id", callId)
                    } else {
                        if (conversationId != null) put("conversation_id", conversationId)
                        put("video", video)
                    }
                }.toString()

                val request = mobileBearerRequest(endpoint, token)
                    .post(jsonBody.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    val res = try {
                        if (body.isNotBlank()) safeFromJson<ChatCallResponse>(body) else null
                    } catch (_: Exception) {
                        null
                    }
                    if (response.isSuccessful && res != null && res.success && res.call != null) {
                        Result.success(res)
                    } else {
                        val msg = res?.error?.takeIf { it.isNotBlank() } ?: "Chat call failed (${response.code})"
                        // 410 is how the server says "ended"; its text may change, the code does not.
                        Result.failure(if (response.code == 410) ChatCallEndedException(msg) else Exception(msg))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    // ================= EXTERNAL INBOX (WhatsApp, Telegram, Messenger, SMS) =================

    suspend fun getExternalInbox(
        baseUrl: String,
        token: String,
        channel: String? = null
    ): Result<ExternalInboxListResponse> = withContext(Dispatchers.IO) {
        try {
            val builder = httpsEndpoint(baseUrl, "/api/mobile/external_inbox.php")
                .newBuilder()
                .addQueryParameter("op", "list")
            if (!channel.isNullOrBlank() && channel != "all") {
                builder.addQueryParameter("channel", channel)
            }
            val request = mobileBearerRequest(builder.build(), token).get().build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val res = safeFromJson<ExternalInboxListResponse>(body)
                if (response.isSuccessful && res != null && res.success) {
                    Result.success(res)
                } else {
                    Result.failure(Exception(res?.error ?: L10n.str(R.string.api_no_response, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getExternalThread(
        baseUrl: String,
        token: String,
        channel: String,
        threadId: String,
        before: String? = null
    ): Result<ExternalThreadResponse> = withContext(Dispatchers.IO) {
        try {
            val builder = httpsEndpoint(baseUrl, "/api/mobile/external_inbox.php")
                .newBuilder()
                .addQueryParameter("op", "thread")
                .addQueryParameter("channel", channel)
                .addQueryParameter("thread_id", threadId)
            if (!before.isNullOrBlank()) {
                builder.addQueryParameter("before", before)
            }
            val request = mobileBearerRequest(builder.build(), token).get().build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val res = safeFromJson<ExternalThreadResponse>(body)
                if (response.isSuccessful && res != null && res.success) {
                    Result.success(res)
                } else {
                    Result.failure(Exception(res?.error ?: L10n.str(R.string.api_no_response, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getExternalTemplates(
        baseUrl: String,
        token: String,
        channel: String,
        accountId: String
    ): Result<ExternalTemplatesResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/external_inbox.php")
                .newBuilder()
                .addQueryParameter("op", "templates")
                .addQueryParameter("channel", channel)
                .addQueryParameter("account_id", accountId)
                .build()
            val request = mobileBearerRequest(endpoint, token).get().build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val res = safeFromJson<ExternalTemplatesResponse>(body)
                if (response.isSuccessful && res != null && res.success) {
                    Result.success(res)
                } else {
                    Result.failure(Exception(res?.error ?: L10n.str(R.string.api_no_response, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadExternalAttachment(
        baseUrl: String,
        token: String,
        channel: String,
        mediaId: String,
        maxBytes: Int = 12 * 1024 * 1024
    ): Result<ExternalAttachmentData> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/external_inbox.php")
                .newBuilder()
                .addQueryParameter("op", "attachment")
                .addQueryParameter("channel", channel)
                .addQueryParameter("media_id", mediaId)
                .build()
            val request = mobileBearerRequest(endpoint, token).get().build()
            client.newCall(request).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) {
                    val errText = body?.string() ?: ""
                    val errJson = safeFromJson<ExternalActionResponse>(errText)
                    return@withContext Result.failure(Exception(errJson?.error ?: L10n.str(R.string.api_no_response, response.code)))
                }
                if (body.contentLength() > maxBytes) {
                    return@withContext Result.failure(Exception(L10n.str(R.string.ext_attachment_too_large)))
                }
                val bytes = body.byteStream().readNBytesCompat(maxBytes + 1)
                if (bytes.size > maxBytes) {
                    return@withContext Result.failure(Exception(L10n.str(R.string.ext_attachment_too_large)))
                }
                val mime = response.header("Content-Type")?.substringBefore(';')?.trim()?.ifEmpty { "application/octet-stream" }
                    ?: "application/octet-stream"
                val disp = response.header("Content-Disposition") ?: ""
                val fname = Regex("filename=\"?([^\";]+)\"?").find(disp)?.groupValues?.getOrNull(1)?.trim()
                    ?.ifEmpty { "attachment" } ?: "attachment"
                Result.success(ExternalAttachmentData(bytes, mime, fname))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun sendExternalMessage(
        baseUrl: String,
        token: String,
        channel: String,
        threadId: String,
        requestId: String,
        text: String,
        accountId: String? = null,
        peer: String? = null,
        template: String? = null,
        language: String? = null,
        variables: List<String> = emptyList(),
        attachmentFile: File? = null,
        attachmentMime: String? = null
    ): Result<ExternalActionResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/external_inbox.php")
            val request = if (attachmentFile != null) {
                val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("op", "send")
                    .addFormDataPart("channel", channel)
                    .addFormDataPart("thread_id", threadId)
                    .addFormDataPart("request_id", requestId)
                    .addFormDataPart("text", text)
                if (!accountId.isNullOrBlank()) mp.addFormDataPart("account_id", accountId)
                if (!peer.isNullOrBlank()) mp.addFormDataPart("peer", peer)
                mp.addFormDataPart(
                    "attachment",
                    attachmentFile.name,
                    attachmentFile.asRequestBody((attachmentMime ?: "application/octet-stream").toMediaTypeOrNull())
                )
                mobileBearerRequest(endpoint, token).post(mp.build()).build()
            } else {
                val json = JSONObject().apply {
                    put("op", "send")
                    put("channel", channel)
                    put("thread_id", threadId)
                    put("request_id", requestId)
                    put("text", text)
                    if (!accountId.isNullOrBlank()) put("account_id", accountId)
                    if (!peer.isNullOrBlank()) put("peer", peer)
                    if (!template.isNullOrBlank()) {
                        put("template", template)
                        put("language", language ?: "")
                        put("consent", "1")
                        if (variables.isNotEmpty()) put("variables", JSONArray(variables))
                    }
                }
                mobileBearerRequest(endpoint, token).post(json.toString().toRequestBody(jsonMediaType)).build()
            }

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val res = safeFromJson<ExternalActionResponse>(body)
                if (response.isSuccessful && res != null && res.success) {
                    Result.success(res)
                } else {
                    Result.failure(Exception(res?.error ?: L10n.str(R.string.api_no_response, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun externalThreadAction(
        baseUrl: String,
        token: String,
        channel: String,
        threadId: String,
        action: String,
        targetUserId: Int = 0,
        note: String = ""
    ): Result<ExternalActionResponse> = withContext(Dispatchers.IO) {
        try {
            val endpoint = httpsEndpoint(baseUrl, "/api/mobile/external_inbox.php")
            val json = JSONObject().apply {
                put("op", "action")
                put("channel", channel)
                put("thread_id", threadId)
                put("action", action)
                if (targetUserId > 0) put("target", targetUserId)
                if (note.isNotBlank()) put("note", note)
            }
            val request = mobileBearerRequest(endpoint, token)
                .post(json.toString().toRequestBody(jsonMediaType))
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val res = safeFromJson<ExternalActionResponse>(body)
                if (response.isSuccessful && res != null && res.success) {
                    Result.success(res)
                } else {
                    Result.failure(Exception(res?.error ?: L10n.str(R.string.api_no_response, response.code)))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

internal fun mobileSessionTransport(baseClient: OkHttpClient): OkHttpClient =
    baseClient.newBuilder().followRedirects(false).followSslRedirects(false).build()

internal fun httpsEndpoint(baseUrl: String, path: String): HttpUrl {
    val rawBase = baseUrl.trim()
    val base = rawBase.toHttpUrlOrNull()
        ?: throw IllegalArgumentException("HTTPS server URL is required")
    require(base.isHttps && base.host.isNotBlank()) { "HTTPS server URL is required" }
    require(base.username.isEmpty() && base.password.isEmpty()) { "HTTPS server URL must not contain credentials" }
    require(base.query == null && base.fragment == null) { "HTTPS server URL must not contain query or fragment" }
    val basePath = base.encodedPath.trimEnd('/')
    val cleanPath = if (path.startsWith('/')) path else "/$path"
    return base.newBuilder()
        .encodedPath((if (basePath.isEmpty()) "" else basePath) + cleanPath)
        .build()
}

/** Validates a server base URL via [httpsEndpoint] and returns its canonical OkHttp host[:port] for UI confirmation. */
internal fun parseQrServerHost(serverUrl: String): String? = try {
    val parsed = httpsEndpoint(serverUrl, "/api/mobile/qr_login.php")
    if (parsed.port != 443) "${parsed.host}:${parsed.port}" else parsed.host
} catch (_: IllegalArgumentException) {
    null
}

internal fun mobileBearerRequest(endpoint: HttpUrl, token: String): Request.Builder {
    require(endpoint.isHttps && endpoint.host.isNotBlank()) { "Authenticated mobile API requests require HTTPS" }
    require(endpoint.username.isEmpty() && endpoint.password.isEmpty()) { "Authenticated mobile API requests must not contain URL credentials" }
    require(token.isNotBlank()) { "Missing mobile API session token" }
    return Request.Builder().url(endpoint).header("Authorization", "Bearer $token")
}

internal fun mobileBearerRequest(url: String, token: String): Request.Builder =
    mobileBearerRequest(url.toHttpUrl(), token)
