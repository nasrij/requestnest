package dev.requestnest.core

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** A text file that others, such as Git, may change too. It never overwrites a version that was not read first. */
class SyncedFile(val path: Path) {
    private var known: String? = null

    /** The content on disk, or null when there is no file. */
    @Synchronized
    fun read(): String? = disk().also { known = it }

    /** True when the file is no longer what was last read or written here. */
    @Synchronized
    fun changedOutside(): Boolean = disk() != known

    /** Returns false, and writes nothing, when the file was changed by something else. */
    @Synchronized
    fun write(text: String): Boolean {
        if (text == known) return true
        if (changedOutside()) return false
        Files.createDirectories(path.parent)
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.writeString(tmp, text)
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        known = text
        return true
    }

    /** Git on Windows can change line endings; that is not a change of content. */
    private fun disk(): String? = try {
        Files.readString(path).replace("\r\n", "\n")
    } catch (e: NoSuchFileException) {
        null
    }
}
