package app.lawnchair.allapps

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.android.launcher3.LauncherSettings.Favorites
import com.android.launcher3.model.data.AppInfo
import com.android.launcher3.model.data.FolderInfo
import com.android.launcher3.model.data.ItemInfo
import com.android.launcher3.model.data.WorkspaceData
import com.android.launcher3.model.data.WorkspaceItemInfo
import com.android.launcher3.util.ComponentKey
import java.util.concurrent.TimeUnit

data class AppUsageMetrics(
    val totalTimeInForegroundMs: Long,
    val launchCount: Int,
    val lastTimeUsedMs: Long,
)

object AppDrawerUsageStatsProvider {

    private const val TAG = "AppDrawerUsageStats"
    private val DEFAULT_WINDOW_MS = TimeUnit.DAYS.toMillis(30)
    private const val CACHE_TTL_MS = 2_000L

    private val cacheLock = Any()

    @Volatile
    private var cachedMetrics: Map<String, AppUsageMetrics> = emptyMap()

    @Volatile
    private var cachedAtElapsedMs: Long = 0L

    fun hasUsageStatsPermission(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        }
        return when (mode) {
            AppOpsManager.MODE_ALLOWED -> true

            AppOpsManager.MODE_DEFAULT ->
                context.checkCallingOrSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) ==
                    PackageManager.PERMISSION_GRANTED

            else -> false
        }
    }

    fun queryUsageMetrics(
        context: Context,
        windowMs: Long = DEFAULT_WINDOW_MS,
        forceRefresh: Boolean = false,
    ): Map<String, AppUsageMetrics> {
        if (!hasUsageStatsPermission(context)) return emptyMap()

        val elapsedNow = SystemClock.elapsedRealtime()
        if (!forceRefresh && windowMs == DEFAULT_WINDOW_MS && elapsedNow - cachedAtElapsedMs < CACHE_TTL_MS) {
            return cachedMetrics
        }

        val usageStatsManager =
            context.getSystemService(UsageStatsManager::class.java) ?: return emptyMap()
        val now = System.currentTimeMillis()
        val startTime = (now - windowMs).coerceAtLeast(0L)

        val foregroundDurations = HashMap<String, Long>()
        val lastUsedTimes = HashMap<String, Long>()
        val launchCounts = HashMap<String, Int>()

        try {
            val aggregatedStats = usageStatsManager.queryAndAggregateUsageStats(startTime, now)
            aggregatedStats.values.forEach { stat ->
                val packageName = stat.packageName
                if (packageName.isNullOrEmpty() || packageName == context.packageName) {
                    return@forEach
                }
                foregroundDurations[packageName] =
                    (foregroundDurations[packageName] ?: 0L) + stat.totalTimeInForeground
                lastUsedTimes[packageName] =
                    maxOf(lastUsedTimes[packageName] ?: 0L, stat.lastTimeUsed)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query aggregated usage stats", e)
        }

        try {
            val events = usageStatsManager.queryEvents(startTime, now)
            if (events != null) {
                val event = UsageEvents.Event()
                val resumedEventType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    @Suppress("DEPRECATION")
                    UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                var lastForegroundPackage: String? = null
                while (events.hasNextEvent()) {
                    events.getNextEvent(event)
                    val packageName = event.packageName
                    val eventType = event.eventType
                    if (eventType == resumedEventType) {
                        if (!packageName.isNullOrEmpty() && packageName != lastForegroundPackage) {
                            lastForegroundPackage = packageName
                            if (packageName != context.packageName) {
                                launchCounts[packageName] = (launchCounts[packageName] ?: 0) + 1
                                lastUsedTimes[packageName] =
                                    maxOf(lastUsedTimes[packageName] ?: 0L, event.timeStamp)
                            }
                        }
                    } else if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        (
                            eventType == UsageEvents.Event.SCREEN_NON_INTERACTIVE ||
                                eventType == UsageEvents.Event.KEYGUARD_SHOWN
                            )
                    ) {
                        lastForegroundPackage = null
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query usage events", e)
        }

        val allPackages = HashSet<String>(foregroundDurations.size + launchCounts.size).apply {
            addAll(foregroundDurations.keys)
            addAll(launchCounts.keys)
            addAll(lastUsedTimes.keys)
        }

        val result = HashMap<String, AppUsageMetrics>(allPackages.size)
        allPackages.forEach { packageName ->
            result[packageName] = AppUsageMetrics(
                totalTimeInForegroundMs = foregroundDurations[packageName] ?: 0L,
                launchCount = launchCounts[packageName] ?: 0,
                lastTimeUsedMs = lastUsedTimes[packageName] ?: 0L,
            )
        }
        if (windowMs == DEFAULT_WINDOW_MS) {
            synchronized(cacheLock) {
                cachedMetrics = result
                cachedAtElapsedMs = SystemClock.elapsedRealtime()
            }
        }
        return result
    }

    fun createComparator(
        sortMode: AppDrawerSortMode,
        metrics: Map<String, AppUsageMetrics>,
        fallbackComparator: Comparator<AppInfo>,
    ): Comparator<AppInfo> {
        if (sortMode == AppDrawerSortMode.ALPHABETICAL) {
            return fallbackComparator
        }
        return Comparator { a, b ->
            val metricsA = a.componentName?.packageName?.let(metrics::get)
            val metricsB = b.componentName?.packageName?.let(metrics::get)

            val primaryCompare = when (sortMode) {
                AppDrawerSortMode.USAGE_DURATION -> {
                    val durationA = metricsA?.totalTimeInForegroundMs ?: 0L
                    val durationB = metricsB?.totalTimeInForegroundMs ?: 0L
                    durationB.compareTo(durationA)
                }

                AppDrawerSortMode.USAGE_FREQUENCY -> {
                    val countA = metricsA?.launchCount ?: 0
                    val countB = metricsB?.launchCount ?: 0
                    val countCompare = countB.compareTo(countA)
                    if (countCompare != 0) {
                        countCompare
                    } else {
                        val durationA = metricsA?.totalTimeInForegroundMs ?: 0L
                        val durationB = metricsB?.totalTimeInForegroundMs ?: 0L
                        durationB.compareTo(durationA)
                    }
                }

                AppDrawerSortMode.ALPHABETICAL -> 0
            }
            if (primaryCompare != 0) return@Comparator primaryCompare

            val lastUsedA = metricsA?.lastTimeUsedMs ?: 0L
            val lastUsedB = metricsB?.lastTimeUsedMs ?: 0L
            val recencyCompare = lastUsedB.compareTo(lastUsedA)
            if (recencyCompare != 0) return@Comparator recencyCompare

            fallbackComparator.compare(a, b)
        }
    }

    fun collectHomeScreenApps(workspaceData: WorkspaceData): Set<ComponentKey> {
        val result = HashSet<ComponentKey>()
        for (item in workspaceData) {
            when {
                item is WorkspaceItemInfo && item.itemType == Favorites.ITEM_TYPE_APPLICATION -> {
                    if (isPlacedOnHomeScreenOrFolder(item, workspaceData)) {
                        item.componentKey?.let(result::add)
                    }
                }

                item is FolderInfo && isHomeScreenContainer(item.container) -> {
                    for (child in item.getContents()) {
                        if (child is WorkspaceItemInfo && child.itemType == Favorites.ITEM_TYPE_APPLICATION) {
                            child.componentKey?.let(result::add)
                        }
                    }
                }
            }
        }
        return result
    }

    private fun isHomeScreenContainer(container: Int): Boolean = container == Favorites.CONTAINER_DESKTOP || container == Favorites.CONTAINER_HOTSEAT

    private fun isPlacedOnHomeScreenOrFolder(
        item: ItemInfo,
        workspaceData: WorkspaceData,
    ): Boolean {
        if (isHomeScreenContainer(item.container)) return true
        if (item.container < 0) return false
        val parent = workspaceData[item.container]
        return parent is FolderInfo && isHomeScreenContainer(parent.container)
    }
}
