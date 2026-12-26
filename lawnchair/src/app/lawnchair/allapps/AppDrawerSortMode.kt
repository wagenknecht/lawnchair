package app.lawnchair.allapps

import androidx.annotation.StringRes
import com.android.launcher3.R

enum class AppDrawerSortMode(
    val value: String,
    @StringRes val labelRes: Int,
) {
    ALPHABETICAL("alphabetical", R.string.app_drawer_sort_alphabetical),
    USAGE_DURATION("usage_duration", R.string.app_drawer_sort_usage_duration),
    USAGE_FREQUENCY("usage_frequency", R.string.app_drawer_sort_usage_frequency),
    ;

    val requiresUsageAccess: Boolean
        get() = this != ALPHABETICAL

    override fun toString(): String = value

    companion object {
        fun fromString(value: String): AppDrawerSortMode = entries.firstOrNull { it.value == value } ?: ALPHABETICAL
    }
}
