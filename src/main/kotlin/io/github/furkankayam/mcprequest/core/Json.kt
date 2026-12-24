package io.github.furkankayam.mcprequest.core

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

object Json {
    val compact: Gson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
    private val prettyGson: Gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create()

    fun pretty(element: JsonElement): String = prettyGson.toJson(element)

    fun parse(text: String): JsonElement = try {
        JsonParser.parseString(text)
    } catch (e: JsonParseException) {
        throw IllegalArgumentException("Invalid JSON: ${e.cause?.message ?: e.message}")
    }

    fun parseObject(text: String): JsonObject =
        parse(text) as? JsonObject ?: throw IllegalArgumentException("Expected a JSON object")

    fun parseObjectOrNull(text: String): JsonObject? = runCatching { parseObject(text) }.getOrNull()

    fun obj(vararg pairs: Pair<String, Any?>): JsonObject =
        JsonObject().apply { pairs.forEach { (k, v) -> add(k, of(v)) } }

    fun of(value: Any?): JsonElement = when (value) {
        null -> JsonNull.INSTANCE
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Iterable<*> -> JsonArray().apply { value.forEach { add(of(it)) } }
        else -> throw IllegalArgumentException("Unsupported JSON value: ${value::class}")
    }
}

fun JsonObject.str(name: String): String? = (get(name) as? JsonPrimitive)?.asString
fun JsonObject.obj(name: String): JsonObject? = get(name) as? JsonObject
fun JsonObject.arr(name: String): JsonArray? = get(name) as? JsonArray
fun JsonObject.bool(name: String): Boolean = (get(name) as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean ?: false
fun JsonObject.long(name: String): Long? =
    (get(name) as? JsonPrimitive)?.let { runCatching { it.asLong }.getOrNull() }

fun JsonArray.objects(): List<JsonObject> = filterIsInstance<JsonObject>()
fun JsonArray.strings(): List<String> = mapNotNull { (it as? JsonPrimitive)?.asString }
