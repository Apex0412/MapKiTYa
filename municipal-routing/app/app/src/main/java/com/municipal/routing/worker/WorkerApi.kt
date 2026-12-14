package com.municipal.routing.worker

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.annotations.SerializedName
import com.municipal.routing.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path

enum class WorkerRole { WORKER, DISPATCHER }

data class WorkerSession(
    val authenticated: Boolean,
    val name: String?,
    val username: String? = null,
    val credentialMode: String? = null,
    val role: WorkerRole? = null,
)

data class WorkerProfile(
    val id: Long,
    val name: String,
    val username: String?,
    @SerializedName("credential_mode") private val serverCredentialMode: String? = null,
) {
    val credentialMode: String get() = credentialModeOrLegacy(serverCredentialMode, username)
}

data class DispatcherExecutor(
    val id: Long,
    val name: String,
    val username: String?,
    @SerializedName("credential_mode") private val serverCredentialMode: String? = null,
) {
    val credentialMode: String get() = credentialModeOrLegacy(serverCredentialMode, username)
}

/** Contains the one-time credential from the server response, without a generated toString. */
class DispatcherExecutorAccess(
    val executor: DispatcherExecutor,
    val temporaryPassword: String?,
    val code: String?,
)

data class DispatcherArchiveResult(val archivedId: Long, val reassignedCount: Int)

private fun credentialModeOrLegacy(mode: String?, username: String?): String =
    mode ?: if (username == null) "code" else "password"

data class WorkerTask(
    val id: Int,
    val title: String,
    val instructions: String,
    @SerializedName("executor_name") val executorName: String?,
    val status: String,
    val features: List<JsonObject>,
    @SerializedName("created_at") val createdAt: String?,
    @SerializedName("updated_at") val updatedAt: String?,
    @SerializedName("started_at") val startedAt: String?,
    @SerializedName("completed_at") val completedAt: String?,
    @SerializedName("round_trip") val roundTrip: Boolean = false,
    @SerializedName("route_leg") private val serverRouteLeg: String? = null,
    @SerializedName("progress_percent") val progressPercent: Int = 0,
    @SerializedName("progress") private val serverProgress: Map<String, List<List<Int>>>? = null,
    @SerializedName("executor_id") val executorId: Long? = null,
) {
    val routeLeg: String
        get() = serverRouteLeg ?: "outbound"

    val progress: Map<String, List<List<Int>>>
        get() = serverProgress.orEmpty()
}

class WorkerApiException(
    val statusCode: Int,
    message: String,
    val unfinishedCount: Int? = null,
) : IOException(message)

class WorkerApi(context: Context, baseUrl: String = BuildConfig.BACKEND_URL) {
    private val base = (baseUrl.trim().trimEnd('/') + '/').toHttpUrlOrNull()
        ?: throw IllegalArgumentException("Укажите корректный адрес сервера.")
    private val gson = Gson()

    init {
        require(base.username.isEmpty() && base.password.isEmpty())
        require(base.query == null && base.fragment == null)
        require(base.isHttps || (BuildConfig.DEBUG && base.host in DEBUG_LOOPBACK_HOSTS)) {
            "Для подключения к серверу нужен HTTPS."
        }
    }

    private val cookies = WorkerCookies(context.applicationContext, base)
    private val service = Retrofit.Builder()
        .baseUrl(base)
        .addConverterFactory(GsonConverterFactory.create(gson))
        .client(
            OkHttpClient.Builder()
                .cookieJar(cookies)
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(15, TimeUnit.SECONDS)
                .build(),
        )
        .build()
        .create(Service::class.java)

    suspend fun session(role: WorkerRole = WorkerRole.WORKER): WorkerSession =
        request {
            when (role) {
                WorkerRole.WORKER -> workerSession()
                WorkerRole.DISPATCHER -> dispatcherSession()
            }
        }.toSession(role)

    suspend fun currentSession(): WorkerSession {
        val worker = session()
        return if (worker.authenticated) worker else dispatcherSession()
    }

    suspend fun login(code: String): WorkerSession {
        val result = request { workerLogin(mapOf("code" to code.trim())) }.toSession(WorkerRole.WORKER)
        return if (result.authenticated) result else session()
    }

    suspend fun login(username: String, password: String, role: WorkerRole = WorkerRole.WORKER): WorkerSession {
        val body = mapOf("username" to username.trim(), "password" to password)
        val result = request {
            when (role) {
                WorkerRole.WORKER -> workerLogin(body)
                WorkerRole.DISPATCHER -> dispatcherLogin(body)
            }
        }.toSession(role)
        return if (result.authenticated) result else session(role)
    }

    suspend fun logout(role: WorkerRole = WorkerRole.WORKER) {
        request(clearSession = true) {
            when (role) {
                WorkerRole.WORKER -> workerLogout(emptyMap())
                WorkerRole.DISPATCHER -> dispatcherLogout(emptyMap())
            }
        }
    }

    suspend fun dispatcherSession(): WorkerSession = session(WorkerRole.DISPATCHER)

    suspend fun dispatcherLogin(username: String, password: String): WorkerSession =
        login(username, password, WorkerRole.DISPATCHER)

    suspend fun dispatcherLogout() = logout(WorkerRole.DISPATCHER)

    suspend fun profile(): WorkerProfile = request { profile() }.requireProfile()

    suspend fun updateProfile(
        name: String? = null,
        username: String? = null,
        password: String? = null,
        currentPassword: String? = null,
        currentCode: String? = null,
    ): WorkerProfile = request {
        updateProfile(ProfileWrite(name?.trim(), username?.trim(), password, currentPassword, currentCode?.trim()))
    }.requireProfile()

    suspend fun changePassword(
        password: String,
        currentPassword: String? = null,
        currentCode: String? = null,
    ): WorkerProfile = updateProfile(password = password, currentPassword = currentPassword, currentCode = currentCode)

    suspend fun executors(): List<DispatcherExecutor> = request { executors() }.executors
        ?: throw WorkerApiException(502, "Сервер не вернул список исполнителей.")

    suspend fun createExecutor(
        name: String,
        username: String? = null,
        password: String? = null,
    ): DispatcherExecutorAccess = request {
        createExecutor(ExecutorWrite(name.trim(), username?.trim(), password))
    }.requireExecutor()

    suspend fun updateExecutor(
        id: Long,
        name: String? = null,
        username: String? = null,
        password: String? = null,
    ): DispatcherExecutorAccess = request {
        updateExecutor(id, ExecutorWrite(name?.trim(), username?.trim(), password))
    }.requireExecutor()

    suspend fun resetExecutorPassword(id: Long, username: String? = null): DispatcherExecutorAccess = request {
        updateExecutor(id, ExecutorWrite(username = username?.trim(), resetPassword = true))
    }.requireExecutor()

    suspend fun archiveExecutor(id: Long, replacementId: Long? = null): DispatcherArchiveResult {
        val body = replacementId?.let { mapOf("replacement_id" to it) }.orEmpty()
        val result = request { archiveExecutor(id, body) }
        return DispatcherArchiveResult(
            result.archivedId ?: throw WorkerApiException(502, "Сервер не подтвердил архивирование исполнителя."),
            result.reassignedCount ?: 0,
        )
    }

    suspend fun tasks(): List<WorkerTask> = request { tasks() }.tasks.orEmpty()

    suspend fun status(id: Int, status: String): WorkerTask =
        request { status(id, mapOf("status" to status)) }.requireTask()

    suspend fun leg(id: Int, leg: String): WorkerTask =
        request { leg(id, mapOf("leg" to leg)) }.requireTask()

    suspend fun progress(id: Int, leg: String, ranges: List<List<Int>>): WorkerTask =
        request { progress(id, ProgressRequest(leg, ranges)) }.requireTask()

    private suspend fun request(
        clearSession: Boolean = false,
        send: suspend Service.() -> Response<Envelope>,
    ): Envelope = SESSION_REQUESTS.withLock {
        try {
            val response = service.send()
            val body = response.body()
            if (!response.isSuccessful || body?.ok != true) {
                val error = response.errorBody()?.charStream()?.use {
                    try {
                        gson.fromJson(it, Envelope::class.java)
                    } catch (_: JsonParseException) {
                        null
                    }
                }
                throw WorkerApiException(
                    response.code(),
                    error?.error ?: body?.error ?: "Сервер не выполнил запрос.",
                    error?.unfinishedCount ?: body?.unfinishedCount,
                )
            }
            body
        } catch (error: WorkerApiException) {
            throw error
        } catch (_: JsonParseException) {
            throw WorkerApiException(502, "Сервер вернул неизвестный формат данных.")
        } catch (_: IOException) {
            throw WorkerApiException(0, "Нет связи с сервером. Проверьте подключение.")
        } finally {
            if (clearSession) cookies.clear()
        }
    }

    private interface Service {
        @GET("api/worker/session")
        suspend fun workerSession(): Response<Envelope>

        @POST("api/worker/login")
        suspend fun workerLogin(@Body request: Map<String, String>): Response<Envelope>

        @POST("api/worker/logout")
        suspend fun workerLogout(@Body request: Map<String, String>): Response<Envelope>

        @GET("api/dispatch/session")
        suspend fun dispatcherSession(): Response<Envelope>

        @POST("api/dispatch/login")
        suspend fun dispatcherLogin(@Body request: Map<String, String>): Response<Envelope>

        @POST("api/dispatch/logout")
        suspend fun dispatcherLogout(@Body request: Map<String, String>): Response<Envelope>

        @GET("api/worker/profile")
        suspend fun profile(): Response<Envelope>

        @PATCH("api/worker/profile")
        suspend fun updateProfile(@Body request: ProfileWrite): Response<Envelope>

        @GET("api/dispatch/executors")
        suspend fun executors(): Response<Envelope>

        @POST("api/dispatch/executors")
        suspend fun createExecutor(@Body request: ExecutorWrite): Response<Envelope>

        @PATCH("api/dispatch/executors/{id}")
        suspend fun updateExecutor(@Path("id") id: Long, @Body request: ExecutorWrite): Response<Envelope>

        @HTTP(method = "DELETE", path = "api/dispatch/executors/{id}", hasBody = true)
        suspend fun archiveExecutor(@Path("id") id: Long, @Body request: Map<String, Long>): Response<Envelope>

        @GET("api/worker/tasks")
        suspend fun tasks(): Response<Envelope>

        @POST("api/worker/tasks/{id}/status")
        suspend fun status(@Path("id") id: Int, @Body request: Map<String, String>): Response<Envelope>

        @POST("api/worker/tasks/{id}/leg")
        suspend fun leg(@Path("id") id: Int, @Body request: Map<String, String>): Response<Envelope>

        @POST("api/worker/tasks/{id}/progress")
        suspend fun progress(@Path("id") id: Int, @Body request: ProgressRequest): Response<Envelope>
    }

    private class Envelope(
        val ok: Boolean,
        val authenticated: Boolean?,
        val name: String?,
        val username: String?,
        @SerializedName("credential_mode") val serverCredentialMode: String?,
        val tasks: List<WorkerTask>?,
        val task: WorkerTask?,
        val profile: WorkerProfile?,
        val executors: List<DispatcherExecutor>?,
        val executor: DispatcherExecutor?,
        @SerializedName("temporary_password") val temporaryPassword: String?,
        val code: String?,
        @SerializedName("archived_id") val archivedId: Long?,
        @SerializedName("reassigned_count") val reassignedCount: Int?,
        @SerializedName("unfinished_count") val unfinishedCount: Int?,
        val error: String?,
    ) {
        fun toSession(role: WorkerRole): WorkerSession {
            if (authenticated != true) return WorkerSession(false, null)
            val mode = if (role == WorkerRole.WORKER) credentialModeOrLegacy(serverCredentialMode, username) else null
            return WorkerSession(true, name, username, mode, role)
        }

        fun requireTask(): WorkerTask = task
            ?: throw WorkerApiException(502, "Сервер не вернул обновлённое задание.")

        fun requireProfile(): WorkerProfile = profile
            ?: throw WorkerApiException(502, "Сервер не вернул профиль исполнителя.")

        fun requireExecutor(): DispatcherExecutorAccess = DispatcherExecutorAccess(
            executor ?: throw WorkerApiException(502, "Сервер не вернул исполнителя."),
            temporaryPassword,
            code,
        )
    }

    private data class ProgressRequest(val leg: String, val ranges: List<List<Int>>)

    private class ProfileWrite(
        val name: String?,
        val username: String?,
        val password: String?,
        @SerializedName("current_password") val currentPassword: String?,
        @SerializedName("current_code") val currentCode: String?,
    )

    private class ExecutorWrite(
        val name: String? = null,
        val username: String? = null,
        val password: String? = null,
        @SerializedName("reset_password") val resetPassword: Boolean? = null,
    )

    private companion object {
        // Requests from different activities update the same role cookie.
        val SESSION_REQUESTS = Mutex()
        val DEBUG_LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "10.0.2.2")
    }
}

private class WorkerCookies(context: Context, private val base: HttpUrl) : CookieJar {
    private val preferences = context.getSharedPreferences("worker_sessions", Context.MODE_PRIVATE)
    private val origin = "${base.scheme}://${base.host}:${base.port}"

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!sameOrigin(url)) return
        val session = cookies.lastOrNull { it.name == "mapkitya_dispatch" } ?: return
        if (session.expiresAt <= System.currentTimeMillis()) {
            clear()
        } else {
            preferences.edit().putString(origin, session.toString()).apply()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (!sameOrigin(url)) return emptyList()
        val stored = preferences.getString(origin, null) ?: return emptyList()
        val cookie = Cookie.parse(base, stored)
        if (cookie == null || cookie.expiresAt <= System.currentTimeMillis()) {
            clear()
            return emptyList()
        }
        return if (cookie.matches(url)) listOf(cookie) else emptyList()
    }

    fun clear() {
        preferences.edit().remove(origin).apply()
    }

    private fun sameOrigin(url: HttpUrl): Boolean =
        base.scheme == url.scheme && base.host == url.host && base.port == url.port
}
