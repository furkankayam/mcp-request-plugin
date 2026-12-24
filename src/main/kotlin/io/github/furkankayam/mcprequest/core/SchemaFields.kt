package io.github.furkankayam.mcprequest.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.net.URLEncoder

enum class FieldKind { STRING, INTEGER, NUMBER, BOOLEAN, ENUM, MULTI_ENUM, JSON }

data class FieldOption(val label: String, val value: JsonElement) {
    override fun toString() = label
}

/** One input of a generated form. */
data class SchemaField(
    val name: String,
    val kind: FieldKind,
    val title: String = name,
    val description: String = "",
    val required: Boolean = false,
    val default: JsonElement? = null,
    val options: List<FieldOption> = emptyList(),
    /** Whether `{{name}}` may stand in for a number or JSON until the message is sent. */
    val acceptsVariables: Boolean = false,
) {
    /** Converts typed text to a value; blank text means "leave it out". */
    fun parse(text: String): JsonElement? {
        if (kind == FieldKind.STRING) return if (text.isEmpty()) null else JsonPrimitive(text)
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (acceptsVariables && Variables.isReference(trimmed)) return JsonPrimitive(trimmed)
        return when (kind) {
            FieldKind.INTEGER -> JsonPrimitive(
                trimmed.toBigIntegerOrNull() ?: throw IllegalArgumentException("$name must be an integer"))
            FieldKind.NUMBER -> JsonPrimitive(
                trimmed.toBigDecimalOrNull() ?: throw IllegalArgumentException("$name must be a number"))
            FieldKind.JSON -> try {
                Json.parse(trimmed)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("$name: ${e.message}")
            }
            else -> throw IllegalStateException("$kind is not edited as text")
        }
    }

    fun format(value: JsonElement?): String = when {
        value == null || (value.isJsonNull && kind != FieldKind.JSON) -> ""
        kind != FieldKind.JSON && value is JsonPrimitive -> value.asString
        else -> Json.pretty(value)
    }
}

object SchemaFields {
    fun fromSchema(schema: JsonObject?): List<SchemaField> {
        if (schema == null) return emptyList()
        val required = schema.arr("required")?.strings().orEmpty().toSet()
        return schema.obj("properties")?.entrySet().orEmpty().map { (name, value) ->
            field(name, value as? JsonObject ?: JsonObject(), schema, name in required)
        }
    }

    fun fromPrompt(prompt: JsonObject): List<SchemaField> = prompt.arr("arguments")?.objects().orEmpty().mapNotNull {
        val name = it.str("name") ?: return@mapNotNull null
        SchemaField(name, FieldKind.STRING, it.str("title") ?: name, it.str("description").orEmpty(), it.bool("required"))
    }

    fun fromTemplate(template: String): List<SchemaField> =
        UriTemplate.variables(template).map { SchemaField(it, FieldKind.STRING, required = true) }

    /**
     * A variable is text, but `{{days}}` in a number field has to arrive as a number. [written] are the arguments as
     * the user wrote them, [resolved] the same with the variables filled in.
     */
    fun restoreTypes(fields: List<SchemaField>, written: JsonObject, resolved: JsonObject) {
        fields.filter { it.acceptsVariables && it.kind in setOf(FieldKind.INTEGER, FieldKind.NUMBER, FieldKind.JSON) }.forEach { field ->
            val reference = (written.get(field.name) as? JsonPrimitive)?.takeIf { it.isString && Variables.isReference(it.asString) }
            if (reference != null) resolved.add(field.name, field.parse(resolved.get(field.name).asString))
        }
    }

    fun defaults(fields: List<SchemaField>): JsonObject =
        JsonObject().apply { fields.forEach { field -> field.default?.let { add(field.name, it) } } }

    private fun field(name: String, declared: JsonObject, root: JsonObject, required: Boolean): SchemaField {
        val schema = simplify(declared, root)
        val options = options(schema)
        val itemOptions = schema.obj("items")?.let { options(simplify(it, root)) }.orEmpty()
        val kind = if (options.isNotEmpty()) FieldKind.ENUM else when (schema.str("type")) {
            "string" -> FieldKind.STRING
            "integer" -> FieldKind.INTEGER
            "number" -> FieldKind.NUMBER
            "boolean" -> FieldKind.BOOLEAN
            "array" -> if (itemOptions.isNotEmpty()) FieldKind.MULTI_ENUM else FieldKind.JSON
            else -> FieldKind.JSON
        }
        return SchemaField(
            name = name,
            kind = kind,
            title = declared.str("title") ?: schema.str("title") ?: name,
            description = declared.str("description") ?: schema.str("description").orEmpty(),
            required = required,
            default = (declared.get("default") ?: schema.get("default"))?.takeUnless { it.isJsonNull },
            options = if (kind == FieldKind.MULTI_ENUM) itemOptions else options,
        )
    }

    /** Follows local references and unwraps "X or null", which is how many frameworks write optional values. */
    private fun simplify(start: JsonObject, root: JsonObject): JsonObject {
        var schema = start
        // Bounded, because references may be circular.
        for (step in 1..10) {
            val ref = schema.str("\$ref")
            val variants = (schema.arr("anyOf") ?: schema.arr("oneOf"))?.objects()?.filter { it.str("type") != "null" }
            schema = when {
                ref != null -> resolve(ref, root) ?: return schema
                variants?.size == 1 && !schema.has("type") -> variants.single()
                else -> break
            }
        }
        val types = schema.arr("type")?.strings()?.filter { it != "null" }
        return if (types?.size == 1) schema.deepCopy().apply { addProperty("type", types.single()) } else schema
    }

    private fun resolve(ref: String, root: JsonObject): JsonObject? {
        if (!ref.startsWith("#/")) return null
        var current: JsonObject? = root
        for (step in ref.removePrefix("#/").split('/')) {
            current = current?.obj(step.replace("~1", "/").replace("~0", "~"))
        }
        return current
    }

    private fun options(schema: JsonObject): List<FieldOption> {
        val values = schema.arr("enum")
        if (values != null) {
            val names = schema.arr("enumNames")?.strings().orEmpty()
            return values.filterNot { it.isJsonNull }.mapIndexed { i, value ->
                FieldOption(names.getOrNull(i) ?: (value as? JsonPrimitive)?.asString ?: value.toString(), value)
            }
        }
        val constants = (schema.arr("oneOf") ?: schema.arr("anyOf"))?.objects().orEmpty()
        if (constants.isEmpty() || constants.any { !it.has("const") }) return emptyList()
        return constants.map { FieldOption(it.str("title") ?: it.str("const") ?: it.get("const").toString(), it.get("const")) }
    }
}

/** RFC 6570 expansion for string values. */
object UriTemplate {
    private const val RESERVED = ":/?#[]@!$&'()*+,;=%"
    private val expression = Regex("\\{([+#./;?&]?)([^{}]+)\\}")

    fun variables(template: String): List<String> =
        expression.findAll(template).flatMap { names(it.groupValues[2]) }.distinct().toList()

    private fun names(list: String) = list.split(',').map { it.trim().removeSuffix("*").substringBefore(':') }

    fun expand(template: String, values: Map<String, String>): String = expression.replace(template) { match ->
        val operator = match.groupValues[1]
        val (prefix, separator) = when (operator) {
            "#" -> "#" to ","
            "." -> "." to "."
            "/" -> "/" to "/"
            ";" -> ";" to ";"
            "?" -> "?" to "&"
            "&" -> "&" to "&"
            else -> "" to ","
        }
        val named = operator in setOf(";", "?", "&")
        val parts = names(match.groupValues[2]).mapNotNull { name ->
            val value = values[name] ?: return@mapNotNull null
            val encoded = if (operator == "+" || operator == "#") encodeReserved(value) else encode(value)
            if (named) "$name=$encoded" else encoded
        }
        if (parts.isEmpty()) "" else prefix + parts.joinToString(separator)
    }

    /** Variables are filled in later, so their braces have to survive. */
    private fun encode(value: String): String = Variables.mapText(value) { encodeText(it) }

    private fun encodeText(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    private fun encodeReserved(value: String): String = Variables.mapText(value) { encodeReservedText(it) }

    private fun encodeReservedText(value: String): String = buildString {
        value.codePoints().forEach { point ->
            val text = String(Character.toChars(point))
            append(if (text in RESERVED) text else encodeText(text))
        }
    }
}
