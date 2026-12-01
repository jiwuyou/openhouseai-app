package com.ai.assistance.operit.host

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WuxianPiRuntimeHealthTest {
    @Test fun runtimeStatusDistinguishesHealthyWrongServiceAndHttpFailure() = runBlocking {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
        val responsePairs = listOf(
            200 to """{"ok":true,"protocol":"wuxianpi-sdk-v1","ignored":"fixture-private-body"}""",
            200 to """{"ok":true,"protocol":"different-service"}""",
            200 to """{"ok":false,"protocol":"wuxianpi-sdk-v1"}""",
            503 to "fixture-private-body",
            302 to "",
        )
        val worker = FutureTask {
            for ((code, response) in responsePairs) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val request = socket.getInputStream().bufferedReader()
                    assertTrue(requireNotNull(request.readLine()).startsWith("GET /health HTTP/"))
                    while (!request.readLine().isNullOrEmpty()) Unit
                    val bytes = response.encodeToByteArray()
                    val headers = "HTTP/1.1 $code Fixture\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n" +
                        (if (code == 302) "Location: /health\r\n" else "") + "\r\n"
                    socket.getOutputStream().apply { write(headers.encodeToByteArray()); write(bytes); flush() }
                }
            }
        }
        Thread(worker, "runtime-health-fixture").apply { isDaemon = true; start() }
        val origin = "http://127.0.0.1:${server.localPort}"
        try {
            val expected = listOf("healthy", "unexpected_response", "unhealthy", "http_error", "http_error")
            expected.forEachIndexed { index, state ->
                val result = probeWuxianPiRuntimeHealth(origin)
                assertEquals(state, result.details.getString("state"))
                assertEquals(responsePairs[index].first, result.details.getInt("httpStatus"))
                assertEquals(index == 0, result.success)
                assertEquals(index == 0, result.details.getBoolean("healthy"))
                assertEquals("openhouse_wuxianpi_node", result.details.getString("target"))
                assertFalse(result.details.toString().contains("fixture-private-body"))
            }
            worker.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
        }
        val offline = probeWuxianPiRuntimeHealth(origin)
        assertFalse(offline.success)
        assertEquals("unreachable", offline.details.getString("state"))
        assertFalse(offline.details.has("httpStatus"))
        assertTrue(offline.message.contains("不用于判断 Rescue 内置 Pi"))
    }
}
