package io.github.furkankayam.mcprequest.core

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.net.URLEncoder
import java.util.Base64

/** Replaces `{{name}}` with its value. Unknown names stay as they are and are collected in [missing]. */
class Variables(private val values: Map<String, String>) {
    val missing = sortedSetOf<String>()

    fun resolve(text: String): String = pattern.replace(text) { match ->
        val name = match.groupValues[1]
        values[name] ?: match.value.also { missing += name }
    }

    /** Works on parsed JSON so that values with quotes cannot break the message. */
    fun resolve(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject().apply { element.entrySet().forEach { (key, value) -> add(key, resolve(value)) } }
        is JsonArray -> JsonArray().apply { element.forEach { add(resolve(it)) } }
        is JsonPrimitive -> if (element.isString) JsonPrimitive(resolve(element.asString)) else element
        else -> element
    }

    companion object {
        private val pattern = Regex("\\{\\{\\s*([\\w.-]+)\\s*\\}\\}")

        /** Whether the text is one variable and nothing else. */
        fun isReference(text: String) = pattern.matches(text)

        /** Changes everything except the variables. */
        fun mapText(text: String, change: (String) -> String): String = buildString {
            var end = 0
            for (match in pattern.findAll(text)) {
                append(change(text.substring(end, match.range.first))).append(match.value)
                end = match.range.last + 1
            }
            append(change(text.substring(end)))
        }
    }
}

enum class AuthType(val label: String) {
    NONE("No Auth"),
    BEARER("Bearer Token"),
    BASIC("Basic Auth"),
    API_KEY("API Key"),
    OAUTH2("OAuth 2.1");

    override fun toString() = label
}

data class AuthConfig(
    val type: AuthType = AuthType.NONE,
    val token: String = "",
    val username: String = "",
    val password: String = "",
    val keyName: String = "",
    val keyValue: String = "",
    val keyInQuery: Boolean = false,
    val clientId: String = "",
    val clientSecret: String = "",
    val scope: String = "",
    val oauth: OAuthTokens? = null,
) {
    fun resolve(variables: Variables) = copy(
        token = variables.resolve(token),
        username = variables.resolve(username),
        password = variables.resolve(password),
        keyName = variables.resolve(keyName),
        keyValue = variables.resolve(keyValue),
        clientId = variables.resolve(clientId),
        clientSecret = variables.resolve(clientSecret),
        scope = variables.resolve(scope),
    )

    fun header(): Pair<String, String>? = when (type) {
        AuthType.NONE -> null
        AuthType.BEARER -> token.trim().takeIf { it.isNotEmpty() }?.let { "Authorization" to "Bearer $it" }
        AuthType.BASIC ->
            "Authorization" to "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray())
        AuthType.API_KEY -> if (keyInQuery || keyName.isBlank()) null else keyName.trim() to keyValue
        AuthType.OAUTH2 -> oauth?.let { "Authorization" to "Bearer ${it.accessToken}" }
    }

    fun applyToUrl(url: String): String {
        if (type != AuthType.API_KEY || !keyInQuery || keyName.isBlank()) return url
        val pair = URLEncoder.encode(keyName.trim(), Charsets.UTF_8) + "=" + URLEncoder.encode(keyValue, Charsets.UTF_8)
        return url + (if ('?' in url) "&" else "?") + pair
    }
}

data class ImportedServer(
    val name: String,
    val url: String?,
    val command: List<String>,
    val environment: Map<String, String>,
    val headers: Map<String, String>,
    val workingDirectory: String?,
)

/** Reads the JSON that MCP servers publish for Claude Desktop, Cursor, VS Code and similar clients. */
object ConfigImport {
    fun parse(text: String): List<ImportedServer> {
        val trimmed = text.trim()
        // READMEs often show just the `"name": { ... }` member without the surrounding braces.
        val root = Json.parseObject(if (trimmed.startsWith("\"")) "{$trimmed}" else trimmed)
        val servers = root.obj("mcpServers") ?: root.obj("servers") ?: root.obj("mcp")?.obj("servers")
        val found = when {
            servers != null -> named(servers)
            isServer(root) -> listOf(server(root.str("name") ?: "Imported server", root))
            else -> named(root)
        }
        require(found.isNotEmpty()) { "No MCP server found. Expected \"mcpServers\", or an object with \"command\" or \"url\"." }
        return found
    }

    private fun isServer(json: JsonObject) =
        json.str("command") != null || json.str("url") != null || json.str("serverUrl") != null

    private fun named(json: JsonObject) = json.entrySet().mapNotNull { (name, value) ->
        (value as? JsonObject)?.takeIf(::isServer)?.let { server(name, it) }
    }

    private fun server(name: String, json: JsonObject) = ImportedServer(
        name = name,
        url = json.str("url") ?: json.str("serverUrl"),
        command = listOfNotNull(json.str("command")) + json.arr("args")?.strings().orEmpty(),
        environment = stringMap(json.obj("env")),
        headers = stringMap(json.obj("headers")),
        workingDirectory = json.str("cwd"),
    )

    private fun stringMap(json: JsonObject?) =
        json?.entrySet().orEmpty().filter { it.value.isJsonPrimitive }.associate { it.key to it.value.asString }
}
