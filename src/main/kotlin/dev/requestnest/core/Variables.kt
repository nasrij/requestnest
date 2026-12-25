package dev.requestnest.core

import java.time.Instant
import java.util.UUID
import kotlin.random.Random

/** Replaces `{{name}}` with values from [scopes]; the first scope that has the name wins. */
class Resolver(private val scopes: List<Map<String, String>>) {
    val unresolved = linkedSetOf<String>()

    fun lookup(name: String): String? = scopes.firstNotNullOfOrNull { it[name] } ?: dynamic(name)

    fun resolve(text: String, depth: Int = 0): String {
        if ("{{" !in text) return text
        return PATTERN.replace(text) { m ->
            val name = m.groupValues[1].trim()
            val value = lookup(name)
            when {
                value == null -> m.value.also { unresolved += name }
                // The limit stops variables that refer to each other.
                depth >= 10 -> value
                else -> resolve(value, depth + 1)
            }
        }
    }

    private fun dynamic(name: String): String? = when (name) {
        "\$guid", "\$randomUUID" -> UUID.randomUUID().toString()
        "\$timestamp" -> Instant.now().epochSecond.toString()
        "\$isoTimestamp" -> Instant.now().toString()
        "\$randomInt" -> Random.nextInt(0, 1001).toString()
        "\$randomBoolean" -> Random.nextBoolean().toString()
        "\$randomEmail" -> "user${Random.nextInt(1_000, 1_000_000)}@example.com"
        else -> null
    }

    companion object {
        private val PATTERN = Regex("\\{\\{([^{}]+)}}")

        fun toMap(vars: List<Variable>): Map<String, String> =
            vars.filter { it.enabled && it.key.isNotBlank() }.associate { it.key.trim() to it.value }
    }
}
