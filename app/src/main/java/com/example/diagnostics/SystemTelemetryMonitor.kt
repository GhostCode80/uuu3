package com.example.diagnostics

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

data class EngineMemorySnapshot(
    val activePeers: Int = 0,
    val currentConnectionLimit: Int = 0,
    val uploadBufferBytes: Long = 0L,
    val downloadBufferBytes: Long = 0L
)

/**
 * Hysteresis-backed dynamic peer connection controller that avoids abrupt jumps
 * (e.g., never blindly forcing 200 -> 120 when memory is healthy or already below target).
 * Gradually steps peer connections down under sustained real memory pressure and
 * gradually recovers once PSS/free RAM stabilizes.
 */
class MemoryPressureController(
    private val baseConnectionsLimit: Int,
    private val floorConnectionsLimit: Int,
    private val lowFreeRamBytes: Long
) {
    private val steps: IntArray = buildSteps(baseConnectionsLimit, floorConnectionsLimit)
    private var stepIndex: Int = 0
    private var pressureStreak: Int = 0
    private var healthyStreak: Int = 0
    private var lastChangeMs: Long = 0L

    val currentLimit: Int get() = steps[stepIndex]
    val isReduced: Boolean get() = stepIndex > 0

    data class StepDecision(
        val previousLimit: Int,
        val newLimit: Int,
        val changed: Boolean,
        val reason: String
    )

    fun evaluate(
        availRamBytes: Long,
        pssBytes: Long,
        totalRamBytes: Long,
        isSystemLowMem: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): StepDecision {
        val prev = currentLimit
        val pssRatio = if (totalRamBytes > 0L && pssBytes > 0L) pssBytes.toFloat() / totalRamBytes.toFloat() else 0f
        val criticalRam = isSystemLowMem || (availRamBytes in 1L until (lowFreeRamBytes * 3L / 4L)) || pssRatio >= 0.30f
        val elevatedRam = (availRamBytes in 1L until lowFreeRamBytes) || pssRatio >= 0.22f
        val healthyRam = !isSystemLowMem &&
            (availRamBytes <= 0L || availRamBytes >= (lowFreeRamBytes * 14L / 10L)) &&
            (pssRatio == 0f || pssRatio <= 0.16f)

        val cooldownMet = lastChangeMs == 0L || (nowMs - lastChangeMs >= STEP_COOLDOWN_MS)

        if (criticalRam) {
            pressureStreak += 2
            healthyStreak = 0
            if (stepIndex < steps.lastIndex && cooldownMet) {
                stepIndex = (stepIndex + 1).coerceAtMost(steps.lastIndex)
                lastChangeMs = nowMs
                return StepDecision(prev, currentLimit, true, "critical_ram")
            }
        } else if (elevatedRam) {
            pressureStreak++
            healthyStreak = 0
            if (pressureStreak >= PRESSURE_HYSTERESIS && stepIndex < steps.lastIndex && cooldownMet) {
                stepIndex = (stepIndex + 1).coerceAtMost(steps.lastIndex)
                pressureStreak = 0
                lastChangeMs = nowMs
                return StepDecision(prev, currentLimit, true, "elevated_ram")
            }
        } else if (healthyRam) {
            pressureStreak = 0
            healthyStreak++
            if (healthyStreak >= RECOVERY_HYSTERESIS && stepIndex > 0 && (nowMs - lastChangeMs >= RECOVERY_COOLDOWN_MS)) {
                stepIndex = (stepIndex - 1).coerceAtLeast(0)
                healthyStreak = 0
                lastChangeMs = nowMs
                return StepDecision(prev, currentLimit, true, "ram_recovered")
            }
        } else {
            pressureStreak = (pressureStreak - 1).coerceAtLeast(0)
        }
        return StepDecision(prev, currentLimit, false, "")
    }

    fun onTrim(isCritical: Boolean, nowMs: Long = System.currentTimeMillis()): StepDecision {
        val prev = currentLimit
        healthyStreak = 0
        if (stepIndex < steps.lastIndex) {
            stepIndex = if (isCritical) {
                minOf(stepIndex + 2, steps.lastIndex)
            } else {
                (stepIndex + 1).coerceAtMost(steps.lastIndex)
            }
            lastChangeMs = nowMs
            return StepDecision(prev, currentLimit, currentLimit != prev, if (isCritical) "trim_critical" else "trim_low")
        }
        return StepDecision(prev, currentLimit, false, "")
    }

    companion object {
        private const val PRESSURE_HYSTERESIS = 2
        private const val RECOVERY_HYSTERESIS = 4
        private const val STEP_COOLDOWN_MS = 15_000L
        private const val RECOVERY_COOLDOWN_MS = 30_000L

        private fun buildSteps(base: Int, floor: Int): IntArray {
            val safeBase = base.coerceAtLeast(16)
            val safeFloor = floor.coerceIn(10, safeBase)
            if (safeBase == safeFloor) return intArrayOf(safeBase)
            val s1 = ((safeBase * 0.80f).toInt()).coerceIn(safeFloor, safeBase)
            val s2 = ((safeBase * 0.60f).toInt()).coerceIn(safeFloor, safeBase)
            return linkedSetOf(safeBase, s1, s2, safeFloor).toIntArray()
        }
    }
}

/**
 * Monitors battery %, charging state, thermal status, Doze/power-save transitions,
 * background restrictions, Wi-Fi/Mobile network drops & reconnects, process exit reasons,
 * CPU usage, and full memory snapshots (free RAM, PSS, RSS, Java heap, native heap,
 * direct buffers, and live torrent peer/buffer counts).
 */
object SystemTelemetryMonitor {
    private const val SAMPLE_INTERVAL_MS = 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var started = false

    @Volatile
    private var lastNetworkType = "UNKNOWN"

    @Volatile
    var engineMetricsProvider: (() -> EngineMemorySnapshot)? = null

    private var lastCpuTimeMs: Long = -1L
    private var lastWallTimeMs: Long = -1L
    private val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    fun start(context: Context) {
        if (started) return
        started = true
        val appCtx = context.applicationContext

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                        val pct = (level * 100) / scale
                        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                        if (pct in 1..15 && !charging) {
                            logSnapshot(appCtx, "Low battery warning ($pct%, discharging)", BlackBoxLevel.WARN)
                        }
                    }
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        val save = pm?.isPowerSaveMode == true
                        logSnapshot(appCtx, "Battery Saver ${if (save) "ENABLED" else "DISABLED"}", if (save) BlackBoxLevel.WARN else BlackBoxLevel.INFO)
                    }
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                            val idle = pm?.isDeviceIdleMode == true
                            BlackBoxLogger.logStructured(
                                eventName = DiagnosticEventNames.DOZE_RESTRICTION_OBSERVED,
                                severity = if (idle) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO,
                                category = BlackBoxCategory.SYSTEM,
                                component = "TELEMETRY",
                                outcome = DiagnosticOutcome.UPDATED,
                                reasonCode = if (idle) "doze_entered" else "doze_exited",
                                message = "Doze/Idle mode ${if (idle) "entered" else "exited"}",
                                meta = mapOf("doze_idle" to idle)
                            )
                            logSnapshot(appCtx, "Doze/Idle Mode ${if (idle) "ENTERED" else "EXITED"}", if (idle) BlackBoxLevel.WARN else BlackBoxLevel.INFO)
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appCtx.registerReceiver(receiver, filter)
            }
        }

        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching {
            cm?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = cm.getNetworkCapabilities(network)
                    val type = when {
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WIFI"
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "CELLULAR"
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ETHERNET"
                        else -> "ONLINE"
                    }
                    if (type != lastNetworkType) {
                        val prev = lastNetworkType
                        lastNetworkType = type
                        logSnapshot(appCtx, "Network changed: $prev -> $type", BlackBoxLevel.INFO, networkState = type)
                    }
                }

                override fun onLost(network: Network) {
                    lastNetworkType = "OFFLINE"
                    logSnapshot(appCtx, "Network LOST/OFFLINE", BlackBoxLevel.WARN, networkState = "OFFLINE")
                }
            })
        }

        scope.launch {
            recordPreviousExitReason(appCtx)
            while (isActive) {
                logSnapshot(appCtx, "Periodic health sample", BlackBoxLevel.INFO)
                delay(SAMPLE_INTERVAL_MS)
            }
        }
    }

    private fun recordPreviousExitReason(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 1)
            val latest = reasons.firstOrNull() ?: return
            val label = when (latest.reason) {
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                else -> "REASON_${latest.reason}"
            }
            BlackBoxLogger.logProcessRestart(
                reason = label,
                description = latest.description.orEmpty().take(180),
                importance = latest.importance,
                pssKb = latest.pss
            )
        }
    }

    fun logTrimMemory(context: Context, level: Int) {
        val label = when (level) {
            80 -> "TRIM_MEMORY_COMPLETE (80)"
            15 -> "TRIM_MEMORY_RUNNING_CRITICAL (15)"
            10 -> "TRIM_MEMORY_RUNNING_LOW (10)"
            5 -> "TRIM_MEMORY_RUNNING_MODERATE (5)"
            else -> "TRIM_MEMORY (level=$level)"
        }
        val live = runCatching { DeviceProfile.readLiveStats(context) }.getOrNull()
        val availMb = live?.let { it.availRamBytes / (1024L * 1024L) } ?: -1L
        val pssBytes = readProcessPssBytes()
        val pssMb = if (pssBytes > 0L) pssBytes / (1024L * 1024L) else -1L
        val genuinePressure = (availMb in 1L..349L) || pssMb >= 400L
        val bLvl = when {
            genuinePressure -> BlackBoxLevel.ERROR
            level >= 10 -> BlackBoxLevel.WARN
            else -> BlackBoxLevel.INFO
        }
        BlackBoxLogger.logStructured(
            eventName = if (genuinePressure) DiagnosticEventNames.APP_LOW_MEMORY_WARNING else DiagnosticEventNames.APP_MEMORY_TRIM,
            severity = DiagnosticSeverity.fromBlackBoxLevel(bLvl),
            category = BlackBoxCategory.SYSTEM,
            component = "TELEMETRY",
            operation = "on_trim_memory",
            outcome = DiagnosticOutcome.UPDATED,
            reasonCode = if (genuinePressure) "genuine_pressure" else "os_trim",
            message = "Memory trim $label avail=${availMb}MB pss=${pssMb}MB",
            meta = mapOf("trim_level" to level, "avail_ram_mb" to availMb, "pss_mb" to pssMb, "pressure" to genuinePressure)
        )
        logSnapshot(
            context,
            "Memory trim callback: $label (avail=${availMb}MB pss=${pssMb}MB pressure=$genuinePressure)",
            bLvl,
            trimLevel = level
        )
    }

    fun readProcessPssBytes(): Long {
        return runCatching {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            info.totalPss.toLong() * 1024L
        }.getOrDefault(-1L)
    }

    private fun readProcessRssMb(): Long {
        return runCatching {
            val status = File("/proc/self/status")
            if (!status.exists()) return@runCatching -1L
            status.useLines { lines ->
                val line = lines.firstOrNull { it.startsWith("VmRSS:") } ?: return@useLines -1L
                val kb = line.substringAfter("VmRSS:").trim().substringBefore(' ').toLongOrNull() ?: return@useLines -1L
                kb / 1024L
            }
        }.getOrDefault(-1L)
    }

    private fun readDirectBufferMb(): Long {
        return runCatching {
            // Safe reflection for environments exposing java.lang.management BufferPoolMXBean
            val mgmt = Class.forName("java.lang.management.ManagementFactory")
            val poolClass = Class.forName("java.lang.management.BufferPoolMXBean")
            val method = mgmt.getMethod("getPlatformMXBeans", Class::class.java)
            @Suppress("UNCHECKED_CAST")
            val pools = method.invoke(null, poolClass) as? List<*> ?: return@runCatching -1L
            val getName = poolClass.getMethod("getName")
            val getMemUsed = poolClass.getMethod("getMemoryUsed")
            for (p in pools) {
                if (p == null) continue
                val name = getName.invoke(p) as? String ?: continue
                if (name.equals("direct", ignoreCase = true)) {
                    val bytes = (getMemUsed.invoke(p) as? Number)?.toLong() ?: return@runCatching -1L
                    return@runCatching bytes / (1024L * 1024L)
                }
            }
            -1L
        }.getOrDefault(-1L)
    }

    @Synchronized
    private fun sampleCpuUsagePercent(): Float {
        val nowWall = System.currentTimeMillis()
        val nowCpu = runCatching { Process.getElapsedCpuTime() }.getOrDefault(-1L)
        if (nowCpu < 0L) return -1f
        val prevWall = lastWallTimeMs
        val prevCpu = lastCpuTimeMs
        lastWallTimeMs = nowWall
        lastCpuTimeMs = nowCpu
        if (prevWall <= 0L || prevCpu < 0L) return -1f
        val wallDelta = (nowWall - prevWall).coerceAtLeast(1L)
        val cpuDelta = (nowCpu - prevCpu).coerceAtLeast(0L)
        return ((cpuDelta.toFloat() / (wallDelta.toFloat() * cpuCores)) * 100f).coerceIn(0f, 100f)
    }

    fun onForegroundStateChanged(context: Context, isForeground: Boolean) {
        BlackBoxLogger.logStructured(
            eventName = if (isForeground) DiagnosticEventNames.APP_FOREGROUND else DiagnosticEventNames.APP_BACKGROUND,
            severity = DiagnosticSeverity.INFO,
            category = BlackBoxCategory.SYSTEM,
            component = "APP_LIFECYCLE",
            operation = "lifecycle_visibility",
            outcome = DiagnosticOutcome.UPDATED,
            previousState = if (isForeground) "BACKGROUND" else "FOREGROUND",
            newState = if (isForeground) "FOREGROUND" else "BACKGROUND",
            message = "App moved to ${if (isForeground) "FOREGROUND" else "BACKGROUND"}"
        )
        logSnapshot(
            context = context,
            prefix = "App moved to ${if (isForeground) "FOREGROUND" else "BACKGROUND"}",
            level = BlackBoxLevel.INFO
        )
    }

    fun onConfigurationChanged(context: Context, detail: String) {
        logSnapshot(
            context = context,
            prefix = "Configuration changed: $detail",
            level = BlackBoxLevel.INFO
        )
    }

    fun logSnapshot(
        context: Context,
        prefix: String,
        level: BlackBoxLevel = BlackBoxLevel.INFO,
        trimLevel: Int = -1,
        networkState: String = lastNetworkType
    ) {
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val availRamMb = mi.availMem / (1024L * 1024L)
            val totalRamMb = mi.totalMem / (1024L * 1024L)
            val rt = Runtime.getRuntime()
            val heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
            val heapMaxMb = rt.maxMemory() / (1024L * 1024L)
            val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
            val pssBytes = readProcessPssBytes()
            val pssMb = if (pssBytes >= 0L) pssBytes / (1024L * 1024L) else -1L
            val rssMb = readProcessRssMb()
            val directBufMb = readDirectBufferMb()
            val cpuPct = sampleCpuUsagePercent()
            val engineSnap = runCatching { engineMetricsProvider?.invoke() }.getOrNull() ?: EngineMemorySnapshot()
            val freeStorageBytes = runCatching { context.filesDir.usableSpace }.getOrDefault(-1L)
            val procImportance = runCatching {
                val info = ActivityManager.RunningAppProcessInfo()
                ActivityManager.getMyMemoryState(info)
                info.importance
            }.getOrDefault(-1)

            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val batteryPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val charging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bm?.isCharging == true
            } else false

            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val powerSave = pm?.isPowerSaveMode == true
            val dozeIdle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pm?.isDeviceIdleMode == true else false
            val ignoringBatOpt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { pm?.isIgnoringBatteryOptimizations(context.packageName) == true }.getOrDefault(false)
            } else true
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) pm?.currentThermalStatus ?: -1 else -1
            val bgRestricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                am?.isBackgroundRestricted == true
            } else false
            val standbyBucket = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? android.app.usage.UsageStatsManager
                    usm?.appStandbyBucket ?: -1
                }.getOrDefault(-1)
            } else -1

            if (freeStorageBytes >= 0L) {
                BlackBoxLogger.updateLiveFlowRates(availableStorageBytes = freeStorageBytes)
            }

            val effectiveLevel = if (availRamMb in 1..350L && level == BlackBoxLevel.INFO) BlackBoxLevel.WARN else level
            val msg = buildString {
                append("$prefix | freeRAM=${availRamMb}MB")
                if (pssMb >= 0L) append(" pss=${pssMb}MB")
                if (rssMb >= 0L) append(" rss=${rssMb}MB")
                append(" heap=${heapUsedMb}/${heapMaxMb}MB nat=${nativeHeapMb}MB")
                if (directBufMb >= 0L) append(" dir=${directBufMb}MB")
                if (cpuPct >= 0f) append(" cpu=${String.format(Locale.US, "%.1f", cpuPct)}%")
                if (engineSnap.activePeers > 0 || engineSnap.currentConnectionLimit > 0) {
                    append(" peers=${engineSnap.activePeers}/${engineSnap.currentConnectionLimit}")
                }
                append(" bat=$batteryPct%(${if (charging) "CHG" else "BAT"}) net=$networkState")
                if (thermal >= 0) append(" therm=$thermal")
                if (powerSave) append(" SAVE=ON")
                if (dozeIdle) append(" DOZE=ON")
                if (bgRestricted) append(" BG_RESTRICTED")
            }

            val extraMeta = HashMap<String, Any?>(12)
            extraMeta["total_ram_mb"] = totalRamMb
            extraMeta["heap_max_mb"] = heapMaxMb
            extraMeta["native_heap_mb"] = nativeHeapMb
            if (pssMb >= 0L) extraMeta["pss_mb"] = pssMb
            if (rssMb >= 0L) extraMeta["rss_mb"] = rssMb
            if (directBufMb >= 0L) extraMeta["direct_buf_mb"] = directBufMb
            if (cpuPct >= 0f) extraMeta["cpu_pct"] = cpuPct.toDouble()
            extraMeta["bg_restricted"] = bgRestricted
            extraMeta["ignoring_bat_opt"] = ignoringBatOpt
            if (standbyBucket >= 0) extraMeta["standby_bucket"] = standbyBucket
            if (procImportance >= 0) extraMeta["proc_importance"] = procImportance
            if (freeStorageBytes >= 0L) extraMeta["free_storage_mb"] = freeStorageBytes / (1024L * 1024L)
            extraMeta["active_peers"] = engineSnap.activePeers
            extraMeta["conn_limit"] = engineSnap.currentConnectionLimit
            extraMeta["ul_buf_kb"] = engineSnap.uploadBufferBytes / 1024L
            extraMeta["dl_buf_kb"] = engineSnap.downloadBufferBytes / 1024L

            BlackBoxLogger.logSystemHealth(
                message = msg,
                availRamMb = availRamMb,
                heapUsedMb = heapUsedMb,
                batteryPct = batteryPct,
                charging = charging,
                thermalStatus = thermal,
                trimLevel = trimLevel,
                networkState = networkState,
                powerSave = powerSave,
                dozeIdle = dozeIdle,
                level = effectiveLevel,
                extraMeta = extraMeta
            )
        }
    }
}
