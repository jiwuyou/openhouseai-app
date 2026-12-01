package com.ai.assistance.operit.host

import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

private const val TARGET = "openhouse_wuxianpi_node"
private const val PROTOCOL = "wuxianpi-sdk-v1"
private const val MAX_HEALTH_BYTES = 16 * 1024

/** Read-only probe of the on-demand business runtime, not the Pi Agent embedded in Rescue. */
suspend fun probeWuxianPiRuntimeHealth(baseUrl: String): OperitHostOperationResult = withContext(Dispatchers.IO) {
    val endpoint = URI("${baseUrl.trimEnd('/')}/health")
    require(endpoint.scheme == "http" && endpoint.host == "127.0.0.1" && endpoint.rawUserInfo == null &&
        endpoint.path == "/health" && endpoint.rawQuery == null && endpoint.rawFragment == null)
    val connection = endpoint.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
    var status: Int? = null
    try {
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 2_500
        connection.readTimeout = 5_000
        connection.setRequestProperty("Accept", "application/json")
        status = connection.responseCode
        if (status !in 200..299) return@withContext healthResult("http_error", status)
        val payload = connection.inputStream.use { input ->
            val bounded = ByteArray(MAX_HEALTH_BYTES + 1)
            var size = 0
            while (size < bounded.size) {
                val next = input.read(bounded, size, bounded.size - size)
                if (next < 0) break
                size += next
            }
            if (size > MAX_HEALTH_BYTES) null else JSONObject(String(bounded, 0, size, Charsets.UTF_8))
        }
        val state = when {
            payload == null || payload.opt("protocol") != PROTOCOL -> "unexpected_response"
            payload.opt("ok") != true -> "unhealthy"
            else -> "healthy"
        }
        healthResult(state, status)
    } catch (_: ConnectException) {
        healthResult("unreachable", status)
    } catch (_: NoRouteToHostException) {
        healthResult("unreachable", status)
    } catch (_: SocketTimeoutException) {
        healthResult("timeout", status)
    } catch (_: JSONException) {
        healthResult("unexpected_response", status)
    } catch (_: IOException) {
        healthResult("io_error", status)
    } finally {
        connection.disconnect()
    }
}

private fun healthResult(state: String, status: Int?): OperitHostOperationResult {
    val healthy = state == "healthy"
    val details = JSONObject().put("operation", "runtime_status").put("target", TARGET)
        .put("state", state).put("healthy", healthy).put("affectsEmbeddedRescuePi", false)
    status?.takeIf { it in 100..599 }?.let { details.put("httpStatus", it) }
    val observation = when (state) {
        "healthy" -> "OpenHouse 业务 Pi 运行时健康。"
        "unreachable" -> "无法连接 OpenHouse 业务 Pi 运行时；按需服务可能尚未运行。"
        "timeout" -> "OpenHouse 业务 Pi 运行时健康检查超时。"
        "http_error" -> "OpenHouse 业务 Pi 运行时健康检查未通过（HTTP $status）。"
        "unexpected_response" -> "本机端口有响应，但不是预期的 OpenHouse 业务 Pi 健康响应。"
        "unhealthy" -> "OpenHouse 业务 Pi 运行时报告当前不健康。"
        else -> "无法读取 OpenHouse 业务 Pi 运行时健康状态。"
    }
    val message = "$observation 此检查不用于判断 Rescue 内置 Pi 或 DeepSeek 账号是否可用。"
    return OperitHostOperationResult(healthy, details, message, message.takeUnless { healthy })
}
