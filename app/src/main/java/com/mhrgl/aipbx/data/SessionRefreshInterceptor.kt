package com.mhrgl.aipbx.data

import com.google.gson.Gson
import com.mhrgl.aipbx.model.LoginResponse
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

data class AuthSession(val serverUrl: String, val token: String, val generation: Long)

interface SessionRefreshStore {
    fun sessionSnapshot(): AuthSession?
    fun saveRefresh(expected: AuthSession, response: LoginResponse): Boolean
}

/** Refresh only the session that authorized this request, including across account changes. */
class SessionRefreshInterceptor(
    private val rawClient: OkHttpClient,
    private val storeProvider: () -> SessionRefreshStore?,
    private val onRejected: (AuthSession, String) -> Unit
) : Interceptor {
    companion object {
        private val refreshLock = Any()
    }

    private val gson = Gson()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val store = storeProvider()
        val started = store?.sessionSnapshot()
        if (store != null && request.header("Authorization") != null
            && (started == null || !belongsTo(request, started))) {
            throw IOException("Session changed before request")
        }
        val response = chain.proceed(request)
        if (response.code != 401 || store == null || started == null || !belongsTo(request, started)
            || request.url.encodedPath.substringAfterLast('/') in setOf("login.php", "refresh.php", "ping.php")) {
            return response
        }

        val retryToken = refreshIfCurrent(store, started)
        if (retryToken == null) return response
        response.close()
        return chain.proceed(request.newBuilder().header("Authorization", "Bearer $retryToken").build())
    }

    fun refreshIfCurrent(store: SessionRefreshStore, started: AuthSession): String? {
        var rejectedReason: String? = null
        var rejectedSession: AuthSession? = null
        val token = synchronized(refreshLock) {
            val current = store.sessionSnapshot()
            when {
                current == null || !sameLogin(started, current) -> null
                current.token != started.token -> current.token
                else -> {
                    val outcome = refresh(store, current)
                    if (outcome.rejectedReason != null) {
                        rejectedSession = current
                        rejectedReason = outcome.rejectedReason
                    }
                    outcome.token
                }
            }
        }
        // Invoke onRejected outside refreshLock so signOut/disk cleanup never stalls other HTTP threads.
        val rSession = rejectedSession
        val rReason = rejectedReason
        if (rSession != null && rReason != null) {
            onRejected(rSession, rReason)
        }
        return token
    }

    private data class RefreshOutcome(val token: String? = null, val rejectedReason: String? = null)

    private fun refresh(store: SessionRefreshStore, session: AuthSession): RefreshOutcome {
        val base = session.serverUrl.toHttpUrlOrNull() ?: return RefreshOutcome()
        val url = base.newBuilder()
            .encodedPath(base.encodedPath.trimEnd('/') + "/api/mobile/refresh.php")
            .query(null)
            .fragment(null)
            .build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer ${session.token}").build()
        try {
            rawClient.newCall(request).execute().use { response ->
                if (response.code == 401 || response.code == 403) {
                    return RefreshOutcome(rejectedReason = "HTTP ${response.code} from refresh.php")
                }
                if (!response.isSuccessful) return RefreshOutcome()
                val login = gson.fromJson(response.body?.string(), LoginResponse::class.java)
                if (login == null || !login.success || login.token.isNullOrEmpty()) return RefreshOutcome()
                if (store.saveRefresh(session, login)) return RefreshOutcome(token = login.token)
                val current = store.sessionSnapshot()
                return RefreshOutcome(token = current?.token?.takeIf { sameLogin(session, current) && it != session.token })
            }
        } catch (_: Exception) {
            // Keep the original readable 401 if refresh fails or returns malformed JSON.
            return RefreshOutcome()
        }
    }

    private fun sameLogin(first: AuthSession, second: AuthSession): Boolean =
        first.generation == second.generation && first.serverUrl == second.serverUrl

    private fun belongsTo(request: Request, session: AuthSession): Boolean {
        val server = session.serverUrl.toHttpUrlOrNull() ?: return false
        val url = request.url
        return request.header("Authorization") == "Bearer ${session.token}"
            && url.scheme == server.scheme && url.host == server.host && url.port == server.port
            && url.encodedPath.startsWith(server.encodedPath.trimEnd('/') + "/")
    }
}
