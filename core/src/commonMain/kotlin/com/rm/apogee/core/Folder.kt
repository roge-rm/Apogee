package com.rm.apogee.core

/**
 * A place for text files: a directory on the JVM, browser storage on the web. The stores (craft,
 * assemblies, worlds) only need this.
 */
interface Folder {
    /** The names of the files in it. */
    fun names(): List<String>

    /** A file's text, or null if there's no such file. */
    fun read(name: String): String?

    /**
     * Writes a file safely: the old text stays until the new is complete, so a crash can't leave it
     * cut off.
     */
    fun write(name: String, text: String)

    fun delete(name: String): Boolean

    /**
     * Gives a file another name, one that isn't taken. False if it couldn't, with the file still
     * there under its old name.
     */
    fun rename(name: String, to: String): Boolean {
        // Throwable, since a full browser storage throws one that isn't an Exception.
        val text = try { read(name) } catch (_: Throwable) { null } ?: return false
        try { write(to, text) } catch (_: Throwable) { return false }
        return delete(name)
    }

    fun exists(name: String): Boolean

    /** When the file was last written, in ms since 1970, or 0 if it doesn't exist. */
    fun lastModified(name: String): Long

    /** Its size in bytes, or 0 if it doesn't exist. */
    fun size(name: String): Long

    /** Where the file is, to show someone. */
    fun path(name: String): String
}
