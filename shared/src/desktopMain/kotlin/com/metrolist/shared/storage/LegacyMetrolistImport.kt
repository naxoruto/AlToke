package com.metrolist.shared.storage

import androidx.sqlite.SQLiteConnection
import com.metrolist.shared.backup.checkpointBackupDatabase
import com.metrolist.shared.db.JdbcSQLiteDriver
import com.metrolist.shared.utils.AppFolders
import com.metrolist.shared.utils.PortableMode
import com.metrolist.shared.utils.XdgUtils
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileVisitOption
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Copies the library that builds from before the separate app identity kept in Metrolist's folders.
 * The original files stay in place, so an installed Metrolist keeps its own data.
 */
object LegacyMetrolistImport {
    enum class Result { NOTHING_TO_IMPORT, IMPORTED, METROLIST_RUNNING }

    fun run(): Result =
        if (PortableMode.directory != null) {
            Result.NOTHING_TO_IMPORT
        } else {
            importLegacyMetrolist(XdgUtils.legacyAppFolders(), XdgUtils.appFolders())
        }
}

internal fun importLegacyMetrolist(
    legacy: AppFolders,
    target: AppFolders,
): LegacyMetrolistImport.Result {
    val source = File(legacy.data, DATABASE_NAME)
    val destination = File(target.data, DATABASE_NAME)
    if (!source.isFile || destination.exists()) return LegacyMetrolistImport.Result.NOTHING_TO_IMPORT

    val lockFile = File(legacy.state, "metrolist.lock")
    if (!lockFile.isFile) return copyLibrary(legacy, target, source, destination)
    // Metrolist holds this lock while it runs; keeping it stops the files from changing during the copy.
    return FileChannel.open(lockFile.toPath(), StandardOpenOption.WRITE).use { channel ->
        val lock =
            try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } ?: return LegacyMetrolistImport.Result.METROLIST_RUNNING
        lock.use { copyLibrary(legacy, target, source, destination) }
    }
}

private fun copyLibrary(
    legacy: AppFolders,
    target: AppFolders,
    source: File,
    destination: File,
): LegacyMetrolistImport.Result {
    val staging = File(target.data, "legacy-import")
    staging.deleteRecursively()
    check(staging.mkdirs()) { "Cannot create $staging" }
    try {
        val database = File(staging, DATABASE_NAME)
        // A log left by a crash holds transactions that are not in the main file yet.
        for (suffix in listOf("", "-wal", "-journal")) {
            val file = File(source.path + suffix)
            if (file.isFile) Files.copy(file.toPath(), File(database.path + suffix).toPath())
        }
        val compatible =
            JdbcSQLiteDriver().open(database.absolutePath).use { connection ->
                connection.hasCompatibleSchema().also { if (it) checkpointBackupDatabase(connection) }
            }
        if (!compatible) return LegacyMetrolistImport.Result.NOTHING_TO_IMPORT

        copyFolder(legacy.cache, target.cache)
        copyFolder(legacy.config, target.config)
        copyFolder(legacy.state, target.state)
        copyFolder(legacy.data, target.data)
        // The database goes last: its presence marks the import as finished, so an interrupted copy starts over.
        Files.move(database.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return LegacyMetrolistImport.Result.IMPORTED
    } finally {
        staging.deleteRecursively()
    }
}

/** From version 70 on, Metrolist and this app number different schemas alike; only this app's have the personal library tables. */
private fun SQLiteConnection.hasCompatibleSchema(): Boolean {
    val version = prepare("PRAGMA user_version").use { if (it.step()) it.getLong(0) else 0 }
    return version < FIRST_DIVERGENT_VERSION ||
        prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'personal_album_playlist'").use { it.step() }
}

private fun copyFolder(
    source: File,
    target: File,
) {
    if (!source.isDirectory) return
    val root = source.toPath()
    Files.walk(root, FileVisitOption.FOLLOW_LINKS).use { paths ->
        for (path in paths) {
            val relative = root.relativize(path)
            val name = relative.getName(0).toString()
            if (name.startsWith(DATABASE_NAME) || name.startsWith("metrolist.lock") || name.startsWith("metrolist.restore-") ||
                name in regeneratedDirectories
            ) {
                continue
            }
            val copy = target.toPath().resolve(relative)
            if (Files.isDirectory(path)) {
                Files.createDirectories(copy)
            } else {
                Files.copy(path, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            }
        }
    }
}

private const val DATABASE_NAME = "metrolist.db"
private const val FIRST_DIVERGENT_VERSION = 70
private val regeneratedDirectories = setOf("image_cache", "logs")
