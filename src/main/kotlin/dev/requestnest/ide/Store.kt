package dev.requestnest.ide

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.IdeFrame
import com.intellij.util.Alarm
import dev.requestnest.core.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private val LOG = logger<Store>()

private fun background(f: () -> Unit) {
    ApplicationManager.getApplication().executeOnPooledThread { f() }
}

private fun onUi(f: () -> Unit) = ApplicationManager.getApplication().invokeLater(f, ModalityState.any())

/** The IDE only reports changes to files that it has loaded once. */
private fun watch(dir: Path) {
    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir)?.let {
        it.refresh(false, true)
        it.children
    }
}

/** Secret variables in the IDE password store. */
object Secrets {
    private fun attributes(id: String, app: String = "RequestNest") = CredentialAttributes(generateServiceName(app, id))

    fun save(v: Variable) = set(v.id, v.value)

    fun forget(id: String) = set(id, null)

    private fun set(id: String, value: String?) = background {
        runCatching {
            PasswordSafe.instance.setPassword(attributes(id), value)
            // Otherwise a removed secret would stay behind under the old name.
            if (value == null) PasswordSafe.instance.setPassword(attributes(id, LegacyData.NAME), null)
        }
            .onFailure { LOG.warn("Could not store a secret variable", it) }
    }

    private fun read(id: String): String? = PasswordSafe.instance.getPassword(attributes(id))
        ?: PasswordSafe.instance.getPassword(attributes(id, LegacyData.NAME))?.also { PasswordSafe.instance.setPassword(attributes(id), it) }

    /** Fills in the values of secret variables that are still empty. */
    fun load(variables: () -> List<Variable>) {
        val ids = variables().filter { it.secret && it.value.isEmpty() }.map { it.id }
        if (ids.isEmpty()) return
        background {
            val values = ids.associateWith { id -> runCatching { read(id) }.getOrNull() }
            onUi { for (v in variables()) values[v.id]?.let { if (v.secret && v.value.isEmpty()) v.value = it } }
        }
    }
}

/**
 * An object kept in a JSON file. Use [data] on the UI thread only; reading and writing after the start happen in the background.
 * [prepare] may change the copy that is written.
 */
class DataFile<T : Any>(
    path: Path, private val type: Class<T>, parent: Disposable, private val project: Project?,
    private val prepare: (T) -> Unit = {}, private val beforeFirstWrite: () -> Unit = {}, private val onReload: (old: T) -> Unit = {},
) {
    private val file = SyncedFile(path)
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, parent)
    private val lock = Any()
    private val empty = serialize(create())
    private var pending: String? = null

    /** The file cannot be read, for example because of merge conflicts. Until it is fixed, nothing is written. */
    private var unreadable = false

    /** A newer version was found on disk, and [data] does not have it yet. */
    private var stale = false

    var data: T = create()
        private set

    init {
        try {
            file.read()?.let { data = parse(it) }
        } catch (e: Exception) {
            reportUnreadable(e)
        }
    }

    private fun create(): T = type.getDeclaredConstructor().newInstance()
    private fun parse(text: String): T = Json.gson.fromJson(text, type) ?: throw IOException("The file is empty.")

    private fun serialize(value: T): String {
        val copy = Json.gson.fromJson(Json.gson.toJson(value), type)
        prepare(copy)
        return Json.gson.toJson(copy) + "\n"
    }

    fun save() {
        alarm.cancelAllRequests()
        alarm.addRequest({ onUi { snapshot(); background(::flush) } }, 400)
    }

    fun saveNow() {
        snapshot()
        flush()
    }

    private fun snapshot() = synchronized(lock) { if (!stale) pending = serialize(data) }

    private fun flush(): Unit = synchronized(lock) {
        val text = pending ?: return
        if (stale || unreadable) return
        try {
            if (!Files.exists(file.path)) {
                // No files in projects where RequestNest is not used.
                if (text == empty && !file.changedOutside()) { pending = null; return }
                beforeFirstWrite()
            }
            val new = !Files.exists(file.path)
            if (file.write(text)) pending = null else reload()
            if (new) background { watch(file.path.parent) }
        } catch (e: IOException) {
            LOG.warn("Could not save ${file.path}", e)
            notify(project, "Could not save ${file.path}: ${e.message}", NotificationType.ERROR)
        }
    }

    /** Looks for changes made by Git, an editor or a colleague's sync tool. */
    fun checkDisk() = background {
        synchronized(lock) {
            try {
                if (!stale && file.changedOutside()) reload()
            } catch (e: IOException) {
                LOG.warn("Could not read ${file.path}", e)
            }
        }
    }

    /** Takes the version on disk. Edits that were not written yet go to a file next to it. */
    private fun reload() {
        val mine = pending
        pending = null
        val value = try {
            file.read()?.let(::parse) ?: create()
        } catch (e: Exception) {
            pending = mine
            return reportUnreadable(e)
        }
        unreadable = false
        stale = true
        if (mine != null && mine != empty) {
            val name = file.path.fileName.toString().removeSuffix(".json")
            val copy = file.path.resolveSibling("$name-yours-${System.currentTimeMillis()}.json")
            Files.createDirectories(copy.parent)
            Files.writeString(copy, mine)
            notify(project, "${file.path.fileName} was changed outside RequestNest, so that version is now used. Your unsaved edits are in ${copy.fileName}.", NotificationType.WARNING)
        }
        onUi {
            val old = data
            data = value
            synchronized(lock) { stale = false }
            onReload(old)
        }
    }

    private fun reportUnreadable(e: Exception) {
        LOG.warn("Could not read ${file.path}", e)
        unreadable = true
        notify(project, "RequestNest cannot read ${file.path}. Fix the file, for example by resolving merge conflicts. Until then, changes are not saved.", NotificationType.ERROR)
    }
}

/** The data folder [name] in [parent], filled with the files of the old plugin name when it is new. */
private fun folder(parent: Path, name: String, oldName: String): Path = parent.resolve(name).also {
    try {
        LegacyData.copy(parent.resolve(oldName), it)
    } catch (e: IOException) {
        LOG.warn("Could not copy the data of the old version to $it", e)
    }
}

private fun variablesIn(collections: List<Node>, environments: List<Environment>) =
    environments.flatMap { it.variables } + collections.flatMap { c -> c.walk().flatMap { it.variables } }

private fun hideSecrets(variables: List<Variable>) = variables.forEach { if (it.secret) it.value = "" }

/** Collections and environments that every project shows, in the IDE config folder. */
@Service(Service.Level.APP)
class GlobalStore : Disposable {
    val file: DataFile<Workspace> = DataFile(
        folder(PathManager.getConfigDir(), "requestnest", "dispatch").resolve("workspace.json"), Workspace::class.java, this, null,
        prepare = { hideSecrets(variablesIn(it.collections, it.environments)) },
    ) { loadSecrets(); Store.fireEverywhere(Store.Change.TREE); Store.fireEverywhere(Store.Change.ENVIRONMENTS) }

    init {
        loadSecrets()
    }

    private fun loadSecrets() = Secrets.load { variablesIn(file.data.collections, file.data.environments) }

    override fun dispose() = file.saveNow()
}

/**
 * Everything one project shows: its own collections, environments and history from the `.requestnest` folder, plus the global ones.
 * Use it on the UI thread only.
 */
@Service(Service.Level.PROJECT)
class Store(private val ideProject: Project) : Disposable {
    enum class Change { TREE, ENVIRONMENTS, HISTORY }

    /** One per project, so that cookies are not mixed. */
    val engine = Engine()

    private val dir: Path = ideProject.basePath?.let { folder(Path.of(it), ".requestnest", ".dispatch") }
        ?: PathManager.getConfigDir().resolve("requestnest").resolve("no-project")
    private val globalStore = service<GlobalStore>()
    private val listeners = CopyOnWriteArrayList<(Change) -> Unit>()

    private val projectFile: DataFile<ProjectData> = DataFile(
        dir.resolve("collections.json"), ProjectData::class.java, this, ideProject,
        prepare = { hideSecrets(variablesIn(it.collections, it.environments)) }, beforeFirstWrite = ::ignorePersonalFiles,
    ) { loadSecrets(); fire(Change.TREE); fire(Change.ENVIRONMENTS) }

    private val localFile: DataFile<LocalData> = DataFile(
        dir.resolve("local.json"), LocalData::class.java, this, ideProject, beforeFirstWrite = ::ignorePersonalFiles,
    ) { fire(Change.HISTORY); fire(Change.ENVIRONMENTS) }

    val project: ProjectData get() = projectFile.data
    val local: LocalData get() = localFile.data
    val global: Workspace get() = globalStore.file.data

    init {
        // Version 1.0 had one active environment for all projects.
        if (!Files.exists(dir.resolve("local.json"))) local.activeEnvironment = global.activeEnvironment
        loadSecrets()
        val bus = ApplicationManager.getApplication().messageBus.connect(this)
        bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val prefix = dir.toString().replace('\\', '/')
                if (events.any { it.path.startsWith(prefix) }) checkDisk()
            }
        })
        bus.subscribe(ApplicationActivationListener.TOPIC, object : ApplicationActivationListener {
            override fun applicationActivated(ideFrame: IdeFrame) = checkDisk()
        })
        background { watch(dir) }
    }

    private fun checkDisk() {
        projectFile.checkDisk()
        localFile.checkDisk()
    }

    private fun loadSecrets() = Secrets.load { variablesIn(project.collections, project.environments) }

    // ---- Git ----

    private val ignoreFile = dir.resolve(".gitignore")

    /** Whether the whole folder is kept out of Git. This is the default. */
    var outOfGit: Boolean
        get() = try {
            Files.readAllLines(ignoreFile).any { it.trim() == "*" }
        } catch (e: IOException) {
            !Files.exists(dir)
        }
        set(on) {
            try {
                Files.createDirectories(dir)
                Files.writeString(ignoreFile, if (on) ALL_IGNORED else PERSONAL_IGNORED)
                LocalFileSystem.getInstance().refreshNioFiles(listOf(ignoreFile))
            } catch (e: IOException) {
                notify(ideProject, "Could not write $ignoreFile: ${e.message}", NotificationType.ERROR)
            }
        }

    /** Runs before the folder gets its first file. A folder that exists already keeps the choice made for it. */
    private fun ignorePersonalFiles() {
        if (Files.exists(ignoreFile) || Files.exists(dir.resolve("collections.json"))) return
        Files.createDirectories(dir)
        Files.writeString(ignoreFile, ALL_IGNORED)
    }

    // ---- changes ----

    fun subscribe(parent: Disposable, listener: (Change) -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private fun fire(what: Change) = listeners.forEach { it(what) }

    /** Call after a change. Pass null when only request details changed, which no list shows. */
    fun changed(what: Change?) {
        // Files whose content stays the same are not written.
        projectFile.save()
        localFile.save()
        globalStore.file.save()
        when (what) {
            null -> {}
            Change.HISTORY -> fire(what)
            else -> fireEverywhere(what)
        }
    }

    // ---- lookup ----

    val collections: List<Node> get() = project.collections + global.collections
    val environments: List<Environment> get() = project.environments + global.environments
    val activeEnvironment: Environment? get() = environments.firstOrNull { it.id == local.activeEnvironment }

    /** The list to change when a collection is added or removed. */
    fun listFor(global: Boolean): MutableList<Node> = if (global) this.global.collections else project.collections

    fun isGlobal(node: Node): Boolean = pathTo(node).firstOrNull().let { top -> global.collections.any { it === top } }

    fun isGlobal(env: Environment): Boolean = global.environments.any { it === env }

    fun find(id: String): Node? = collections.firstNotNullOfOrNull { c -> c.walk().firstOrNull { it.id == id } }

    /** Nodes from the collection down to [node] itself, or empty when it is not stored. */
    fun pathTo(node: Node): List<Node> {
        fun find(n: Node): List<Node>? =
            if (n === node) listOf(n) else n.children.firstNotNullOfOrNull { find(it) }?.let { listOf(n) + it }
        return collections.firstNotNullOfOrNull { find(it) }.orEmpty()
    }

    fun effectiveAuth(spec: RequestSpec, parents: List<Node>): Auth =
        if (spec.auth.type != AuthType.INHERIT) spec.auth
        else parents.asReversed().firstOrNull { it.auth.type != AuthType.INHERIT }?.auth ?: Auth(AuthType.NONE)

    fun resolver(parents: List<Node>): Resolver = Resolver(
        listOfNotNull(activeEnvironment?.variables).plus(parents.asReversed().map { it.variables }).map(Resolver::toMap),
    )

    /** Captured values go to the active environment, or to the collection when no environment is selected. */
    fun saveCaptured(values: Map<String, String>, parents: List<Node>): String? {
        if (values.isEmpty()) return null
        val env = activeEnvironment
        val target = env?.variables ?: parents.firstOrNull()?.variables
            ?: return "Select an environment to save variables in."
        for ((k, v) in values) {
            // New ones are secret: a captured value is often a token, and collections.json may be committed.
            val variable = target.firstOrNull { it.key.trim() == k } ?: Variable(key = k, secret = true).also { target += it }
            variable.value = v
            variable.enabled = true
            if (variable.secret) Secrets.save(variable)
        }
        changed(if (env != null) Change.ENVIRONMENTS else null)
        return null
    }

    fun addHistory(e: HistoryEntry) {
        local.history.add(0, e)
        while (local.history.size > 200) local.history.removeLast()
        changed(Change.HISTORY)
    }

    override fun dispose() {
        projectFile.saveNow()
        localFile.saveNow()
    }

    companion object {
        private const val ALL_IGNORED = "# RequestNest: nothing in this folder goes to Git\n*\n"
        private const val PERSONAL_IGNORED = "# RequestNest: history and selected environment stay out of Git\nlocal.json\n*-yours-*.json\n*.tmp\n"

        fun get(project: Project): Store = project.service()

        fun fireEverywhere(what: Change) =
            ProjectManager.getInstance().openProjects.forEach { it.serviceIfCreated<Store>()?.fire(what) }
    }
}
