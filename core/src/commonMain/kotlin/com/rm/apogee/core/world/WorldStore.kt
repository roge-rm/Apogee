package com.rm.apogee.core.world

import com.rm.apogee.core.Folder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A persistent world on disk. It writes a temporary file and renames it, so a crash mid-save leaves
 * the previous world intact, and keeps the previous save as one backup. It takes a [Folder] because
 * :core doesn't depend on any platform. Saves to one world mustn't overlap: that's up to the caller.
 */
class WorldStore(private val folder: Folder, private val name: String) {

    companion object {
        private val reader = Json { classDiscriminator = "type"; ignoreUnknownKeys = true }

        /** A save's text, read as a world. Throws if it can't be, [NewerSaveException] for a newer version's. */
        fun decode(text: String): WorldSave {
            val save = try {
                reader.decodeFromString<WorldSave>(text)
            } catch (e: Exception) {
                // A newer version's save may not even parse here, so look for its number alone.
                versionIn(text)?.takeIf { !SaveMigration.canRead(it) }?.let { throw NewerSaveException(it) }
                throw e
            }
            if (!SaveMigration.canRead(save.formatVersion)) throw NewerSaveException(save.formatVersion)
            return save
        }

        private fun versionIn(text: String): Int? = try {
            reader.parseToJsonElement(text).jsonObject["formatVersion"]?.jsonPrimitive?.intOrNull
        } catch (_: Exception) {
            null
        }
    }

    /** What opening a world came to. */
    sealed interface Opened {
        /** Nothing has been saved yet. */
        data object Nothing : Opened

        /** Read, with a [warning] if it's the backup and not the last save. */
        class Loaded(val save: WorldSave, val warning: String?) : Opened

        /** Neither the save nor its backup could be read. Both are kept, under other names. */
        data object SetAside : Opened

        /** From a newer version. Its files are as they were, and mustn't be saved over. */
        class Newer(val formatVersion: Int) : Opened

        /** Can't be read or renamed. Its files are as they were, and mustn't be saved over. */
        data object Stuck : Opened
    }

    private val format = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        classDiscriminator = "type"
        // A stray field from hand editing shouldn't cost the world.
        ignoreUnknownKeys = true
    }

    private val backupName = "$name.bak"

    val exists: Boolean get() = folder.exists(name)

    val path: String get() = folder.path(name)

    /** Bytes on disk, or 0 when there's no save yet. */
    val sizeBytes: Long get() = folder.size(name)

    val lastSavedEpochMillis: Long get() = folder.lastModified(name)

    fun save(world: WorldSave): Result<Unit> = runCatching {
        val text = format.encodeToString(world)
        // Keep one step back before replacing what's there.
        folder.read(name)?.let { previous -> runCatching { folder.write(backupName, previous) } }
        folder.write(name, text)
    }

    fun load(): Result<WorldSave> = runCatching { decode(folder.read(name) ?: error("There's no save")) }

    /**
     * Opens the world, or its backup if the main file can't be read. A file that can't be read is
     * renamed, so the next save doesn't replace it.
     */
    fun open(): Opened {
        val main = look(name)
        if (main is Look.Good) return Opened.Loaded(main.save, null)
        if (main is Look.Newer) return Opened.Newer(main.formatVersion)
        val backup = look(backupName)
        if (backup is Look.Newer) return Opened.Newer(backup.formatVersion)
        if (main is Look.Missing && backup is Look.Missing) return Opened.Nothing
        if (main is Look.Bad && !setAside(name)) return Opened.Stuck
        if (backup is Look.Good) {
            // Back as the main file. If that fails, the backup is still there for next time.
            runCatching { folder.write(name, backup.text) }
            return Opened.Loaded(backup.save, "The main save couldn't be read, so the previous one was loaded instead")
        }
        if (backup is Look.Bad && !setAside(backupName)) return Opened.Stuck
        return Opened.SetAside
    }

    /** Keeps a copy of the save as it is, under another name. False if it couldn't. */
    fun keepCopy(): Boolean = try {
        val text = folder.read(name)
        if (text != null && folder.names().none { it.startsWith("$name.$KEPT") && folder.read(it) == text }) {
            folder.write(freeName("$name.$KEPT"), text)
        }
        true
    } catch (_: Throwable) {
        // A full browser storage throws one that isn't an Exception.
        false
    }

    private sealed interface Look {
        data object Missing : Look
        data object Bad : Look
        class Newer(val formatVersion: Int) : Look
        class Good(val save: WorldSave, val text: String) : Look
    }

    private fun look(file: String): Look = try {
        val text = folder.read(file)
        if (text == null) Look.Missing else Look.Good(decode(text), text)
    } catch (newer: NewerSaveException) {
        Look.Newer(newer.formatVersion)
    } catch (_: Throwable) {
        Look.Bad
    }

    private fun setAside(file: String): Boolean = try {
        folder.rename(file, freeName("$file.$UNREADABLE"))
    } catch (_: Throwable) {
        false
    }

    private fun freeName(base: String): String =
        if (!folder.exists(base)) base else generateSequence(2) { it + 1 }.map { "$base-$it" }.first { !folder.exists(it) }
}

/** A save from a newer version, which this one can't read. */
class NewerSaveException(val formatVersion: Int) :
    Exception("Save is format $formatVersion, this build reads ${WorldSave.FORMAT_VERSION}")

/** Added to a file's name. Neither ends in .json, so [WorldSlots] doesn't list them. */
private const val UNREADABLE = "unreadable"
private const val KEPT = "kept"
