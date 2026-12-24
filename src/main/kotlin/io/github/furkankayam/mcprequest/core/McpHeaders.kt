package io.github.furkankayam.mcprequest.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.util.Base64

/** Headers that the stateless protocol mirrors from the request body. */
object McpHeaders {
    data class ParamHeader(val name: String, val path: List<String>)

    private const val ANNOTATION = "x-mcp-header"
    private val token = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val headerTypes = setOf("string", "integer", "boolean")

    fun forRequest(message: JsonObject, version: String, tool: JsonObject?): Map<String, String> {
        val method = message.str("method").orEmpty()
        val params = message.obj("params")
        val headers = linkedMapOf("MCP-Protocol-Version" to version, "Mcp-Method" to encode(method))
        when (method) {
            "tools/call", "prompts/get" -> params?.str("name")
            "resources/read" -> params?.str("uri")
            else -> null
        }?.let { headers["Mcp-Name"] = encode(it) }
        val arguments = params?.obj("arguments")
        if (method == "tools/call" && tool != null && arguments != null) {
            for (header in paramHeaders(tool)) {
                valueAt(arguments, header.path)?.let { headers["Mcp-Param-${header.name}"] = encode(asText(it)) }
            }
        }
        return headers
    }

    /** @throws IllegalArgumentException when an annotation breaks the rules, which makes the tool unusable. */
    fun paramHeaders(tool: JsonObject): List<ParamHeader> {
        val schema = tool.obj("inputSchema") ?: return emptyList()
        val found = mutableListOf<ParamHeader>()
        collect(schema, emptyList(), found)
        require(countAnnotations(schema) == found.size) { "x-mcp-header is used on a property that is not statically reachable" }
        require(found.map { it.name.lowercase() }.toSet().size == found.size) { "x-mcp-header names are not unique" }
        return found
    }

    private fun collect(schema: JsonObject, path: List<String>, found: MutableList<ParamHeader>) {
        for ((name, value) in schema.obj("properties")?.entrySet().orEmpty()) {
            val property = value as? JsonObject ?: continue
            val annotation = property.get(ANNOTATION) as? JsonPrimitive
            if (annotation != null) {
                require(annotation.isString && token.matches(annotation.asString)) { "invalid x-mcp-header on \"$name\"" }
                require(property.str("type") in headerTypes) { "x-mcp-header on \"$name\" needs a string, integer or boolean type" }
                found += ParamHeader(annotation.asString, path + name)
            }
            collect(property, path + name, found)
        }
    }

    private fun countAnnotations(element: JsonElement): Int = when {
        element is JsonObject -> element.entrySet().sumOf { (key, value) ->
            if (key == ANNOTATION && value is JsonPrimitive) 1 else countAnnotations(value)
        }
        element.isJsonArray -> element.asJsonArray.sumOf { countAnnotations(it) }
        else -> 0
    }

    private fun valueAt(arguments: JsonObject, path: List<String>): JsonPrimitive? {
        var current: JsonElement? = arguments
        for (step in path) current = (current as? JsonObject)?.get(step)
        return current as? JsonPrimitive
    }

    private fun asText(value: JsonPrimitive): String =
        if (value.isNumber) runCatching { value.asBigDecimal.toBigIntegerExact().toString() }.getOrDefault(value.asString)
        else value.asString

    fun encode(value: String): String {
        val plain = value.all { it in ' '..'~' || it == '\t' } &&
            value == value.trim() &&
            !(value.startsWith("=?base64?") && value.endsWith("?="))
        return if (plain) value
        else "=?base64?" + Base64.getEncoder().encodeToString(value.toByteArray()) + "?="
    }
}
