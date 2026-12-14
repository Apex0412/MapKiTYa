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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path

data class WorkerSession(val authenticated: Boolean, val name: String?)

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

class WorkerApiException(val statusCode: Int, message: String) : IOException(message)

class WorkerApi(context: Context, baseUrl: String = BuildConfig.BACKEND_URL) {
    private val base = (baseUrl.trim().trimEnd('/') + '/').toHttpUrl()
    private val gson = Gson()
    private val requestLock = Mutex()

    init {
        require(base.username.isEmpty() && base.password.isEmpty())
        require(base.query == null && base.fragment == null)
        require(base.isHttps || BuildConfig.DEBUG)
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

    suspend fun session(): WorkerSession {
        val result = request { session() }
        return WorkerSession(result.authenticated == true, result.name)
    }

    suspend fun login(code: String): WorkerSession {
        val result = request { login(mapOf("code" to code.trim())) }
        return if (result.authenticated == true) WorkerSession(true, result.name) else session()
    }

    suspend fun logout() {
        request(clearSession = true) { logout(emptyMap()) }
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
    ): Envelope = requestLock.withLock {
        try {
            val response = service.send()
            val body = response.body()
            if (!response.isSuccessful || body?.ok != true) {
                val error = response.errorBody()?.charStream()?.use {
                    try {
                        gson.fromJson(it, Envelope::class.java)?.error
                    } catch (_: JsonParseException) {
                        null
                    }
                }
                throw WorkerApiException(
                    response.code(),
                    error ?: body?.error ?: "Сервер не выполнил запрос.",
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
        suspend fun session(): Response<Envelope>

        @POST("api/worker/login")
        suspend fun login(@Body request: Map<String, String>): Response<Envelope>

        @POST("api/worker/logout")
        suspend fun logout(@Body request: Map<String, String>): Response<Envelope>

        @GET("api/worker/tasks")
        suspend fun tasks(): Response<Envelope>

        @POST("api/worker/tasks/{id}/status")
        suspend fun status(@Path("id") id: Int, @Body request: Map<String, String>): Response<Envelope>

        @POST("api/worker/tasks/{id}/leg")
        suspend fun leg(@Path("id") id: Int, @Body request: Map<String, String>): Response<Envelope>

        @POST("api/worker/tasks/{id}/progress")
        suspend fun progress(@Path("id") id: Int, @Body request: ProgressRequest): Response<Envelope>
    }

    private data class Envelope(
        val ok: Boolean,
        val authenticated: Boolean?,
        val name: String?,
        val tasks: List<WorkerTask>?,
        val task: WorkerTask?,
        val error: String?,
    ) {
        fun requireTask(): WorkerTask = task
            ?: throw WorkerApiException(502, "Сервер не вернул обновлённое задание.")
    }

    private data class ProgressRequest(val leg: String, val ranges: List<List<Int>>)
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
