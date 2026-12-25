package dev.requestnest.core

import com.google.gson.JsonElement
import com.google.gson.JsonParser

/** Small JSON path subset: `$.a.b[0]['some key'][-1]` and a trailing `.length()`. */
object JsonPath {
    private val TOKEN = Regex("""\.?([A-Za-z_$][\w$-]*)(\(\))?|\[(-?\d+)]|\[(?:'([^']*)'|"([^"]*)")]""")

    fun parse(body: String): JsonElement? = runCatching { JsonParser.parseString(body) }.getOrNull()

    /** Returns null when the path does not exist, and throws [IllegalArgumentException] when it is malformed. */
    fun find(root: JsonElement, path: String): JsonElement? {
        var rest = path.trim().removePrefix("$")
        var cur: JsonElement = root
        while (rest.isNotEmpty()) {
            val m = TOKEN.matchAt(rest, 0) ?: throw IllegalArgumentException("Cannot read JSON path at \"$rest\"")
            rest = rest.substring(m.value.length)
            val name = m.groups[1]?.value ?: m.groups[4]?.value ?: m.groups[5]?.value
            cur = when {
                m.groups[2] != null -> {
                    require(name == "length") { "Unknown function $name()" }
                    val n = when {
                        cur.isJsonArray -> cur.asJsonArray.size()
                        cur.isJsonObject -> cur.asJsonObject.size()
                        cur.isJsonPrimitive -> cur.asString.length
                        else -> return null
                    }
                    com.google.gson.JsonPrimitive(n)
                }
                name != null -> (if (cur.isJsonObject) cur.asJsonObject.get(name) else null) ?: return null
                else -> {
                    if (!cur.isJsonArray) return null
                    val a = cur.asJsonArray
                    val i = m.groups[3]!!.value.toInt().let { if (it < 0) a.size() + it else it }
                    if (i !in 0 until a.size()) return null
                    a[i]
                }
            }
        }
        return cur
    }

    fun text(e: JsonElement): String = if (e.isJsonPrimitive) e.asString else e.toString()
}
