// Version, release channel and change notes, worked out from gradle.properties and CHANGELOG.md.

val released = providers.gradleProperty("pluginVersion").get()
require(Regex("""\d+\.\d+\.\d+(-(alpha|beta|eap)\.\d+)?""").matches(released)) {
    "pluginVersion must look like 1.2.3 or 1.3.0-beta.1, not \"$released\""
}

// Only a release build gets the plain version, so that a local build is never mistaken for one.
val isRelease = providers.gradleProperty("releaseBuild").orNull == "true"
extra["releaseVersion"] = if (isRelease) released else "$released-dev"

// 1.3.0-beta.1 goes to the channel "beta", 1.3.0 to the default channel.
extra["releaseChannel"] = released.substringAfter('-', "default").substringBefore('.')

fun section(title: String): String {
    val lines = file("CHANGELOG.md").readLines()
    val start = lines.indexOfFirst { it.startsWith("## [$title]") }
    if (start < 0) return ""
    return lines.drop(start + 1).takeWhile { !it.startsWith("## ") }.joinToString("\n").trim()
}

/** Covers what the changelog uses: headings, lists, **bold**, `code` and links. */
fun toHtml(markdown: String): String {
    fun inline(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace(Regex("""\*\*(.+?)\*\*"""), "<b>$1</b>")
        .replace(Regex("`(.+?)`"), "<code>$1</code>")
        .replace(Regex("""\[(.+?)]\((https?://[^)\s]+)\)"""), "<a href=\"$2\">$1</a>")
    val out = StringBuilder()
    var inList = false
    fun list(on: Boolean) {
        if (on != inList) out.append(if (on) "<ul>" else "</ul>")
        inList = on
    }
    // A line that starts with spaces continues the one before it.
    for (line in markdown.replace(Regex("\n +"), " ").lines().filter { it.isNotBlank() }) {
        list(line.startsWith("- "))
        out.append(
            when {
                line.startsWith("- ") -> "<li>${inline(line.drop(2))}</li>"
                line.startsWith("#") -> "<h3>${inline(line.trimStart('#').trim())}</h3>"
                else -> "<p>${inline(line)}</p>"
            },
        )
    }
    list(false)
    return out.toString()
}

extra["changeNotes"] = toHtml(section(if (isRelease) released else "Unreleased").ifEmpty { section(released) })
