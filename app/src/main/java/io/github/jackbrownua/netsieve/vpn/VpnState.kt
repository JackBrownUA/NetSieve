package io.github.jackbrownua.netsieve.vpn

import android.content.Context
import io.github.jackbrownua.netsieve.data.SettingsStore
import io.github.jackbrownua.netsieve.data.SplitMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

enum class VpnStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    PAUSED,
    DISCONNECTING
}

sealed class TunnelProbeState {
    data object Idle : TunnelProbeState()
    data object Checking : TunnelProbeState()
    data class Verified(val domain: String, val latencyMs: Long) : TunnelProbeState()
    data class Failed(val domain: String, val reason: String) : TunnelProbeState()
}

data class VpnTrafficStats(
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val txSpeedBytesPerSec: Long = 0L,
    val rxSpeedBytesPerSec: Long = 0L
)

data class StrategyPreset(
    val id: String,
    val title: String,
    val description: String,
    val args: List<String>
)

data class VpnUiState(
    val status: VpnStatus = VpnStatus.DISCONNECTED,
    val isAutoTesting: Boolean = false,
    val activePort: Int? = null,
    val probeState: TunnelProbeState = TunnelProbeState.Idle,
    val selectedPresetId: String = "auto_cascade",
    val customArgs: String = "-d 1 -o 1+s -s 2+s -a 1",
    val dnsPrimary: String = "1.1.1.1",
    val dnsSecondary: String = "8.8.8.8",
    val enableIpv6: Boolean = false,
    val lastTestedAtMs: Long = 0L,
    val lastTestedDomain: String = "",
    val splitMode: SplitMode = SplitMode.EXCLUDE_SELECTED,
    val selectedApps: Set<String> = emptySet(),
    val darkThemeOverride: Boolean? = null,
    val errorMessage: String? = null
)

object VpnState {
    val presets: List<StrategyPreset> = listOf(
        StrategyPreset(
            id = "auto_cascade",
            title = "Умный авто-каскад",
            description = "Автопереключение на лету: Сбалансированная → Агрессивная → DisOOB",
            args = listOf(
                "-T", "2.5", "-u", "3600",
                "-d", "1", "-o", "1+s", "-s", "2+s", "-a", "1",
                "-A", "t,r,s",
                "-f", "-1", "-t", "5", "-d", "1", "-s", "1+s", "-r", "1+s", "-a", "1",
                "-A", "t,r,s",
                "-q", "1+s", "-d", "2+s", "-M", "r,h,d", "-a", "1"
            )
        ),
        StrategyPreset(
            id = "balanced",
            title = "Сбалансированная (HTTPS/TLS)",
            description = "Disorder + OOB + Split по SNI (универсальный режим)",
            args = listOf("-d", "1", "-o", "1+s", "-s", "2+s", "-a", "1")
        ),
        StrategyPreset(
            id = "aggressive",
            title = "Агрессивная (спутниковый / жёсткий DPI)",
            description = "Fake TTL 5 + Disorder + Split + TLS record split",
            args = listOf("-f", "-1", "-t", "5", "-d", "1", "-s", "1+s", "-r", "1+s", "-a", "1")
        ),
        StrategyPreset(
            id = "tls_record",
            title = "TLS Record Split",
            description = "Разбиение TLS-записи + Disorder (корпоративные сети)",
            args = listOf("-r", "1+s", "-s", "1+s", "-d", "1", "-a", "1")
        ),
        StrategyPreset(
            id = "fake_ttl8",
            title = "Fake SNI (TTL 8)",
            description = "Фейковый пакет с подменой SNI + Split",
            args = listOf("-f", "-1", "-t", "8", "-n", "www.google.com", "-s", "1+s", "-a", "1")
        ),
        StrategyPreset(
            id = "disoob",
            title = "DisOOB + HTTP Mod",
            description = "Обратный OOB + модификация HTTP-заголовков",
            args = listOf("-q", "1+s", "-d", "2+s", "-M", "r,h,d", "-a", "1")
        ),
        StrategyPreset(
            id = "oob_only",
            title = "Лёгкая (OOB + Mod HTTP)",
            description = "Минимальное вмешательство без фейковых пакетов",
            args = listOf("-o", "1+s", "-M", "r,h,d", "-a", "1")
        )
    )

    // Strict allowlist of safe ByeDPI DPI-evasion flags (M-3)
    private val allowedNoArgFlags = setOf(
        "-N", "--no-domain",
        "-U", "--no-udp",
        "-S", "--md5sig",
        "-Y", "--drop-sack",
        "-Q", "--tls-sni-only"
    )
    private val allowedWithArgFlags = setOf(
        "-s", "--split",
        "-d", "--disorder",
        "-o", "--oob",
        "-q", "--disoob",
        "-f", "--fake",
        "-r", "--tlsrec",
        "-t", "--ttl",
        "-a", "--udp-fake",
        "-A", "--auto",
        "-T", "--timeout",
        "-u", "--cache-ttl",
        "-M", "--mod-http",
        "-n", "--fake-sni",
        "-K", "--proto",
        "-k", "--tls-sni",
        "-m", "--max-open",
        "-O", "--fake-offset",
        "-e", "--oob-data",
        "-l", "--fake-data",
        "-g", "--def-ttl",
        "-G", "--custom-ttl",
        "-b", "--buf-size",
        "-B", "--fake-tls-mod",
        "-F", "--ip-id",
        "-V", "--pf"
    )

    private var store: SettingsStore? = null

    private val _state = MutableStateFlow(VpnUiState())
    val state: StateFlow<VpnUiState> = _state.asStateFlow()

    private val _stats = MutableStateFlow(VpnTrafficStats())
    val stats: StateFlow<VpnTrafficStats> = _stats.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    @Synchronized
    fun init(context: Context) {
        if (store != null) return
        val s = SettingsStore(context)
        store = s
        _state.update {
            it.copy(
                selectedPresetId = s.selectedPresetId,
                customArgs = s.customArgs,
                dnsPrimary = s.dnsPrimary,
                dnsSecondary = s.dnsSecondary,
                enableIpv6 = s.enableIpv6,
                lastTestedAtMs = s.lastTestedAtMs,
                lastTestedDomain = s.lastTestedDomain,
                splitMode = s.splitMode,
                selectedApps = s.selectedApps,
                darkThemeOverride = s.darkThemeOverride
            )
        }
    }

    fun selectPreset(presetId: String) {
        if (presetId == "custom" || presets.any { it.id == presetId }) {
            store?.selectedPresetId = presetId
            _state.update { it.copy(selectedPresetId = presetId) }
        }
    }

    fun updateCustomArgs(raw: String) {
        store?.customArgs = raw
        _state.update { it.copy(customArgs = raw) }
    }

    fun updateDns(primary: String, secondary: String) {
        val p = primary.trim().ifEmpty { "1.1.1.1" }
        val s = secondary.trim()
        store?.dnsPrimary = p
        store?.dnsSecondary = s
        _state.update { it.copy(dnsPrimary = p, dnsSecondary = s) }
        log("DNS обновлён: $p" + if (s.isNotEmpty()) ", $s" else "")
    }

    fun setEnableIpv6(enabled: Boolean) {
        store?.enableIpv6 = enabled
        _state.update { it.copy(enableIpv6 = enabled) }
        log("IPv6 в туннеле: ${if (enabled) "включён" else "выключен"}")
    }

    fun recordAutoTest(domain: String) {
        val now = System.currentTimeMillis()
        store?.lastTestedAtMs = now
        store?.lastTestedDomain = domain
        _state.update { it.copy(lastTestedAtMs = now, lastTestedDomain = domain) }
    }

    fun setSplitMode(mode: SplitMode) {
        store?.splitMode = mode
        _state.update { it.copy(splitMode = mode) }
    }

    fun toggleAppSelection(packageName: String) {
        _state.update { current ->
            val next = if (packageName in current.selectedApps) {
                current.selectedApps - packageName
            } else {
                current.selectedApps + packageName
            }
            store?.selectedApps = next
            current.copy(selectedApps = next)
        }
    }

    fun clearSelectedApps() {
        store?.selectedApps = emptySet()
        _state.update { it.copy(selectedApps = emptySet()) }
    }

    fun setDarkTheme(dark: Boolean) {
        store?.darkThemeOverride = dark
        _state.update { it.copy(darkThemeOverride = dark) }
    }

    fun setAutoTesting(active: Boolean) {
        _state.update { it.copy(isAutoTesting = active) }
    }

    fun setActivePort(port: Int?) {
        _state.update { it.copy(activePort = port) }
    }

    fun setProbeState(probe: TunnelProbeState) {
        _state.update { it.copy(probeState = probe) }
    }

    private fun currentPreset(): StrategyPreset {
        val id = _state.value.selectedPresetId
        return presets.firstOrNull { it.id == id } ?: presets.first()
    }

    fun effectiveArgs(): List<String> {
        val cur = _state.value
        if (cur.selectedPresetId == "custom") {
            val sanitized = sanitizeCustomArgs(cur.customArgs)
            if (sanitized.isNotEmpty()) return sanitized
        }
        return currentPreset().args
    }

    fun effectiveTitle(): String {
        val cur = _state.value
        return if (cur.selectedPresetId == "custom") "Пользовательская стратегия" else currentPreset().title
    }

    fun setStatus(status: VpnStatus, error: String? = null) {
        val resetAll = status == VpnStatus.DISCONNECTED
        val resetSpeed = resetAll || status == VpnStatus.PAUSED
        _state.update {
            it.copy(
                status = status,
                errorMessage = error,
                activePort = if (resetAll || status == VpnStatus.PAUSED) null else it.activePort,
                probeState = if (status != VpnStatus.CONNECTED) TunnelProbeState.Idle else it.probeState
            )
        }
        if (resetAll) {
            _stats.value = VpnTrafficStats()
        } else if (resetSpeed) {
            _stats.update { it.copy(txSpeedBytesPerSec = 0L, rxSpeedBytesPerSec = 0L) }
        }
    }

    fun updateStats(txBytes: Long, rxBytes: Long, txSpeed: Long = 0L, rxSpeed: Long = 0L) {
        _stats.value = VpnTrafficStats(
            txBytes = txBytes,
            rxBytes = rxBytes,
            txSpeedBytesPerSec = txSpeed,
            rxSpeedBytesPerSec = rxSpeed
        )
    }

    fun log(message: String) {
        val line = "[${LocalTime.now().format(timeFormatter)}] $message"
        _logs.update { current -> (current + line).takeLast(250) }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    private fun sanitizeCustomArgs(raw: String): List<String> {
        val tokens = tokenizeArgs(raw)
        val result = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            val hasEq = token.contains("=")
            val key = token.substringBefore("=")
            when {
                key in allowedNoArgFlags && !hasEq -> {
                    result.add(token)
                    i++
                }
                key in allowedWithArgFlags -> {
                    if (hasEq) {
                        val value = token.substringAfter("=")
                        if (isSafeArgValue(value)) {
                            result.add(token)
                        } else {
                            skipped.add(token)
                        }
                        i++
                    } else if (i + 1 < tokens.size && isSafeArgValue(tokens[i + 1])) {
                        result.add(key)
                        result.add(tokens[i + 1])
                        i += 2
                    } else {
                        skipped.add(token)
                        i++
                    }
                }
                else -> {
                    skipped.add(token)
                    // If an unknown flag was followed by a non-flag value, skip the value too
                    if (!hasEq && token.startsWith("-") && i + 1 < tokens.size && !tokens[i + 1].startsWith("-")) {
                        i += 2
                    } else {
                        i++
                    }
                }
            }
        }
        if (skipped.isNotEmpty()) {
            log("Отфильтрованы неразрешённые флаги: ${skipped.joinToString(", ")}")
        }
        return result
    }

    private fun isSafeArgValue(value: String): Boolean {
        if (value.isEmpty() || value.length > 128) return false
        return value.all { ch ->
            ch.isLetterOrDigit() || ch in setOf('.', '-', '+', '_', ',', ':', '/')
        } && !value.contains("..")
    }

    private fun tokenizeArgs(input: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        for (ch in input.trim()) {
            when {
                quote != null -> {
                    if (ch == quote) quote = null else current.append(ch)
                }
                ch == '"' || ch == '\'' -> quote = ch
                ch.isWhitespace() -> {
                    if (current.isNotEmpty()) {
                        tokens.add(current.toString())
                        current.clear()
                    }
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) {
            tokens.add(current.toString())
        }
        return tokens
    }
}
