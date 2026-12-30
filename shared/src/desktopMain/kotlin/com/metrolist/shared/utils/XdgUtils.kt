/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.utils

import java.io.File

/** Folder that keeps this app apart from Metrolist, whose code stores everything under a `metrolist` directory of each home. */
private const val APP_HOME = "altoke"

/** This app's folder in the per-user application data locations of Windows and macOS. */
const val APP_DATA_DIRECTORY = "AlToke"

private const val METROLIST_DIRECTORY = "metrolist"

internal data class AppFolders(
    val data: File,
    val config: File,
    val state: File,
    val cache: File,
) {
    /** Maps an absolute [path] inside these folders onto the same place in [target]; other paths are returned unchanged. */
    fun rebase(
        path: String,
        target: AppFolders,
    ): String {
        if (!File(path).isAbsolute) return path
        val file = runCatching { File(path).toPath() }.getOrNull() ?: return path
        val (from, to) =
            listOf(data to target.data, config to target.config, state to target.state, cache to target.cache)
                .firstOrNull { (folder, _) -> file.startsWith(folder.toPath()) } ?: return path
        return to.toPath().resolve(from.toPath().relativize(file)).toString()
    }
}

object XdgUtils {
    fun getXdgDataHome(): File = portable("data") ?: File(getSystemXdgDataHome(), APP_HOME)

    /** The user's real data home, for desktop integration that must stay visible to the system in portable mode. */
    fun getSystemXdgDataHome(): File = xdgHome("XDG_DATA_HOME", ".local/share")

    fun getXdgCacheHome(): File = portable("cache") ?: File(sharedCacheHome(), APP_HOME)

    fun getXdgStateHome(): File = portable("state") ?: getSystemXdgStateHome()

    /** The user's real state home, for data that must not live on portable media. */
    fun getSystemXdgStateHome(): File = File(sharedStateHome(), APP_HOME)

    fun getXdgConfigHome(): File = portable("config") ?: File(sharedConfigHome(), APP_HOME)

    /** Where other programs, such as Matugen, write files for Metrolist and its forks. */
    fun getExternalXdgConfigHome(): File = portable("config") ?: sharedConfigHome()

    /** Folders that Metrolist and builds from before the separate app identity use. */
    internal fun legacyAppFolders(): AppFolders =
        AppFolders(
            data = File(getSystemXdgDataHome(), METROLIST_DIRECTORY),
            config = File(sharedConfigHome(), METROLIST_DIRECTORY),
            state = File(sharedStateHome(), METROLIST_DIRECTORY),
            cache = File(sharedCacheHome(), METROLIST_DIRECTORY),
        )

    internal fun appFolders(): AppFolders =
        AppFolders(
            data = File(getXdgDataHome(), METROLIST_DIRECTORY),
            config = File(getXdgConfigHome(), METROLIST_DIRECTORY),
            state = File(getXdgStateHome(), METROLIST_DIRECTORY),
            cache = File(getXdgCacheHome(), METROLIST_DIRECTORY),
        )

    private fun sharedConfigHome(): File = xdgHome("XDG_CONFIG_HOME", ".config")

    private fun sharedStateHome(): File = xdgHome("XDG_STATE_HOME", ".local/state")

    private fun sharedCacheHome(): File = xdgHome("XDG_CACHE_HOME", ".cache")

    private fun portable(name: String): File? = PortableMode.directory?.let { File(it, name) }

    private fun xdgHome(
        variable: String,
        fallback: String,
    ): File {
        val env = System.getenv(variable)
        return if (env != null && File(env).isAbsolute) {
            File(env)
        } else {
            File(System.getProperty("user.home"), fallback)
        }
    }
}
