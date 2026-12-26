package app.lawnchair.allapps

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.lawnchair.data.folder.FolderEntry
import app.lawnchair.data.folder.model.FolderViewModel
import app.lawnchair.preferences.PreferenceManager
import app.lawnchair.preferences2.PreferenceManager2
import app.lawnchair.util.categorizeAppsWithSystemAndGoogle
import app.lawnchair.util.observeOnce
import com.android.launcher3.InvariantDeviceProfile.OnIDPChangeListener
import com.android.launcher3.allapps.AllAppsStore
import com.android.launcher3.allapps.AlphabeticalAppsList
import com.android.launcher3.allapps.BaseAllAppsAdapter.AdapterItem
import com.android.launcher3.allapps.PrivateProfileManager
import com.android.launcher3.allapps.WorkProfileManager
import com.android.launcher3.dagger.LauncherComponentProvider
import com.android.launcher3.model.data.AppInfo
import com.android.launcher3.model.data.FolderInfo
import com.android.launcher3.model.data.ItemInfo
import com.android.launcher3.model.data.WorkspaceData
import com.android.launcher3.util.ComponentKey
import com.android.launcher3.views.ActivityContext
import com.patrykmichalik.opto.core.onEach
import java.util.function.Predicate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Suppress("SYNTHETIC_PROPERTY_WITHOUT_JAVA_ORIGIN")
class LawnchairAlphabeticalAppsList<T>(
    private val context: T,
    private val appsStore: AllAppsStore<T>,
    workProfileManager: WorkProfileManager?,
    privateProfileManager: PrivateProfileManager?,
) : AlphabeticalAppsList<T>(context, appsStore, workProfileManager, privateProfileManager),
    OnIDPChangeListener,
    DefaultLifecycleObserver
    where T : Context, T : ActivityContext {

    private var hiddenApps: Set<String> = setOf()
    private var hideAppsOnHomeScreen: Boolean = false
    private var homeScreenApps: Set<ComponentKey> = emptySet()
    private var sortMode: AppDrawerSortMode = AppDrawerSortMode.ALPHABETICAL
    private var hasUsageAccess: Boolean = false
    private var usageMetrics: Map<String, AppUsageMetrics> = emptyMap()
    private var lastUsageStatsRefreshMs: Long = 0L
    private var usageStatsJob: Job? = null
    private var workspaceListenerRegistered: Boolean = false

    private val prefs2 = PreferenceManager2.getInstance(context)
    private val prefs = PreferenceManager.getInstance(context)
    private val bgDataModel = LauncherComponentProvider.get(context).bgDataModel

    private val viewModel = FolderViewModel(context.applicationContext as Application)
    private val folderList = mutableListOf<FolderEntry>()
    private val filteredList = mutableListOf<AppInfo>()
    private val pendingKeyUpdates = mutableSetOf<String>()

    private val workspaceDataListener: (WorkspaceData) -> Unit = { workspaceData ->
        val updatedApps = AppDrawerUsageStatsProvider.collectHomeScreenApps(workspaceData)
        context.lifecycleScope.launch(Dispatchers.Main.immediate) {
            if (homeScreenApps != updatedApps) {
                homeScreenApps = updatedApps
                onAppsUpdated()
            }
        }
    }

    init {
        context.deviceProfile.inv.addOnChangeListener(this)
        context.lifecycle.addObserver(this)
        try {
            prefs2.hiddenApps.onEach(launchIn = context.lifecycleScope) {
                hiddenApps = it
                onAppsUpdated()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to initialize hidden apps", t)
        }
        try {
            prefs2.hideAppsOnHomeScreen.onEach(launchIn = context.lifecycleScope) { hide ->
                hideAppsOnHomeScreen = hide
                updateWorkspaceDataSubscription(hide)
                onAppsUpdated()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to initialize hide apps on home screen preference", t)
        }
        try {
            prefs2.appDrawerSortMode.onEach(launchIn = context.lifecycleScope) { mode ->
                sortMode = mode
                if (mode.requiresUsageAccess) {
                    refreshUsageStats(force = true)
                } else {
                    usageStatsJob?.cancel()
                    onAppsUpdated()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to initialize app drawer sort mode preference", t)
        }
        observeFolders()
    }

    override fun onResume(owner: LifecycleOwner) {
        if (sortMode.requiresUsageAccess) {
            refreshUsageStats(force = true)
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        context.deviceProfile.inv.removeOnChangeListener(this)
        usageStatsJob?.cancel()
        updateWorkspaceDataSubscription(false)
    }

    private fun updateWorkspaceDataSubscription(subscribe: Boolean) {
        if (subscribe && !workspaceListenerRegistered) {
            workspaceListenerRegistered = true
            bgDataModel.addWorkspaceDataListener(workspaceDataListener)
        } else if (!subscribe && workspaceListenerRegistered) {
            workspaceListenerRegistered = false
            bgDataModel.removeWorkspaceDataListener(workspaceDataListener)
            homeScreenApps = emptySet()
        }
    }

    fun refreshUsageStats(force: Boolean = false) {
        if (!sortMode.requiresUsageAccess) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastUsageStatsRefreshMs < USAGE_STATS_REFRESH_THROTTLE_MS) return
        lastUsageStatsRefreshMs = now

        usageStatsJob?.cancel()
        usageStatsJob = context.lifecycleScope.launch {
            val granted = withContext(Dispatchers.IO) {
                AppDrawerUsageStatsProvider.hasUsageStatsPermission(context)
            }
            val metrics = if (granted) {
                withContext(Dispatchers.IO) {
                    AppDrawerUsageStatsProvider.queryUsageMetrics(context)
                }
            } else {
                emptyMap()
            }
            val changed = hasUsageAccess != granted || usageMetrics != metrics
            hasUsageAccess = granted
            usageMetrics = metrics
            if (changed || force) {
                onAppsUpdated()
            }
        }
    }

    private fun observeFolders() {
        viewModel.folders.observeOnce(context) { folders ->
            if (folders != null) {
                folderList.clear()
                folderList.addAll(folders)
                pendingKeyUpdates.clear()
                updateAdapterItems()
            }
        }
    }

    override fun isAlphabeticalOrder(): Boolean = sortMode == AppDrawerSortMode.ALPHABETICAL || !hasUsageAccess

    override fun getAppComparator(): Comparator<AppInfo> {
        val effectiveMode = if (hasUsageAccess) sortMode else AppDrawerSortMode.ALPHABETICAL
        return AppDrawerUsageStatsProvider.createComparator(
            sortMode = effectiveMode,
            metrics = usageMetrics,
            fallbackComparator = mAppNameComparator,
        )
    }

    override fun updateItemFilter(itemFilter: Predicate<ItemInfo>?) {
        mItemFilter = Predicate { info ->
            require(info is AppInfo) { "`info` must be an instance of `AppInfo`." }
            val componentKey = info.toComponentKey()
            val isHidden = hiddenApps.contains(componentKey.toString())
            val isOnHomeScreen = hideAppsOnHomeScreen && homeScreenApps.contains(componentKey)
            (itemFilter?.test(info) != false) && !isHidden && !isOnHomeScreen
        }
        onAppsUpdated()
    }

    override fun addAppsWithSections(appList: List<AppInfo?>?, startPosition: Int): Int {
        if (appList.isNullOrEmpty()) return startPosition
        val drawerListDefault = prefs.drawerList.get()
        filteredList.clear()
        var position = startPosition

        // Show app drawer folders only on main profile, to prevent state complexity
        if (isWorkOrPrivateSpace(appList)) return super.addAppsWithSections(appList, position)

        if (!drawerListDefault) {
            val validApps = appList.mapNotNull { it }
            val finalCategorizedApps = categorizeAppsWithSystemAndGoogle(validApps, context)

            finalCategorizedApps.forEach { (category, apps) ->
                if (apps.size == 1) {
                    mAdapterItems.add(AdapterItem.asApp(apps.first()))
                } else {
                    val folderInfo = FolderInfo().apply {
                        title = category
                        apps.forEach { add(it) }
                    }
                    mAdapterItems.add(AdapterItem.asFolder(folderInfo))
                }
                position++
            }
        } else {
            folderList.forEach { folderEntry ->
                val resolvedApps = folderEntry.itemComponentKeys.mapNotNull { keyString ->
                    val componentKey = ComponentKey.fromString(keyString) ?: return@mapNotNull null
                    appsStore.getApp(componentKey) ?: findReplacement(componentKey)?.also { app ->
                        if (pendingKeyUpdates.add("${folderEntry.id}/$keyString")) {
                            viewModel.replaceStaleKey(folderEntry.id, keyString, app.toComponentKey().toString())
                        }
                    }
                }.distinct()

                val minFolderSize = if (prefs.hideSingleAppFolders.get()) 2 else 1
                if (resolvedApps.size >= minFolderSize) {
                    val folderInfo = FolderInfo().apply {
                        id = folderEntry.id
                        title = folderEntry.title
                        resolvedApps.forEach { add(it) }
                    }
                    mAdapterItems.add(AdapterItem.asFolder(folderInfo))
                    position++

                    if (prefs.folderApps.get()) {
                        filteredList.addAll(resolvedApps)
                    }
                }
            }
            val remainingApps = appList.filterNot { app -> filteredList.contains(app) && prefs.folderApps.get() }
            position = super.addAppsWithSections(remainingApps, position)
        }

        return position
    }

    private fun findReplacement(key: ComponentKey): AppInfo? = appsStore.apps.singleOrNull {
        it.user == key.user && it.componentName?.packageName == key.componentName.packageName
    }

    override fun onIdpChanged(modelPropertiesChanged: Boolean) {
        onAppsUpdated()
    }

    companion object {
        private const val USAGE_STATS_REFRESH_THROTTLE_MS = 3_000L
    }
}
