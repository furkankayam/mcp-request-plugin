package io.github.furkankayam.mcprequest

import io.github.furkankayam.mcprequest.core.SchemaField
import com.google.gson.JsonObject
import io.github.furkankayam.mcprequest.core.AuthConfig
import io.github.furkankayam.mcprequest.core.AuthType
import io.github.furkankayam.mcprequest.core.ConfigImport
import io.github.furkankayam.mcprequest.core.FieldKind
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.McpHeaders
import io.github.furkankayam.mcprequest.core.OAuthClient
import io.github.furkankayam.mcprequest.core.SchemaFields
import io.github.furkankayam.mcprequest.core.SseReader
import io.github.furkankayam.mcprequest.core.UriTemplate
import io.github.furkankayam.mcprequest.core.Variables
import io.github.furkankayam.mcprequest.core.str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InputTest {
    @Test
    fun `schema properties become fields`() {
        val fields = SchemaFields.fromSchema(Json.parseObject("""
            {"type":"object","required":["name"],"${'$'}defs":{"Color":{"type":"string","enum":["red","blue"]}},"properties":{
              "name":{"type":"string","title":"Name"},
              "age":{"anyOf":[{"type":"integer"},{"type":"null"}],"default":null},
              "ratio":{"type":["number","null"],"default":0.5},
              "on":{"type":"boolean"},
              "color":{"${'$'}ref":"#/${'$'}defs/Color"},
              "size":{"oneOf":[{"const":"s","title":"Small"},{"const":"l","title":"Large"}]},
              "tags":{"type":"array","items":{"type":"string","enum":["a","b"]}},
              "extra":{"type":"object"},
              "loop":{"${'$'}ref":"#/properties/loop"}}}""")).associateBy { it.name }
        assertEquals(
            listOf(FieldKind.STRING, FieldKind.INTEGER, FieldKind.NUMBER, FieldKind.BOOLEAN, FieldKind.ENUM,
                FieldKind.ENUM, FieldKind.MULTI_ENUM, FieldKind.JSON, FieldKind.JSON),
            fields.values.map { it.kind })
        assertTrue(fields["name"]!!.required)
        assertNull(fields["age"]!!.default)
        assertEquals(listOf("Small", "Large"), fields["size"]!!.options.map { it.label })
        assertEquals("""{"ratio":0.5}""", SchemaFields.defaults(fields.values.toList()).toString())
        assertNull(fields["age"]!!.parse(" "))
        assertEquals("123456789012345678901", fields["age"]!!.parse("123456789012345678901").toString())
        assertThrows(IllegalArgumentException::class.java) { fields["age"]!!.parse("1.5") }
        assertThrows(IllegalArgumentException::class.java) { fields["extra"]!!.parse("{") }
    }

    @Test
    fun `uri templates expand`() {
        assertEquals(listOf("path", "q", "page"), UriTemplate.variables("x://{+path}/list{?q,page}"))
        assertEquals("x://a/b%20c/list?q=1%262",
            UriTemplate.expand("x://{+path}/list{?q,page}", mapOf("path" to "a/b c", "q" to "1&2")))
        assertEquals("x://%C5%9F%2F", UriTemplate.expand("x://{v}", mapOf("v" to "ş/")))
    }

    @Test
    fun `variables resolve inside json without breaking it`() {
        val variables = Variables(mapOf("token" to "a\"b"))
        val resolved = variables.resolve(Json.parseObject("""{"x":["{{token}}", "{{ missing }}"],"n":1}"""))
        assertEquals("""{"x":["a\"b","{{ missing }}"],"n":1}""", resolved.toString())
        assertEquals(setOf("missing"), variables.missing)
    }

    @Test
    fun `variables work in number fields and templates`() {
        val days = SchemaField("days", FieldKind.INTEGER, acceptsVariables = true)
        val note = SchemaField("note", FieldKind.STRING, acceptsVariables = true)
        val written = Json.obj("days" to days.parse(" {{days}} "), "note" to "{{days}}")
        val resolved = Variables(mapOf("days" to "3")).resolve(written) as JsonObject
        SchemaFields.restoreTypes(listOf(days, note), written, resolved)
        assertEquals("""{"days":3,"note":"3"}""", resolved.toString())
        val wrong = Variables(mapOf("days" to "many")).resolve(written) as JsonObject
        assertThrows(IllegalArgumentException::class.java) { SchemaFields.restoreTypes(listOf(days), written, wrong) }
        assertThrows(IllegalArgumentException::class.java) { SchemaField("days", FieldKind.INTEGER).parse("{{days}}") }
        assertEquals("x://a%20{{city}}%2F", UriTemplate.expand("x://{v}", mapOf("v" to "a {{city}}/")))
    }

    @Test
    fun `server configurations import`() {
        val claude = ConfigImport.parse("""{"mcpServers":{"files":{"command":"npx","args":["-y","pkg","C:\\My Docs"],"env":{"K":"V"}}}}""").single()
        assertEquals(listOf("npx", "-y", "pkg", "C:\\My Docs"), claude.command)
        assertEquals(mapOf("K" to "V"), claude.environment)
        val code = ConfigImport.parse("""{"servers":{"a":{"type":"http","url":"https://x/mcp","headers":{"H":"1"}},"b":{"command":"c"}}}""")
        assertEquals(listOf("a", "b"), code.map { it.name })
        assertEquals("https://x/mcp", code[0].url)
        assertEquals("solo", ConfigImport.parse(""""solo": {"url": "https://x"}""").single().name)
        assertThrows(IllegalArgumentException::class.java) { ConfigImport.parse("""{"foo":1}""") }
        assertThrows(IllegalArgumentException::class.java) { ConfigImport.parse("nonsense {") }
    }

    @Test
    fun `header values are encoded as the specification shows`() {
        assertEquals("us-west1", McpHeaders.encode("us-west1"))
        assertEquals("=?base64?SGVsbG8sIOS4lueVjA==?=", McpHeaders.encode("Hello, 世界"))
        assertEquals("=?base64?IHBhZGRlZCA=?=", McpHeaders.encode(" padded "))
        assertEquals("=?base64?bGluZTEKbGluZTI=?=", McpHeaders.encode("line1\nline2"))
        assertEquals("=?base64?PT9iYXNlNjQ/bGl0ZXJhbD89?=", McpHeaders.encode("=?base64?literal?="))
    }

    @Test
    fun `annotations below arrays make a tool invalid`() {
        val tool = Json.parseObject("""{"inputSchema":{"properties":{"l":{"type":"array","items":{"properties":{"a":{"type":"string","x-mcp-header":"A"}}}}}}}""")
        assertThrows(IllegalArgumentException::class.java) { McpHeaders.paramHeaders(tool) }
        val nested = Json.parseObject("""{"inputSchema":{"properties":{"o":{"type":"object","properties":{"n":{"type":"integer","x-mcp-header":"N"}}}}}}""")
        val message = Json.parseObject("""{"method":"tools/call","params":{"name":"t","arguments":{"o":{"n":42.0}}}}""")
        assertEquals("42", McpHeaders.forRequest(message, "v", nested)["Mcp-Param-N"])
    }

    @Test
    fun `sse events are assembled`() {
        val reader = SseReader(": hi\n\nid: 7\nretry: 50\ndata: a\ndata: b\r\n\r\ndata:c\n\ndata: incomplete".byteInputStream())
        assertEquals("a\nb", reader.next())
        assertEquals("7", reader.lastEventId)
        assertEquals(50L, reader.retryMs)
        assertEquals("c", reader.next())
        assertNull(reader.next())
    }

    @Test
    fun `authorization is applied`() {
        assertEquals("Authorization" to "Basic dTpw", AuthConfig(AuthType.BASIC, username = "u", password = "p").header())
        val key = AuthConfig(AuthType.API_KEY, keyName = "k", keyValue = "a b", keyInQuery = true)
        assertNull(key.header())
        assertEquals("https://x/mcp?z=1&k=a+b", key.applyToUrl("https://x/mcp?z=1"))
        val challenge = OAuthClient.parseChallenge(listOf("Bearer realm=\"a, b\", scope=\"x y\", resource_metadata=\"https://r\""))
        assertEquals("x y", challenge["scope"])
        assertEquals("https://r", challenge["resource_metadata"])
        assertEquals("{}", JsonObject().toString())
        assertEquals("1", Json.parseObject("""{"a":1}""").str("a"))
    }
}
