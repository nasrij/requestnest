package dev.requestnest.core

import java.nio.file.Files
import java.nio.file.Path

/** Up to version 1.1 the plugin was called Dispatch and used other folder names. */
object LegacyData {
    const val NAME = "Dispatch"
    private val FILES = listOf(".gitignore", "collections.json", "local.json", "workspace.json")

    /** Copies the old files once, when the new folder does not exist yet. The old folder stays as it is. */
    fun copy(old: Path, new: Path) {
        if (Files.exists(new) || !Files.isDirectory(old)) return
        val found = FILES.filter { Files.isRegularFile(old.resolve(it)) }
        if (found.isEmpty()) return
        // Goes through a temporary folder, so that an interrupted copy is not mistaken for a finished one.
        val tmp = Files.createDirectories(new.resolveSibling("${new.fileName}.tmp"))
        for (name in found) {
            val text = Files.readString(old.resolve(name))
            Files.writeString(tmp.resolve(name), if (name == ".gitignore") text.replace(NAME, "RequestNest") else text)
        }
        Files.move(tmp, new)
    }
}
