package io.github.furkankayam.mcprequest.core

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext

data class OAuthTokens(
    val accessToken: String = "",
    val refreshToken: String? = null,
    /** Epoch milliseconds, 0 when the server did not say. */
    val expiresAt: Long = 0,
    val issuer: String = "",
    val tokenEndpoint: String = "",
    /** The MCP server URL the user authorized. The tokens must not be sent anywhere else. */
    val serverUrl: String = "",
    val resource: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
) {
    fun isExpired(now: Long = System.currentTimeMillis()) = expiresAt in 1..(now + 30_000)

    fun isFor(url: String) = runCatching { OAuthClient.canonical(parseHttpUri(url)) == serverUrl }.getOrDefault(false)
}

/** The MCP authorization flow: discovery, optional dynamic registration, authorization code with PKCE. */
class OAuthClient(
    strictSsl: Boolean,
    sslContext: SSLContext?,
    private val openBrowser: (URI) -> Unit,
    private val log: (String) -> Unit,
) {
    private val http = newHttpClient(strictSsl, sslContext, followRedirects = true)

    fun authorize(
        serverUrl: String, clientId: String, clientSecret: String, scope: String, cancel: CancelToken = CancelToken(),
    ): OAuthTokens {
        val server = parseHttpUri(serverUrl)
        val challenge = probe(server)
        val protectedResource = protectedResource(server, challenge["resource_metadata"])
        val issuer = protectedResource?.arr("authorization_servers")?.strings()?.firstOrNull() ?: origin(server)
        log("Using authorization server $issuer")
        val metadata = authorizationServer(issuer)
        val authorizationEndpoint = endpoint(metadata, "authorization_endpoint")
        val tokenEndpoint = endpoint(metadata, "token_endpoint")
        if ("S256" !in metadata.arr("code_challenge_methods_supported")?.strings().orEmpty()) {
            throw McpException("The authorization server does not support PKCE (S256), which MCP requires")
        }
        val resource = protectedResource?.str("resource") ?: canonical(server)
        val scopes = scope.ifBlank {
            challenge["scope"] ?: protectedResource?.arr("scopes_supported")?.strings()?.joinToString(" ").orEmpty()
        }

        val callback = CompletableFuture<Map<String, String>>()
        val listener = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        listener.createContext("/callback") { exchange ->
            val parameters = parseQuery(exchange.requestURI.rawQuery.orEmpty())
            val relevant = "state" in parameters
            val page = if (relevant) "Authorization received. You can close this tab and return to the IDE." else "Unexpected request."
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(if (relevant) 200 else 400, page.length.toLong())
            exchange.responseBody.use { it.write(page.toByteArray()) }
            if (relevant) callback.complete(parameters)
        }
        listener.start()
        try {
            val redirectUri = "http://127.0.0.1:${listener.address.port}/callback"
            val (id, secret) = if (clientId.isNotBlank()) clientId.trim() to clientSecret.trim()
            else register(metadata, redirectUri, scopes)
            val verifier = randomToken()
            val state = randomToken()
            val query = linkedMapOf(
                "response_type" to "code",
                "client_id" to id,
                "redirect_uri" to redirectUri,
                "code_challenge" to sha256(verifier),
                "code_challenge_method" to "S256",
                "state" to state,
                "resource" to resource,
            )
            if (scopes.isNotBlank()) query["scope"] = scopes
            val separator = if (authorizationEndpoint.rawQuery == null) "?" else "&"
            log("Waiting for authorization in the browser")
            cancel.attach(callback)
            openBrowser(URI("$authorizationEndpoint$separator${form(query)}"))
            val answer = try {
                callback.get(5, TimeUnit.MINUTES)
            } catch (_: CancellationException) {
                throw McpCancelledException()
            } catch (_: TimeoutException) {
                throw McpException("Authorization was not completed within 5 minutes")
            }
            validate(answer, state, metadata)
            val grant = mapOf(
                "grant_type" to "authorization_code",
                "code" to (answer["code"] ?: throw McpException("The authorization server did not return a code")),
                "redirect_uri" to redirectUri,
                "code_verifier" to verifier,
                "resource" to resource,
            )
            val base = OAuthTokens(
                issuer = issuer, tokenEndpoint = tokenEndpoint.toString(), serverUrl = canonical(server),
                resource = resource, clientId = id, clientSecret = secret,
            )
            return requestToken(base, grant).also { log("Access token received") }
        } finally {
            listener.stop(0)
        }
    }

    fun refresh(tokens: OAuthTokens): OAuthTokens {
        val refreshToken = tokens.refreshToken ?: throw McpException("The access token expired and there is no refresh token")
        val grant = mapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken, "resource" to tokens.resource)
        return requestToken(tokens, grant)
    }

    /** `state` and `iss` come first: until they match nothing in the answer can be trusted, not even the error. */
    private fun validate(answer: Map<String, String>, state: String, metadata: JsonObject) {
        if (answer["state"] != state) throw McpException("Authorization failed: the state does not match")
        val issuer = answer["iss"]
        val missing = issuer == null && metadata.bool("authorization_response_iss_parameter_supported")
        if (missing || (issuer != null && issuer != metadata.str("issuer"))) {
            throw McpException("Authorization failed: the answer came from an unexpected issuer")
        }
        answer["error"]?.let { throw McpException("Authorization failed: ${answer["error_description"] ?: it}") }
    }

    private fun probe(server: URI): Map<String, String> {
        val request = HttpRequest.newBuilder(server).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        response.body().close()
        return parseChallenge(response.headers().allValues("WWW-Authenticate"))
    }

    private fun protectedResource(server: URI, advertised: String?): JsonObject? {
        val path = server.rawPath.orEmpty().trimEnd('/')
        val candidates = if (advertised != null) listOf(advertised)
        else listOf(path, "").distinct().map { "${origin(server)}/.well-known/oauth-protected-resource$it" }
        val found = candidates.firstNotNullOfOrNull(::fetchJson) ?: return null
        val resource = found.str("resource") ?: throw McpException("The protected resource metadata has no \"resource\"")
        // Otherwise a malicious server could obtain a token that is meant for another one.
        val declared = parseHttpUri(resource)
        val declaredPath = declared.rawPath.orEmpty().trimEnd('/')
        if (origin(declared) != origin(server) || !(path == declaredPath || path.startsWith("$declaredPath/"))) {
            throw McpException("The protected resource metadata is for another server: $resource")
        }
        return found
    }

    private fun authorizationServer(issuer: String): JsonObject {
        val uri = parseHttpUri(issuer)
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val base = origin(uri)
        val metadata = listOf(
            "$base/.well-known/oauth-authorization-server$path",
            "$base/.well-known/openid-configuration$path",
            "$base$path/.well-known/openid-configuration",
        ).distinct().firstNotNullOfOrNull(::fetchJson)
            ?: throw McpException("No authorization server metadata found for $issuer")
        if (metadata.str("issuer")?.trimEnd('/') != issuer.trimEnd('/')) {
            throw McpException("The authorization server metadata names a different issuer: ${metadata.str("issuer")}")
        }
        return metadata
    }

    private fun register(metadata: JsonObject, redirectUri: String, scopes: String): Pair<String, String> {
        if (metadata.str("registration_endpoint") == null) {
            throw McpException("This server does not register clients automatically. Enter a Client ID in the Authorization tab.")
        }
        val body = Json.obj(
            "client_name" to "MCP Request (IntelliJ)",
            "application_type" to "native",
            "redirect_uris" to listOf(redirectUri),
            "grant_types" to listOf("authorization_code", "refresh_token"),
            "response_types" to listOf("code"),
            "token_endpoint_auth_method" to "none",
        )
        if (scopes.isNotBlank()) body.addProperty("scope", scopes)
        val request = HttpRequest.newBuilder(endpoint(metadata, "registration_endpoint")).timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json").header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Json.compact.toJson(body))).build()
        val response = sendForJson(request, "Client registration")
        val id = response.str("client_id") ?: throw McpException("Client registration returned no client_id")
        log("Registered as client $id")
        return id to response.str("client_secret").orEmpty()
    }

    private fun requestToken(base: OAuthTokens, grant: Map<String, String>): OAuthTokens {
        val parameters = LinkedHashMap(grant)
        parameters["client_id"] = base.clientId
        if (base.clientSecret.isNotEmpty()) parameters["client_secret"] = base.clientSecret
        val request = HttpRequest.newBuilder(requireSecure(base.tokenEndpoint, "token_endpoint")).timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(form(parameters))).build()
        val response = sendForJson(request, "Token request")
        val lifetime = response.long("expires_in")
        return base.copy(
            accessToken = response.str("access_token") ?: throw McpException("The token response has no access_token"),
            refreshToken = response.str("refresh_token") ?: base.refreshToken,
            expiresAt = if (lifetime == null) 0 else System.currentTimeMillis() + lifetime * 1000,
        )
    }

    private fun sendForJson(request: HttpRequest, what: String): JsonObject {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        val json = Json.parseObjectOrNull(response.body())
        if (response.statusCode() !in 200..299 || json == null) {
            val detail = json?.str("error_description") ?: json?.str("error") ?: response.body().take(300)
            throw McpException("$what failed (HTTP ${response.statusCode()}): $detail")
        }
        return json
    }

    private fun fetchJson(url: String): JsonObject? {
        val request = HttpRequest.newBuilder(parseHttpUri(url)).timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json").GET().build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return if (response.statusCode() == 200) Json.parseObjectOrNull(response.body()) else null
    }

    companion object {
        private val random = SecureRandom()
        private val parameter = Regex("""([\w-]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^\s,]+))""")

        fun parseChallenge(headers: List<String>): Map<String, String> =
            headers.filter { it.trim().startsWith("Bearer", ignoreCase = true) }
                .flatMap { parameter.findAll(it) }
                .associate { it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] } }

        /** The URL a token is bound to. */
        fun canonical(uri: URI): String = origin(uri) + uri.rawPath.orEmpty().trimEnd('/')

        fun origin(uri: URI): String {
            val scheme = uri.scheme.lowercase()
            val defaultPort = if (scheme == "https") 443 else 80
            val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
            return "$scheme://${uri.host.lowercase()}$port"
        }

        private fun endpoint(metadata: JsonObject, name: String) =
            requireSecure(metadata.str(name) ?: throw McpException("The authorization server has no $name"), name)

        private fun requireSecure(url: String, name: String): URI {
            val uri = parseHttpUri(url)
            val loopback = uri.host in setOf("localhost", "127.0.0.1", "[::1]")
            if (uri.scheme.lowercase() != "https" && !loopback) throw McpException("The $name must use https: $url")
            return uri
        }

        private fun randomToken(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

        fun sha256(text: String): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.US_ASCII)))

        fun form(values: Map<String, String>) = values.entries.joinToString("&") {
            URLEncoder.encode(it.key, Charsets.UTF_8) + "=" + URLEncoder.encode(it.value, Charsets.UTF_8)
        }

        fun parseQuery(query: String): Map<String, String> = query.split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to
                URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
        }
    }
}
