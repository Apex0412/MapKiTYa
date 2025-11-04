package com.municipal.routing.api

import com.google.gson.annotations.SerializedName

/** Common API response envelope. */
open class BaseResponse(
    @SerializedName("ok") val ok: Boolean,
    @SerializedName("error") val error: String? = null
)

data class HealthResponse(
    @SerializedName("ok") val okFlag: Boolean,
    @SerializedName("version") val version: String,
    @SerializedName("services") val services: Map<String, String>
)

data class ZonesResponse(
    val ok: Boolean,
    val polygon: Map<String, Any>?
)

data class RoadsResponse(
    val ok: Boolean,
    val features: List<Map<String, Any>>
)

data class GridRequest(
    val rows: Int,
    val cols: Int
)

data class GridResponse(
    val ok: Boolean,
    val cells: List<Map<String, Any>>
)

data class AssignRequest(
    val tractors: Int,
    val strategy: String
)

data class AssignResponse(
    val ok: Boolean,
    val zones: List<Map<String, Int>>,
    val colors: Map<String, String>
)

data class BuildRoutesRequest(
    val assignments: List<Map<String, Any>>?,
    val base: List<Double>,
    val router: String,
    @SerializedName("limit_km") val limitKm: Double,
    @SerializedName("return_to_base") val returnToBase: Boolean
)

data class RoutesResponse(
    val ok: Boolean,
    val routes: List<Map<String, Any>>
)

data class ExportResponse(
    val ok: Boolean,
    val path: String
)
