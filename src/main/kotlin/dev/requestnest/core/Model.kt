package dev.requestnest.core

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()

/** A row in the params, headers or form tables. */
data class Field(
    var enabled: Boolean = true,
    var key: String = "",
    var value: String = "",
    var description: String = "",
    /** Multipart only: [value] is a path to a file. */
    var isFile: Boolean = false,
)

data class Variable(
    var id: String = newId(),
    var enabled: Boolean = true,
    var key: String = "",
    var value: String = "",
    /** Secret values are kept in the IDE password store and never written to the workspace file. */
    var secret: Boolean = false,
)

enum class BodyMode(val label: String) {
    NONE("None"), JSON("JSON"), TEXT("Text"), XML("XML"),
    FORM("Form URL-encoded"), MULTIPART("Multipart form"), GRAPHQL("GraphQL"), FILE("File");

    override fun toString() = label
}

data class Body(
    var mode: BodyMode = BodyMode.NONE,
    var text: String = "",
    var form: MutableList<Field> = mutableListOf(),
    var multipart: MutableList<Field> = mutableListOf(),
    var graphqlQuery: String = "",
    var graphqlVariables: String = "",
    var filePath: String = "",
)

enum class AuthType(val label: String) {
    INHERIT("Inherit from parent"), NONE("No auth"), BEARER("Bearer token"), BASIC("Basic auth"), API_KEY("API key");

    override fun toString() = label
}

data class Auth(
    var type: AuthType = AuthType.INHERIT,
    var token: String = "",
    var username: String = "",
    var password: String = "",
    var keyName: String = "",
    var keyValue: String = "",
    var keyInQuery: Boolean = false,
)

enum class Source(val label: String) {
    STATUS("Status code"), TIME("Time (ms)"), HEADER("Header"), JSON("JSON path"), BODY("Body text");

    override fun toString() = label
}

enum class Op(val label: String) {
    EQUALS("equals"), NOT_EQUALS("does not equal"), CONTAINS("contains"), MATCHES("matches regex"),
    LESS("is less than"), GREATER("is greater than"), EXISTS("exists");

    override fun toString() = label
}

data class Check(
    var enabled: Boolean = true,
    var source: Source = Source.STATUS,
    /** Header name or JSON path; unused by the other sources. */
    var path: String = "",
    var op: Op = Op.EQUALS,
    var expected: String = "",
)

/** Copies part of a response into a variable, so that later requests can use it. */
data class Capture(
    var enabled: Boolean = true,
    var source: Source = Source.JSON,
    var path: String = "",
    var variable: String = "",
)

data class RequestSpec(
    var method: String = "GET",
    var url: String = "",
    /** Query rows. Enabled rows mirror the query string in [url]. */
    var params: MutableList<Field> = mutableListOf(),
    /** Values for `:name` path segments. */
    var pathVars: MutableList<Field> = mutableListOf(),
    var headers: MutableList<Field> = mutableListOf(),
    var auth: Auth = Auth(),
    var body: Body = Body(),
    var checks: MutableList<Check> = mutableListOf(),
    var captures: MutableList<Capture> = mutableListOf(),
    var followRedirects: Boolean = true,
    var verifySsl: Boolean = true,
    var timeoutSeconds: Int = 60,
    /** Scripts of an imported Postman request, as JSON. Kept for export, never executed. */
    var postmanEvents: String? = null,
)

enum class NodeKind { FOLDER, REQUEST }

/** A collection is a folder at the top level of the workspace. */
data class Node(
    var id: String = newId(),
    var kind: NodeKind = NodeKind.FOLDER,
    var name: String = "",
    var description: String = "",
    var children: MutableList<Node> = mutableListOf(),
    var request: RequestSpec? = null,
    var auth: Auth = Auth(),
    var variables: MutableList<Variable> = mutableListOf(),
    var postmanEvents: String? = null,
) {
    val isFolder get() = kind == NodeKind.FOLDER

    fun walk(): Sequence<Node> = sequence {
        yield(this@Node)
        for (c in children) yieldAll(c.walk())
    }
}

data class Environment(
    var id: String = newId(),
    var name: String = "",
    var variables: MutableList<Variable> = mutableListOf(),
)

data class HistoryEntry(
    var time: Long = 0,
    var name: String = "",
    var status: Int = 0,
    var millis: Long = 0,
    var request: RequestSpec = RequestSpec(),
)

/** Collections and environments of one project. */
data class ProjectData(
    var version: Int = 1,
    var collections: MutableList<Node> = mutableListOf(),
    var environments: MutableList<Environment> = mutableListOf(),
)

/** What belongs to one person in one project. */
data class LocalData(
    var activeEnvironment: String? = null,
    var history: MutableList<HistoryEntry> = mutableListOf(),
)

/** Global collections and environments. Version 1.0 also kept the history and the active environment here. */
data class Workspace(
    var version: Int = 1,
    var collections: MutableList<Node> = mutableListOf(),
    var environments: MutableList<Environment> = mutableListOf(),
    var activeEnvironment: String? = null,
    var history: MutableList<HistoryEntry> = mutableListOf(),
)

object Json {
    val gson: Gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()

    inline fun <reified T> copy(value: T): T = gson.fromJson(gson.toJson(value), T::class.java)

    /**
     * Re-indents JSON by scanning tokens, so numbers, duplicate keys and escapes stay exactly as the server sent them.
     */
    fun pretty(src: String): String {
        val out = StringBuilder(src.length * 3 / 2)
        var depth = 0
        var i = 0
        fun newline() {
            out.append('\n')
            repeat(depth) { out.append("  ") }
        }
        while (i < src.length) {
            when (val c = src[i]) {
                '"' -> {
                    val start = i++
                    while (i < src.length && src[i] != '"') i += if (src[i] == '\\') 2 else 1
                    i = minOf(i, src.length - 1)
                    out.append(src, start, i + 1)
                }
                '{', '[' -> {
                    var j = i + 1
                    while (j < src.length && src[j].isWhitespace()) j++
                    out.append(c)
                    if (j < src.length && (src[j] == '}' || src[j] == ']')) {
                        out.append(src[j])
                        i = j
                    } else {
                        depth++
                        newline()
                    }
                }
                '}', ']' -> {
                    depth = maxOf(0, depth - 1)
                    newline()
                    out.append(c)
                }
                ',' -> {
                    out.append(c)
                    newline()
                }
                ':' -> out.append(": ")
                ' ', '\t', '\n', '\r' -> {}
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }
}
