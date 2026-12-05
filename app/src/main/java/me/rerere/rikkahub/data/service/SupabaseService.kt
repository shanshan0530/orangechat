/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.rikkahub.data.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.datastore.SystemToolsSetting
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.tools.SystemTools
import java.net.HttpURLConnection
import java.net.URL

@Serializable
data class SupabaseSyncData(
    val timestamp: String,
    val location: SupabaseLocationData? = null,
    val appUsage: List<SupabaseAppUsageData> = emptyList(),
    val notifications: List<SupabaseNotificationData> = emptyList(),
    val foregroundApp: String = "",
    val deviceEvent: String? = null,
    val health: SupabaseHealthData? = null,
)

@Serializable
data class SupabaseLocationData(
    val latitude: Double,
    val longitude: Double,
    val address: String = "",
    val city: String = "",
    val district: String = "",
    val street: String = "",
)

@Serializable
data class SupabaseAppUsageData(
    val packageName: String,
    val appName: String,
    val totalTimeInForeground: Long,
    val lastTimeUsed: Long,
)

@Serializable
data class SupabaseNotificationData(
    val packageName: String,
    val appName: String,
    val title: String,
    val content: String,
    val timestamp: Long,
    val category: String? = null,
)

@Serializable
data class SupabaseHealthData(
    val heartRate: Int? = null,
    val stepsToday: Int? = null,
    val caloriesToday: Int? = null,
    val hrRestingToday: Int? = null,
    val hrMaxToday: Int? = null,
    val hrMinToday: Int? = null,
    val hrAvgToday: Int? = null,
    val spo2: Int? = null,
    val spo2AvgToday: Int? = null,
    val stress: Int? = null,
    val stressAvgToday: Int? = null,
    val sleepStartMs: Long? = null,
    val sleepWakeupMs: Long? = null,
    val sleepTotalMinutes: Int? = null,
    val sleepDeepMinutes: Int? = null,
    val sleepLightMinutes: Int? = null,
    val sleepRemMinutes: Int? = null,
)

class SupabaseService(val grant: String) {
    val scopes get() = PairedGateway.scopes(PairedGateway.read(grant))

    suspend fun insertRow(data: SupabaseSyncData): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val fields = scopes
            val payload = org.json.JSONObject()
            val json = Json { explicitNulls = false }
            if (data.deviceEvent == null) {
                if ("location" in fields && data.location != null)
                    payload.put("location", org.json.JSONObject(json.encodeToString(SupabaseLocationData.serializer(), data.location)))
                if ("foreground" in fields && data.foregroundApp.isNotBlank()) payload.put("foreground", data.foregroundApp)
                if ("usage" in fields && data.appUsage.isNotEmpty())
                    payload.put("usage", org.json.JSONArray(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(SupabaseAppUsageData.serializer()), data.appUsage)))
                if ("notifications" in fields && data.notifications.isNotEmpty())
                    payload.put("notifications", org.json.JSONArray(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(SupabaseNotificationData.serializer()), data.notifications)))
                if ("health" in fields && data.health != null)
                    payload.put("health", org.json.JSONObject(json.encodeToString(SupabaseHealthData.serializer(), data.health)))
                if (payload.length() == 0) return@runCatching
            } else require("event" in fields)
            GatewayDelivery.report(grant, org.json.JSONObject().put("event_id", java.util.UUID.randomUUID().toString())
                .put("occurred_at", data.timestamp).put("kind", data.deviceEvent ?: "snapshot").put("payload", payload))
        }
    }
}

suspend fun SupabaseService.insertDeviceEvent(eventType: String): Result<Unit> {
    return runCatching {
        val timestamp = java.time.Instant.now().toString()
        val syncData = SupabaseSyncData(
            timestamp = timestamp,
            deviceEvent = eventType
        )
        insertRow(syncData).getOrThrow()
        Log.d("SupabaseService", "insertDeviceEvent queued, eventType=$eventType")
    }.onFailure { e ->
        Log.e("SupabaseService", "insertDeviceEvent failed, eventType=$eventType", e)
    }.map { }
}

internal fun canReportField(context: Context, settings: SystemToolsSetting, field: String): Boolean =
    when (field) {
        "location" -> settings.locationAccess && SystemTools.hasLocationPermission(context)
        "usage", "foreground" -> settings.appUsageAccess && SystemTools.hasAppUsagePermission(context)
        "notifications" -> settings.notificationAccess &&
            android.provider.Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                ?.split(':')?.mapNotNull { android.content.ComponentName.unflattenFromString(it) }
                ?.contains(android.content.ComponentName(context, RikkaNotificationListenerService::class.java)) == true
        "health" -> settings.gadgetbridgeEnabled &&
            me.rerere.rikkahub.data.gadgetbridge.GadgetbridgeReader.dbFileExists(settings.gadgetbridgeDbPath)
        else -> false
    }

suspend fun SupabaseService.collectAndUpload(context: Context): Result<Unit> {
    return runCatching {
        val settingsStore = org.koin.core.context.GlobalContext.get().get<SettingsStore>()
        val settings = settingsStore.settingsFlowRaw.first()

        val timestamp = java.time.Instant.now().toString()

        check(settings.systemToolsSetting.supabaseEnabled && settings.systemToolsSetting.deviceGrant == grant)
        val allowed = scopes.filter { canReportField(context, settings.systemToolsSetting, it) }.toSet()

        // Collect location
        var locationData: SupabaseLocationData? = null
        try {
            if ("location" in allowed) {
                val amapApiKey = settings.systemToolsSetting.amapApiKey
                if (amapApiKey.isNotBlank()) {
                    // 有高德API Key，获取完整地址信息
                    val amapService = AmapService(amapApiKey)
                    val locationService = LocationService(context, amapService)
                    val locationResult = locationService.getCurrentLocation(amapApiKey)
                    if (locationResult.isSuccess) {
                        val loc = locationResult.getOrThrow()

                        locationData = SupabaseLocationData(
                            latitude = loc.latitude,
                            longitude = loc.longitude,
                            address = loc.address,
                            city = loc.city,
                            district = loc.district,
                            street = loc.street
                        )
                    } else {

                        // 高德失败，尝试只获取坐标
                        val locationService = LocationService(context, AmapService(""))
                        val coordResult = locationService.getCoordinatesOnly()
                        if (coordResult.isSuccess) {
                            val loc = coordResult.getOrThrow()
                            locationData = SupabaseLocationData(latitude = loc.latitude, longitude = loc.longitude)
                        }
                    }
                } else {
                    // 没有高德API Key，只获取坐标
                    val locationService = LocationService(context, AmapService(""))
                    val locationResult = locationService.getCoordinatesOnly()
                    if (locationResult.isSuccess) {
                        val loc = locationResult.getOrThrow()

                        locationData = SupabaseLocationData(latitude = loc.latitude, longitude = loc.longitude)
                    }
                }
            } else {
                android.util.Log.w("SupabaseService", "Location access disabled, skipping location")
            }
        } catch (e: Exception) {
            android.util.Log.w("SupabaseService", "Failed to collect location", e)
        }

        // Collect app usage
        var appUsageData = emptyList<SupabaseAppUsageData>()
        try {
            if ("usage" in allowed) {
                val appUsageService = AppUsageService(context)
                val usageResult = appUsageService.getTodayUsageStats()
                if (usageResult.isSuccess) {
                    appUsageData = usageResult.getOrThrow().take(10).map { info ->
                        SupabaseAppUsageData(
                            packageName = info.packageName,
                            appName = info.appName,
                            totalTimeInForeground = info.totalTimeInForeground,
                            lastTimeUsed = info.lastTimeUsed
                        )
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("SupabaseService", "Failed to collect app usage", e)
        }

        // Collect notifications
        var notificationData = emptyList<SupabaseNotificationData>()
        try {
            if ("notifications" in allowed) {
                val recentNotifications = RikkaNotificationListenerService.recentNotifications.value
                notificationData = recentNotifications.take(20).map { notif ->
                    SupabaseNotificationData(
                        packageName = notif.packageName,
                        appName = notif.appName,
                        title = notif.title,
                        content = notif.content,
                        timestamp = notif.timestamp,
                        category = notif.category
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("SupabaseService", "Failed to collect notifications", e)
        }

        // Collect foreground app
        var foregroundApp = ""
        try {
            if ("foreground" in allowed) {
                val appUsageService = AppUsageService(context)
                val result = appUsageService.getForegroundApp()
                if (result.isSuccess) {
                    foregroundApp = result.getOrThrow()
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("SupabaseService", "Failed to get foreground app", e)
        }

        // Collect health data (Gadgetbridge)
        var healthData: SupabaseHealthData? = null
        try {
            if ("health" in allowed) {
                val gbPath = settings.systemToolsSetting.gadgetbridgeDbPath
                if (me.rerere.rikkahub.data.gadgetbridge.GadgetbridgeReader.dbFileExists(gbPath)) {
                    val dailySummaries = me.rerere.rikkahub.data.gadgetbridge.GadgetbridgeReader
                        .readDailySummaries(7, gbPath)
                    val todaySummary = dailySummaries.lastOrNull() // 与 HealthVM 取"今日"同样的写法

                    val latestActivity = me.rerere.rikkahub.data.gadgetbridge.GadgetbridgeReader
                        .readLatestActivitySample(gbPath)

                    val (latestSpo2, latestStress) = me.rerere.rikkahub.data.gadgetbridge.GadgetbridgeReader
                        .readLatestSpo2AndStress(gbPath)

                    // 取最近一条睡眠记录。如需排除"小睡"，把下一行换成：
                    // .readSleepSummaries(7, gbPath).firstOrNull { !it.isNap }
                    val latestSleep = me.rerere.rikkahub.data.gadgetbridge.GadgetbridgeReader
                        .readSleepSummaries(7, gbPath).firstOrNull()

                    healthData = SupabaseHealthData(
                        heartRate = latestActivity?.heartRate,
                        stepsToday = todaySummary?.steps,
                        caloriesToday = todaySummary?.calories,
                        hrRestingToday = todaySummary?.hrResting,
                        hrMaxToday = todaySummary?.hrMax,
                        hrMinToday = todaySummary?.hrMin,
                        hrAvgToday = todaySummary?.hrAvg,
                        spo2 = latestSpo2,
                        spo2AvgToday = todaySummary?.spo2Avg,
                        stress = latestStress,
                        stressAvgToday = todaySummary?.stressAvg,
                        sleepStartMs = latestSleep?.timestamp,
                        sleepWakeupMs = latestSleep?.wakeupTime,
                        sleepTotalMinutes = latestSleep?.totalDuration,
                        sleepDeepMinutes = latestSleep?.deepSleep,
                        sleepLightMinutes = latestSleep?.lightSleep,
                        sleepRemMinutes = latestSleep?.remSleep,
                    )

                }
            } else {
                android.util.Log.d("SupabaseService", "gadgetbridgeEnabled=false, skip health data")
            }
        } catch (e: Exception) {
            android.util.Log.e("SupabaseService", "Failed to collect health data", e)
        }

        val syncData = SupabaseSyncData(
            timestamp = timestamp,
            location = locationData,
            appUsage = appUsageData,
            notifications = notificationData,
            foregroundApp = foregroundApp,
            health = healthData,
        )

        insertRow(syncData).getOrThrow()
    }
}
