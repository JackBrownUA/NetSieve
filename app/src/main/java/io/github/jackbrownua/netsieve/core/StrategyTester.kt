package io.github.jackbrownua.netsieve.core

import io.github.jackbrownua.netsieve.vpn.StrategyPreset
import io.github.jackbrownua.netsieve.vpn.VpnState
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

data class StrategyTestResult(
    val preset: StrategyPreset,
    val success: Boolean,
    val latencyMs: Long,
    val httpCode: Int?,
    val error: String? = null
)

data class ProbeResult(
    val success: Boolean,
    val latencyMs: Long,
    val httpCode: Int?,
    val error: String? = null
)

object StrategyTester {

    private const val TEST_HOST = "127.0.0.1"

    @Volatile
    private var activeConn: HttpsURLConnection? = null

    fun abortActive() {
        runCatching { activeConn?.disconnect() }
        runCatching { NativeBridge.stopByeDpi() }
    }

    fun allocateFreePort(): Int {
        ServerSocket(0, 1, InetAddress.getByName(TEST_HOST)).use { socket ->
            socket.reuseAddress = true
            return socket.localPort
        }
    }

    fun probeThroughSocks(host: String, port: Int, rawDomain: String): ProbeResult {
        val domain = DnsChecker.sanitizeDomain(rawDomain)
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
        val start = System.currentTimeMillis()
        val conn = (URL("https://$domain/").openConnection(proxy) as HttpsURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = 4500
            readTimeout = 4500
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", "NetSieve/0.5")
        }
        activeConn = conn
        return try {
            val code = conn.responseCode
            val ms = System.currentTimeMillis() - start
            val location = conn.getHeaderField("Location")
            val valid = isGenuineHttpSuccess(domain, code, location)
            if (valid) {
                ProbeResult(success = true, latencyMs = ms, httpCode = code)
            } else {
                val reason = when {
                    code in 300..399 && !location.isNullOrBlank() -> "Редирект на чужой хост ($code)"
                    code == 403 || code == 451 -> "Заглушка фаервола (HTTP $code)"
                    else -> "Неожиданный ответ HTTP $code"
                }
                ProbeResult(success = false, latencyMs = ms, httpCode = code, error = reason)
            }
        } catch (t: Throwable) {
            val ms = System.currentTimeMillis() - start
            ProbeResult(
                success = false,
                latencyMs = ms,
                httpCode = null,
                error = t.message ?: t.javaClass.simpleName
            )
        } finally {
            activeConn = null
            runCatching { conn.disconnect() }
        }
    }

    private fun isGenuineHttpSuccess(targetDomain: String, code: Int, location: String?): Boolean {
        if (code in 200..299 || code == 405) return true
        if (code in 300..399) {
            if (location.isNullOrBlank()) return true
            if (location.startsWith("/")) return true
            val redirectHost = runCatching { URI(location).host?.lowercase() }.getOrNull()
                ?: return false
            val targetRoot = rootDomain(targetDomain.lowercase())
            val redirectRoot = rootDomain(redirectHost)
            return redirectRoot == targetRoot
        }
        return false
    }

    private fun rootDomain(host: String): String {
        val parts = host.trim('.').split(".")
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else host
    }

    suspend fun runAll(
        rawDomain: String,
        presets: List<StrategyPreset>,
        onStepStart: (StrategyPreset, Int) -> Unit,
        onStepResult: (StrategyTestResult) -> Unit
    ): List<StrategyTestResult> = withContext(Dispatchers.IO) {
        val domain = DnsChecker.sanitizeDomain(rawDomain)
        val results = mutableListOf<StrategyTestResult>()

        if (!NativeBridge.ensureLoaded()) {
            VpnState.log("Автоподбор: не удалось загрузить libnetsieve.so")
            return@withContext results
        }

        VpnState.setAutoTesting(true)
        val completionHandle = coroutineContext[Job]?.invokeOnCompletion {
            abortActive()
        }

        try {
            VpnState.log("Автоподбор: старт проверки ${presets.size} стратегий на $domain")

            for ((index, preset) in presets.withIndex()) {
                if (!isActive) break
                onStepStart(preset, index)

                val result = testSingle(domain, preset)
                if (!isActive) break

                results.add(result)
                onStepResult(result)

                val statusText = if (result.success) {
                    "OK (${result.httpCode}, ${result.latencyMs} мс)"
                } else {
                    "FAIL (${result.error ?: "таймаут"})"
                }
                VpnState.log("Автоподбор [${preset.id}]: $statusText")
                delay(200)
            }
            if (results.isNotEmpty()) {
                VpnState.recordAutoTest(domain)
            }
        } finally {
            completionHandle?.dispose()
            abortActive()
            VpnState.setAutoTesting(false)
        }

        results
    }

    private suspend fun testSingle(domain: String, preset: StrategyPreset): StrategyTestResult {
        val port = runCatching { allocateFreePort() }.getOrElse {
            return StrategyTestResult(
                preset = preset,
                success = false,
                latencyMs = 0L,
                httpCode = null,
                error = "Нет свободного порта"
            )
        }
        val args = (listOf("-i", TEST_HOST, "-p", port.toString()) + preset.args).toTypedArray()
        val exitCode = AtomicInteger(Int.MIN_VALUE)

        val thread = Thread({
            val rc = NativeBridge.runByeDpi(args)
            exitCode.set(rc)
        }, "NetSieve-Test-${preset.id}")
        thread.start()

        try {
            if (!waitForPort(TEST_HOST, port, exitCode)) {
                val rc = exitCode.get()
                val err = if (rc != Int.MIN_VALUE) {
                    "ByeDPI завершился (rc=$rc)"
                } else {
                    "Прокси не поднялся"
                }
                return StrategyTestResult(
                    preset = preset,
                    success = false,
                    latencyMs = 0L,
                    httpCode = null,
                    error = err
                )
            }

            val probe = probeThroughSocks(TEST_HOST, port, domain)
            return StrategyTestResult(
                preset = preset,
                success = probe.success,
                latencyMs = probe.latencyMs,
                httpCode = probe.httpCode,
                error = probe.error
            )
        } finally {
            runCatching { NativeBridge.stopByeDpi() }
            runCatching { thread.join(1500) }
        }
    }

    private suspend fun waitForPort(host: String, port: Int, exitCode: AtomicInteger): Boolean {
        repeat(20) {
            if (exitCode.get() != Int.MIN_VALUE) return false
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 100)
                }
                return exitCode.get() == Int.MIN_VALUE
            } catch (_: Throwable) {
                delay(100)
            }
        }
        return false
    }
}
