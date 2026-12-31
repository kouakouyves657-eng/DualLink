package com.duallink.app.rules

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.duallink.app.core.AppRuleEntry
import com.duallink.app.core.AppRuleMode
import com.duallink.app.core.SchedulerMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "duallink_settings")

class AppRulesRepository(private val context: Context) {

    private val onboardingDoneKey = booleanPreferencesKey("onboarding_done")
    private val schedulerModeKey = stringPreferencesKey("scheduler_mode")
    private val dataLimitMbKey = longPreferencesKey("data_limit_mb") // 0 = off

    private val suggestExcludeKeywords = listOf(
        "bank", "pay", "upi", "bhim", "gpay", "tez", "phonepe", "paytm", "cred",
        "sbi", "hdfc", "icici", "axis", "kotak", "yono", "netbank",
        "game", "pubg", "bgmi", "codm", "freefire", "roblox", "minecraft", "genshin", "supercell"
    )

    val isOnboardingDone: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[onboardingDoneKey] ?: false
    }

    val schedulerMode: Flow<SchedulerMode> = context.dataStore.data.map { prefs ->
        val raw = prefs[schedulerModeKey] ?: SchedulerMode.MAX_SPEED.name
        runCatching { SchedulerMode.valueOf(raw) }.getOrDefault(SchedulerMode.MAX_SPEED)
    }

    val dataLimitMb: Flow<Long> = context.dataStore.data.map { prefs ->
        prefs[dataLimitMbKey] ?: 0L
    }

    val rulesMap: Flow<Map<String, AppRuleMode>> = context.dataStore.data.map { prefs ->
        val out = mutableMapOf<String, AppRuleMode>()
        prefs.asMap().forEach { (key, value) ->
            if (key.name.startsWith("rule_") && value is String) {
                val pkg = key.name.removePrefix("rule_")
                val mode = runCatching { AppRuleMode.valueOf(value) }.getOrDefault(AppRuleMode.BOTH)
                out[pkg] = mode
            }
        }
        out
    }

    suspend fun setOnboardingDone(done: Boolean) {
        context.dataStore.edit { it[onboardingDoneKey] = done }
    }

    suspend fun setSchedulerMode(mode: SchedulerMode) {
        context.dataStore.edit { it[schedulerModeKey] = mode.name }
    }

    suspend fun setDataLimitMb(limitMb: Long) {
        context.dataStore.edit { it[dataLimitMbKey] = limitMb.coerceAtLeast(0L) }
    }

    suspend fun setAppRule(packageName: String, mode: AppRuleMode) {
        val key = stringPreferencesKey("rule_$packageName")
        context.dataStore.edit { prefs ->
            if (mode == AppRuleMode.BOTH) {
                prefs.remove(key)
            } else {
                prefs[key] = mode.name
            }
        }
    }

    fun loadInstalledApps(currentRules: Map<String, AppRuleMode>): List<AppRuleEntry> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { info ->
                info.packageName != selfPkg &&
                    pm.getLaunchIntentForPackage(info.packageName) != null
            }

        return apps.map { info ->
            val label = runCatching { pm.getApplicationLabel(info).toString() }
                .getOrDefault(info.packageName)
            val suggested = isSuggestedExclude(info, label)
            val rule = currentRules[info.packageName] ?: AppRuleMode.BOTH
            AppRuleEntry(
                packageName = info.packageName,
                label = label,
                uid = info.uid,
                rule = rule,
                isSuggestedExclude = suggested
            )
        }.sortedWith(
            compareByDescending<AppRuleEntry> { it.isSuggestedExclude }
                .thenBy { it.label.lowercase() }
        )
    }

    private fun isSuggestedExclude(info: ApplicationInfo, label: String): Boolean {
        if (info.category == ApplicationInfo.CATEGORY_GAME) return true
        val haystack = "${info.packageName} $label".lowercase()
        return suggestExcludeKeywords.any { haystack.contains(it) }
    }
}
