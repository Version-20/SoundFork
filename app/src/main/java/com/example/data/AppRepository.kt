package com.example.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Queries real installed launchable applications across personal and work profiles,
 * identifies media apps using intent resolution, and resolves exact kernel UIDs for
 * `AudioPolicy.setUidDeviceAffinity`.
 */
class AppRepository(private val context: Context) {

    private val packageManager = context.packageManager

    // Fallback hints for popular streaming/social media apps that may not register MediaBrowserService
    private val knownMediaHints = setOf(
        "spotify", "music", "youtube", "ytmusic", "tidal", "deezer", "soundcloud",
        "apple.android.music", "pandora", "podcast", "audible", "tiktok", "musically",
        "instagram", "netflix", "twitch", "plex", "vlc", "mxtech", "poweramp", "foobar",
    )

    suspend fun loadInstalledApps(
        recentTimestamps: Map<String, Long>,
    ): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val mediaPackages = queryMediaCapablePackages()
        val results = LinkedHashMap<String, InstalledAppInfo>()

        // 1. Query launchable apps across all profiles (personal + work profile) via LauncherApps
        try {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            val profiles = userManager?.userProfiles.orEmpty()

            if (launcherApps != null && profiles.isNotEmpty()) {
                for (profile in profiles) {
                    val userId = profile.hashCode()
                    val activities = try {
                        launcherApps.getActivityList(null, profile)
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    for (info in activities) {
                        val pkg = info.applicationInfo.packageName
                        if (pkg == context.packageName) continue
                        val uid = info.applicationInfo.uid
                        val key = "$userId:$pkg"
                        if (results.containsKey(key)) continue
                        val isCategoryMedia = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            info.applicationInfo.category == ApplicationInfo.CATEGORY_AUDIO ||
                                info.applicationInfo.category == ApplicationInfo.CATEGORY_VIDEO
                        } else {
                            false
                        }
                        val isMedia = isCategoryMedia ||
                            mediaPackages.contains(pkg) ||
                            knownMediaHints.any { pkg.contains(it, ignoreCase = true) }

                        val icon = try {
                            info.getIcon(0)
                        } catch (_: Throwable) {
                            null
                        }

                        results[key] = InstalledAppInfo(
                            packageName = pkg,
                            label = info.label?.toString()?.ifBlank { pkg } ?: pkg,
                            uid = uid,
                            userId = uid / 100_000,
                            isMediaApp = isMedia,
                            lastUsedTimestampMs = recentTimestamps[pkg] ?: 0L,
                            icon = icon,
                        )
                    }
                }
            }
        } catch (_: Throwable) {
        }

        // 2. Supplement with direct PackageManager launcher query if LauncherApps returned nothing
        if (results.isEmpty()) {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    mainIntent,
                    PackageManager.ResolveInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(mainIntent, 0)
            }
            for (ri in resolved) {
                val appInfo = ri.activityInfo?.applicationInfo ?: continue
                val pkg = appInfo.packageName
                if (pkg == context.packageName) continue
                val key = "0:$pkg"
                if (results.containsKey(key)) continue
                val isCategoryMedia = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appInfo.category == ApplicationInfo.CATEGORY_AUDIO ||
                        appInfo.category == ApplicationInfo.CATEGORY_VIDEO
                } else {
                    false
                }
                val isMedia = isCategoryMedia ||
                    mediaPackages.contains(pkg) ||
                    knownMediaHints.any { pkg.contains(it, ignoreCase = true) }
                val label = try {
                    ri.loadLabel(packageManager).toString().ifBlank { pkg }
                } catch (_: Throwable) {
                    pkg
                }
                val icon = try {
                    ri.loadIcon(packageManager)
                } catch (_: Throwable) {
                    null
                }
                results[key] = InstalledAppInfo(
                    packageName = pkg,
                    label = label,
                    uid = appInfo.uid,
                    userId = appInfo.uid / 100_000,
                    isMediaApp = isMedia,
                    lastUsedTimestampMs = recentTimestamps[pkg] ?: 0L,
                    icon = icon,
                )
            }
        }

        results.values.sortedWith(
            compareByDescending<InstalledAppInfo> { it.isMediaApp }
                .thenBy { it.label.lowercase() },
        )
    }

    /**
     * Resolves package names to their exact Android UIDs (supporting multi-user/work profile).
     */
    suspend fun resolveUidsForPackages(packages: Set<String>): Map<String, Int> =
        withContext(Dispatchers.IO) {
            buildMap {
                packages.forEach { pkg ->
                    val uid = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            packageManager.getApplicationInfo(
                                pkg,
                                PackageManager.ApplicationInfoFlags.of(0L),
                            ).uid
                        } else {
                            @Suppress("DEPRECATION")
                            packageManager.getApplicationInfo(pkg, 0).uid
                        }
                    } catch (_: Throwable) {
                        null
                    }
                    if (uid != null && uid > 0) {
                        put(pkg, uid)
                    }
                }
            }
        }

    /**
     * Collects installed user/app UIDs (>= 10000) not belonging to [excludedPackages]
     * so Speaker-Mix fallback has complete coverage including work profile apps.
     */
    suspend fun resolveOtherAppUids(excludedPackages: Set<String>): IntArray =
        withContext(Dispatchers.IO) {
            val excludedUids = resolveUidsForPackages(excludedPackages).values.toMutableSet()
            excludedUids += android.os.Process.myUid()
            val uids = LinkedHashSet<Int>()
            runCatching {
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    PackageManager.ApplicationInfoFlags.of(0L)
                } else {
                    null
                }
                val apps = if (flags != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getInstalledApplications(flags)
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getInstalledApplications(0)
                }
                for (ai in apps) {
                    val pkg = ai.packageName.orEmpty()
                    if (pkg in excludedPackages ||
                        pkg == "com.android.bluetooth" ||
                        pkg == "com.android.systemui" ||
                        pkg == "com.android.phone" ||
                        pkg == "com.android.server.telecom"
                    ) {
                        continue
                    }
                    if (ai.uid >= 10000 && ai.uid !in excludedUids) {
                        uids += ai.uid
                    }
                }
            }
            uids.toIntArray()
        }

    private fun queryMediaCapablePackages(): Set<String> {
        val packages = mutableSetOf<String>()
        val queries = listOf(
            Intent("android.media.browse.MediaBrowserService"),
            Intent("android.media.action.MEDIA_PLAY_FROM_SEARCH"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/audio"), "audio/*"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/video"), "video/*"),
        )
        for (intent in queries) {
            try {
                val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.queryIntentServices(intent, 0)
                }
                services.mapNotNullTo(packages) { it.serviceInfo?.packageName }

                val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.queryIntentActivities(intent, 0)
                }
                activities.mapNotNullTo(packages) { it.activityInfo?.packageName }
            } catch (_: Throwable) {
            }
        }
        return packages
    }
}
