package com.metrolist.shared.storage

import androidx.sqlite.execSQL
import com.metrolist.shared.db.JdbcSQLiteDriver
import com.metrolist.shared.utils.AppFolders
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LegacyMetrolistImportTest {
    private val root = Files.createTempDirectory("legacy-import").toFile()
    private val legacy = folders("old")
    private val target = folders("new")

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun copiesTheLibraryWithUncheckpointedChangesAndLeavesTheOriginalAlone() {
        // An open connection keeps the change in the write-ahead log, as a crashed app would.
        createDatabase(version = 74, personalTables = true).use { connection ->
            connection.execSQL("INSERT INTO personal_album_playlist VALUES ('kept')")
            File(legacy.config, "settings.properties").writeText("volume=1")
            File(legacy.state, "secrets.properties").writeText("secret")
            File(legacy.data, "downloads").mkdirs()
            File(legacy.data, "downloads/song.opus").writeText("audio")
            val before = snapshot()

            assertEquals(LegacyMetrolistImport.Result.IMPORTED, importLegacyMetrolist(legacy, target))

            assertEquals(before.keys, snapshot().keys)
            before.forEach { (path, bytes) -> assertContentEquals(bytes, File(path).readBytes(), path) }
        }
        assertEquals("volume=1", File(target.config, "settings.properties").readText())
        assertEquals("secret", File(target.state, "secrets.properties").readText())
        assertEquals("audio", File(legacy.rebase(File(legacy.data, "downloads/song.opus").path, target)).readText())
        JdbcSQLiteDriver().open(File(target.data, "metrolist.db").path).use { connection ->
            connection.prepare("SELECT id FROM personal_album_playlist").use {
                assertTrue(it.step())
                assertEquals("kept", it.getText(0))
            }
        }

        File(target.config, "settings.properties").writeText("volume=2")
        assertEquals(LegacyMetrolistImport.Result.NOTHING_TO_IMPORT, importLegacyMetrolist(legacy, target))
        assertEquals("volume=2", File(target.config, "settings.properties").readText())
    }

    @Test
    fun skipsAnOfficialDatabaseWhoseVersionMeansAnotherSchema() {
        createDatabase(version = 73, personalTables = false).close()

        assertEquals(LegacyMetrolistImport.Result.NOTHING_TO_IMPORT, importLegacyMetrolist(legacy, target))
        assertFalse(File(target.data, "metrolist.db").exists())
    }

    @Test
    fun waitsForARunningMetrolist() {
        createDatabase(version = 74, personalTables = true).close()
        FileChannel
            .open(File(legacy.state, "metrolist.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            .use { channel ->
                val _ = channel.lock()
                assertEquals(LegacyMetrolistImport.Result.METROLIST_RUNNING, importLegacyMetrolist(legacy, target))
            }
        assertFalse(target.data.exists())

        assertEquals(LegacyMetrolistImport.Result.IMPORTED, importLegacyMetrolist(legacy, target))
    }

    private fun folders(name: String) =
        AppFolders(File(root, "$name/data"), File(root, "$name/config"), File(root, "$name/state"), File(root, "$name/cache"))

    private fun createDatabase(
        version: Int,
        personalTables: Boolean,
    ) = listOf(legacy.data, legacy.config, legacy.state).forEach { it.mkdirs() }.let {
        JdbcSQLiteDriver().open(File(legacy.data, "metrolist.db").path).also { connection ->
            connection.prepare("PRAGMA journal_mode = WAL").use { it.step() }
            connection.execSQL("PRAGMA user_version = $version")
            if (personalTables) connection.execSQL("CREATE TABLE personal_album_playlist (id TEXT)")
        }
    }

    // SQLite updates the shared-memory index on its own, so it is not part of the user's data.
    private fun snapshot() =
        legacy.data.parentFile
            .walkTopDown()
            .filter { it.isFile && !it.name.endsWith("-shm") }
            .associate { it.path to it.readBytes() }
}
