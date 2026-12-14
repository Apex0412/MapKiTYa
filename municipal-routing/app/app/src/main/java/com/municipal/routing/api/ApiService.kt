package com.municipal.routing.api

import com.municipal.routing.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST

/**
 * Retrofit API description for interacting with the Flask backend.
 */
interface ApiService {

    @GET("health")
    suspend fun health(): HealthResponse

    @GET("zones")
    suspend fun zones(): ZonesResponse

    @GET("roads")
    suspend fun roads(): RoadsResponse

    @POST("grid")
    suspend fun buildGrid(@Body request: GridRequest): GridResponse

    @POST("assign")
    suspend fun assign(@Body request: AssignRequest): AssignResponse

    @POST("routes/build_all")
    suspend fun buildRoutes(@Body request: BuildRoutesRequest): RoutesResponse

    @GET("export/kml")
    suspend fun exportKml(): ExportResponse

    @GET("export/geojson")
    suspend fun exportGeojson(): ExportResponse
}

/** Factory helper building the Retrofit service. */
object ApiClient {
    private val logging = HttpLoggingInterceptor().apply {
        level = HttpLoggingInterceptor.Level.BASIC
    }
    private val httpClient = OkHttpClient.Builder()
        .addInterceptor(logging)
        .build()

    private val retrofit: Retrofit = Retrofit.Builder()
        .baseUrl(BuildConfig.BACKEND_URL.trimEnd('/') + "/")
        .addConverterFactory(GsonConverterFactory.create())
        .client(httpClient)
        .build()

    val service: ApiService by lazy { retrofit.create(ApiService::class.java) }
}
