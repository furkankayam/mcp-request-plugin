package io.github.furkankayam.mcprequest.store

import com.google.gson.reflect.TypeToken
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import io.github.furkankayam.mcprequest.core.AuthConfig
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.ProtocolMode
import io.github.furkankayam.mcprequest.core.TransportType
import java.util.UUID

data class KeyValue(val enabled: Boolean = true, val key: String = "", val value: String = "")

/** The parts of a request that usually hold credentials. They live in the IDE password store. */
data class RequestSecrets(
    val headers: List<KeyValue> = emptyList(),
    val environment: List<KeyValue> = emptyList(),
    val auth: AuthConfig = AuthConfig(),
)

/** What the user typed, with variables unresolved. */
data class SavedRequest(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "New MCP Request",
    val transport: TransportType = TransportType.HTTP,
    val url: String = "",
    val command: String = "",
    val workingDirectory: String = "",
    val protocol: ProtocolMode = ProtocolMode.AUTO,
    val strictSsl: Boolean = true,
    val timeoutMs: Long = 0,
    val logLevel: String = "",
    val roots: String = "",
    val message: String = "",
    /** Folder names joined with "/". Empty for the top level. */
    val folder: String = "",
)

/** A named set of variables, such as "Development". The values are kept in the password store, not here. */
data class EnvironmentInfo(val id: String = UUID.randomUUID().toString(), val name: String = "") {
    override fun toString() = name
}

object Folders {
    fun normalize(path: String): String = path.split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")
    fun name(path: String): String = path.substringAfterLast('/')
    fun parent(path: String): String = path.substringBeforeLast('/', "")
    fun child(parent: String, name: String): String = normalize("$parent/$name")
    fun contains(folder: String, path: String): Boolean = path == folder || path.startsWith("$folder/")

    /** The folder itself and all folders around it. */
    fun withParents(path: String): List<String> =
        generateSequence(path) { parent(it) }.takeWhile { it.isNotEmpty() }.toList()
}

/** Called on whatever thread made the change. */
interface StoreListener {
    fun requestsChanged() {}

    /** [valuesChanged] is false when only names changed, so requests resolve exactly as before. */
    fun environmentsChanged(valuesChanged: Boolean) {}
}

/**
 * Saved requests, folders and environments, shared by all projects.
 * Methods that touch secrets are slow: call them off the EDT.
 */
@Service
@State(name = "McpRequests", storages = [Storage("mcpRequests.xml")])
class RequestStore : PersistentStateComponent<RequestStore.Data> {
    class Data {
        var requests: MutableList<String> = mutableListOf()

        /** Only needed for folders that would otherwise vanish because they are empty. */
        var folders: MutableList<String> = mutableListOf()
        var environments: MutableList<String> = mutableListOf()
        var activeEnvironment: String = ""
    }

    private var data = Data()

    @Synchronized
    override fun getState(): Data = Data().also {
        it.requests = data.requests.toMutableList()
        it.folders = data.folders.toMutableList()
        it.environments = data.environments.toMutableList()
        it.activeEnvironment = data.activeEnvironment
    }

    @Synchronized
    override fun loadState(state: Data) {
        data = state
    }

    // region Requests and folders

    @Synchronized
    fun requests(): List<SavedRequest> =
        data.requests.mapNotNull { decode(it, SavedRequest::class.java) }.sortedBy { it.name.lowercase() }

    @Synchronized
    fun folders(): List<String> = (data.folders + requests().map { it.folder })
        .flatMap(Folders::withParents).distinct().sortedBy { it.lowercase() }

    fun save(request: SavedRequest, secrets: RequestSecrets) {
        write(request.id, secrets)
        changeRequests { put(request) }
    }

    /** Renames or moves a saved request. Its secrets stay untouched. */
    fun relocate(id: String, name: String, folder: String) = changeRequests {
        requests().firstOrNull { it.id == id }?.let {
            keepFolder(it.folder)
            put(it.copy(name = name, folder = Folders.normalize(folder)))
        }
    }

    fun delete(id: String) {
        changeRequests {
            requests().firstOrNull { it.id == id }?.let { keepFolder(it.folder) }
            remove(setOf(id))
        }
        write(id, null)
    }

    fun addFolder(path: String) = changeRequests { keepFolder(Folders.normalize(path)) }

    /** Also moves everything inside. Merges with a folder that already has the new path. */
    fun moveFolder(from: String, to: String) {
        val target = Folders.normalize(to)
        require(target.isNotEmpty()) { "A folder needs a name" }
        require(target == from || !Folders.contains(from, target)) { "A folder cannot be moved into itself" }
        fun moved(path: String) = if (Folders.contains(from, path)) target + path.removePrefix(from) else path
        changeRequests {
            keepFolder(Folders.parent(from))
            data.folders = (data.folders.map(::moved) + target).distinct().toMutableList()
            requests().filter { Folders.contains(from, it.folder) }.forEach { put(it.copy(folder = moved(it.folder))) }
        }
    }

    /** Deletes the folder with all folders and requests inside. */
    fun deleteFolder(path: String) {
        val ids = requests().filter { Folders.contains(path, it.folder) }.map { it.id }.toSet()
        changeRequests {
            keepFolder(Folders.parent(path))
            data.folders.removeIf { Folders.contains(path, it) }
            remove(ids)
        }
        ids.forEach { write(it, null) }
    }

    fun secrets(id: String): RequestSecrets = read(id)?.let { decode(it, RequestSecrets::class.java) } ?: RequestSecrets()

    private fun changeRequests(change: () -> Unit) {
        synchronized(this, change)
        publisher().requestsChanged()
    }

    private fun put(request: SavedRequest) {
        remove(setOf(request.id))
        data.requests.add(Json.compact.toJson(request))
    }

    private fun remove(ids: Set<String>) {
        data.requests.removeIf { decode(it, SavedRequest::class.java)?.id in ids }
    }

    private fun keepFolder(path: String) {
        if (path.isNotEmpty() && path !in data.folders) data.folders.add(path)
    }

    // endregion
    // region Environments

    @Synchronized
    fun environments(): List<EnvironmentInfo> =
        data.environments.mapNotNull { decode(it, EnvironmentInfo::class.java) }.sortedBy { it.name.lowercase() }

    /** Null when no environment is chosen, so only the globals apply. */
    var activeEnvironment: EnvironmentInfo?
        @Synchronized get() = environments().firstOrNull { it.id == data.activeEnvironment }
        set(value) {
            val id = value?.id.orEmpty()
            synchronized(this) {
                if (data.activeEnvironment == id) return
                data.activeEnvironment = id
            }
            publisher().environmentsChanged(valuesChanged = true)
        }

    fun globals(): List<KeyValue> = variables(GLOBALS)

    fun variables(environment: EnvironmentInfo): List<KeyValue> = variables(key(environment.id))

    /** What `{{name}}` stands for right now: the globals, overridden by the active environment. */
    fun activeVariables(): Map<String, String> =
        (globals() + activeEnvironment?.let(::variables).orEmpty()).filter { it.enabled }.associate { it.key to it.value }

    /** Replaces all environments. The ones left out are deleted. */
    fun saveEnvironments(globals: List<KeyValue>, environments: Map<EnvironmentInfo, List<KeyValue>>) {
        val before = activeVariables()
        val removed = environments().map { it.id } - environments.keys.map { it.id }.toSet()
        write(GLOBALS, globals)
        environments.forEach { (environment, variables) -> write(key(environment.id), variables) }
        synchronized(this) {
            data.environments = environments.keys.map(Json.compact::toJson).toMutableList()
            if (data.activeEnvironment in removed) data.activeEnvironment = ""
        }
        removed.forEach { write(key(it), null) }
        publisher().environmentsChanged(valuesChanged = activeVariables() != before)
    }

    private fun variables(key: String): List<KeyValue> {
        val text = read(key) ?: return emptyList()
        return runCatching<List<KeyValue>> {
            Json.compact.fromJson(text, object : TypeToken<List<KeyValue>>() {}.type)
        }.getOrDefault(emptyList())
    }

    private fun key(environmentId: String) = "environment-$environmentId"

    // endregion

    private fun publisher() = ApplicationManager.getApplication().messageBus.syncPublisher(CHANGES)

    private fun <T> decode(text: String, type: Class<T>): T? = runCatching { Json.compact.fromJson(text, type) }.getOrNull()

    private fun read(key: String): String? = PasswordSafe.instance.getPassword(attributes(key))

    private fun write(key: String, value: Any?) =
        PasswordSafe.instance.setPassword(attributes(key), value?.let(Json.compact::toJson))

    private fun attributes(key: String) = CredentialAttributes(generateServiceName("MCP Request", key))

    companion object {
        /** The name dates from when there was only one list of variables, which became the globals. */
        private const val GLOBALS = "variables"

        val CHANGES: Topic<StoreListener> = Topic.create("MCP requests and environments", StoreListener::class.java)

        fun getInstance(): RequestStore = service()
    }
}
