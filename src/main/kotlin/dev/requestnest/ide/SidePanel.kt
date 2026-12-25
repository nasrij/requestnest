package dev.requestnest.ide

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeUIHelper
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import dev.requestnest.core.*
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.DefaultListModel
import javax.swing.Icon
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

const val TOOL_WINDOW = "RequestNest"

class RequestNestToolWindow : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val cm = toolWindow.contentManager
        fun add(panel: JPanel, title: String) = cm.addContent(ContentFactory.getInstance().createContent(panel, title, false).apply {
            isCloseable = false
            setDisposer(panel as Disposable)
        })
        add(CollectionsPanel(project), "Collections")
        add(HistoryPanel(project), "History")
        toolWindow.setAdditionalGearActions(DefaultActionGroup(object : ToggleAction("Keep .requestnest Folder out of Git"), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
            override fun isSelected(e: AnActionEvent) = Store.get(project).outOfGit
            override fun setSelected(e: AnActionEvent, on: Boolean) { Store.get(project).outOfGit = on }
        }))
    }
}

fun notify(project: Project?, text: String, type: NotificationType = NotificationType.INFORMATION) =
    NotificationGroupManager.getInstance().getNotificationGroup("RequestNest").createNotification(text, type).notify(project)

private fun action(text: String, icon: Icon? = null, enabled: () -> Boolean = { true }, run: () -> Unit) = object : DumbAwareAction(text, null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) { e.presentation.isEnabled = enabled() }
    override fun actionPerformed(e: AnActionEvent) = run()
}

class CollectionsPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val store = Store.get(project)
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model)

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        tree.emptyText.text = "No collections yet"
        tree.emptyText.appendLine("New request", SimpleTextAttributes.LINK_ATTRIBUTES) { newRequest() }
        tree.emptyText.appendLine("Import a Postman file…", SimpleTextAttributes.LINK_ATTRIBUTES) { importFile() }
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(t: JTree, v: Any?, s: Boolean, e: Boolean, l: Boolean, r: Int, f: Boolean) {
                val n = (v as DefaultMutableTreeNode).userObject as? Node ?: return
                if (n.isFolder) {
                    icon = if (v.level == 1) AllIcons.Nodes.Module else AllIcons.Nodes.Folder
                    append(n.name)
                    if (v.level == 1 && store.isGlobal(n)) append("  global", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                } else {
                    val m = n.request!!.method
                    append(m, SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD or SimpleTextAttributes.STYLE_SMALLER, Palette.method(m)))
                    append("  " + n.name)
                }
            }
        }
        TreeUIHelper.getInstance().installTreeSpeedSearch(tree, { (TreeUtil.getUserObject(it.lastPathComponent) as? Node)?.name.orEmpty() }, true)
        object : DoubleClickListener() {
            override fun onDoubleClick(e: MouseEvent) = openSelected()
        }.installOn(tree)
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> if (openSelected()) e.consume()
                    KeyEvent.VK_DELETE -> delete()
                    KeyEvent.VK_F2 -> rename()
                }
            }
        })
        val menu = DefaultActionGroup(
            action("Open", enabled = { selected?.isFolder == false }) { openSelected() },
            action("Run All Requests", AllIcons.Actions.Execute, { selected?.isFolder == true }) { selected?.let { RunnerPanel.run(project, it) } },
            Separator.getInstance(),
            action("New Request", AllIcons.General.Add) { newRequest() },
            action("New Folder", AllIcons.Nodes.Folder, { selected != null }) { newFolder() },
            Separator.getInstance(),
            action("Edit Auth and Variables…", AllIcons.Actions.Edit, { selected?.isFolder == true }) { selected?.let { if (FolderDialog(project, it).showAndGet()) RequestFile.refresh(project) } },
            action("Rename…", enabled = { selected != null }) { rename() },
            action("Duplicate", AllIcons.Actions.Copy, { selected != null }) { duplicate() },
            action("Move Up", AllIcons.Actions.MoveUp, { canShift(-1) }) { shift(-1) },
            action("Move Down", AllIcons.Actions.MoveDown, { canShift(1) }) { shift(1) },
            action("Make Global", AllIcons.General.Web, { selected.let { it != null && isCollection(it) && !store.isGlobal(it) } }) { switchScope() },
            action("Move to This Project", AllIcons.Nodes.Module, { selected.let { it != null && isCollection(it) && store.isGlobal(it) } }) { switchScope() },
            action("Move to Folder…", enabled = { selected.let { it != null && !isCollection(it) } }) { moveTo() },
            Separator.getInstance(),
            action("Export for Postman…", enabled = { selected?.isFolder == true }) { selected?.let { save(it.name, "postman_collection", PostmanFormat.export(it)) } },
            action("Delete…", AllIcons.General.Remove, { selected != null }) { delete() },
        )
        PopupHandler.installPopupMenu(tree, menu, "RequestNestTree")

        val bar = ActionManager.getInstance().createActionToolbar("RequestNestToolbar", DefaultActionGroup(
            action("New Request", AllIcons.General.Add) { newRequest() },
            action("New Collection", AllIcons.Actions.NewFolder) { newCollection() },
            action("Run All Requests in Folder", AllIcons.Actions.Execute, { selected?.isFolder == true }) { selected?.let { RunnerPanel.run(project, it) } },
            Separator.getInstance(),
            action("Import Postman File…", AllIcons.ToolbarDecorator.Import) { importFile() },
            action("Import cURL…", AllIcons.Debugger.Console) { importCurl(project) },
            Separator.getInstance(),
            action("Environments…", AllIcons.General.Settings) { EnvironmentsDialog(project).show() },
            action("Export Active Environment…", AllIcons.ToolbarDecorator.Export, { store.activeEnvironment != null }) {
                store.activeEnvironment?.let { save(it.name, "postman_environment", PostmanFormat.export(it)) }
            },
            action("Clear Cookies", AllIcons.Actions.GC, { store.engine.cookies.cookieStore.cookies.isNotEmpty() }) {
                val n = store.engine.cookies.cookieStore.cookies.size
                store.engine.cookies.cookieStore.removeAll()
                notify(project, "Removed $n cookie(s).")
            },
        ), true)
        bar.targetComponent = tree
        add(JPanel(BorderLayout()).apply {
            add(bar.component, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply { border = JBUI.Borders.empty(2, 8, 6, 8); add(EnvironmentBox(project, this@CollectionsPanel)) }, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(JBScrollPane(tree).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        reload()
        store.collections.singleOrNull()?.let { select(it, expand = true) }
        store.subscribe(this) { if (it == Store.Change.TREE) reload() }
    }

    private val selected: Node? get() = (tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? Node

    /** Rebuilds the tree, and keeps what was open and selected. */
    private fun reload() {
        val open = TreeUtil.collectExpandedPaths(tree).mapNotNull { TreeUtil.getUserObject(it.lastPathComponent) as? Node }
        val current = selected
        root.removeAllChildren()
        fun build(n: Node): DefaultMutableTreeNode = DefaultMutableTreeNode(n).also { t -> n.children.forEach { t.add(build(it)) } }
        store.collections.forEach { root.add(build(it)) }
        model.reload()
        open.forEach { n -> pathOf(n)?.let(tree::expandPath) }
        current?.let { select(it) }
    }

    private fun pathOf(n: Node): TreePath? = TreeUtil.findNode(root) { it.userObject === n }?.let { TreePath(it.path) }

    private fun select(n: Node, expand: Boolean = false) {
        val p = pathOf(n) ?: return
        tree.selectionPath = p
        tree.scrollPathToVisible(p)
        if (expand) tree.expandPath(p)
    }

    private fun openSelected(): Boolean {
        val n = selected?.takeIf { !it.isFolder } ?: return false
        RequestFile.open(project, n)
        return true
    }

    private fun ask(title: String, initial: String = "") = Messages.showInputDialog(project, "Name:", title, null, initial, null)?.trim()?.ifEmpty { null }

    /** The list that holds [n]. */
    private fun siblings(n: Node): MutableList<Node> = store.pathTo(n).let { p -> if (p.size < 2) store.listFor(store.isGlobal(n)) else p[p.size - 2].children }

    private fun targetFolder(): Node? = selected?.let { s -> store.pathTo(s).lastOrNull { it.isFolder } }

    private fun insert(n: Node, parent: Node) {
        parent.children += n
        store.changed(Store.Change.TREE)
        select(n)
    }

    private fun newRequest() {
        val parent = targetFolder() ?: return RequestFile.draft(project)
        val n = Node(kind = NodeKind.REQUEST, name = "New request", request = RequestSpec())
        insert(n, parent)
        RequestFile.open(project, n)
    }

    private fun newCollection() {
        val d = ScopeDialog(project, "New Collection", "")
        if (!d.showAndGet()) return
        val n = Node(name = d.chosenName, auth = Auth(AuthType.NONE))
        store.listFor(d.isGlobal) += n
        store.changed(Store.Change.TREE)
        select(n)
    }

    private fun newFolder() = targetFolder()?.let { p -> ask("New Folder")?.let { insert(Node(name = it), p) } }

    private fun rename() {
        val n = selected ?: return
        n.name = ask("Rename", n.name) ?: return
        store.changed(Store.Change.TREE)
        RequestFile.refresh(project)
    }

    private fun duplicate() {
        val n = selected ?: return
        val copy = Json.copy(n)
        copy.walk().forEach { c ->
            c.id = newId()
            c.variables.forEach { v -> v.id = newId(); if (v.secret) Secrets.save(v) }
        }
        copy.name = n.name + " copy"
        siblings(n).let { it.add(it.indexOfFirst { x -> x === n } + 1, copy) }
        store.changed(Store.Change.TREE)
        select(copy)
    }

    private fun canShift(d: Int): Boolean = selected?.let { n -> siblings(n).let { l -> l.indexOfFirst { it === n } + d in l.indices } } ?: false

    private fun shift(d: Int) {
        val n = selected ?: return
        val l = siblings(n)
        val i = l.indexOfFirst { it === n }
        l.add(i + d, l.removeAt(i))
        store.changed(Store.Change.TREE)
    }

    private fun isCollection(n: Node) = store.collections.any { it === n }

    private fun switchScope() {
        val n = selected?.takeIf(::isCollection) ?: return
        val global = store.isGlobal(n)
        if (global && Messages.showYesNoDialog(project, "Keep \"${n.name}\" in this project only? Your other projects will no longer show it.",
                "Move to This Project", "Move", "Cancel", Messages.getQuestionIcon()) != Messages.YES) return
        store.listFor(global).removeIf { it === n }
        store.listFor(!global) += n
        store.changed(Store.Change.TREE)
        if (global) closeElsewhere(n)
        select(n)
    }

    private fun closeElsewhere(n: Node) = ProjectManager.getInstance().openProjects.filter { it !== project }
        .forEach { RequestFile.refresh(it, n.walk().toSet()) }

    private fun moveTo() {
        val n = selected ?: return
        val target = SaveDialog(project, null, exclude = n.takeIf { it.isFolder } ?: Node()).ask()?.first ?: return
        val wasGlobal = store.isGlobal(n)
        siblings(n).removeIf { it === n }
        target.children += n
        store.changed(Store.Change.TREE)
        if (wasGlobal && !store.isGlobal(n)) closeElsewhere(n)
        select(n)
    }

    private fun delete() {
        val n = selected ?: return
        val count = n.walk().count { !it.isFolder }
        val what = if (n.isFolder && count > 0) "\"${n.name}\" and its $count request(s)" else "\"${n.name}\""
        if (Messages.showYesNoDialog(project, "Delete $what? This cannot be undone.", "Delete", "Delete", "Cancel", Messages.getWarningIcon()) != Messages.YES) return
        n.walk().flatMap { it.variables }.filter { it.secret }.forEach { Secrets.forget(it.id) }
        siblings(n).removeIf { it === n }
        store.changed(Store.Change.TREE)
        ProjectManager.getInstance().openProjects.forEach { RequestFile.refresh(it, n.walk().toSet()) }
    }

    private fun importFile() {
        val files = FileChooser.chooseFiles(FileChooserDescriptorFactory.createMultipleFilesNoJarsDescriptor().withTitle("Import Postman Collections or Environments"), project, null)
        for (f in files) importFrom(f.toNioPath())
    }

    fun importFrom(path: Path) {
        try {
            when (val r = PostmanFormat.import(Files.readString(path))) {
                is PostmanFormat.Imported.Collection -> {
                    val d = ScopeDialog(project, "Import \"${r.node.name}\"", null)
                    if (!d.showAndGet()) return
                    store.listFor(d.isGlobal) += r.node
                    store.changed(Store.Change.TREE)
                    select(r.node, expand = true)
                    val n = r.node.walk().count { !it.isFolder }
                    notify(project, (listOf("Imported \"${r.node.name}\" with $n request(s).") + r.notes).joinToString("<br>"))
                }
                is PostmanFormat.Imported.Env -> {
                    val d = ScopeDialog(project, "Import Environment \"${r.environment.name}\"", null)
                    if (!d.showAndGet()) return
                    (if (d.isGlobal) store.global.environments else store.project.environments) += r.environment
                    if (store.activeEnvironment == null) store.local.activeEnvironment = r.environment.id
                    r.environment.variables.filter { it.secret }.forEach(Secrets::save)
                    store.changed(Store.Change.ENVIRONMENTS)
                    notify(project, "Imported environment \"${r.environment.name}\".")
                }
            }
        } catch (e: Exception) {
            Messages.showErrorDialog(project, "Could not import ${path.fileName}: ${e.message}", "RequestNest")
        }
    }

    private fun save(name: String, kind: String, text: String) {
        val file = name.replace(Regex("[^\\w. -]"), "_") + ".$kind.json"
        val target = FileChooserFactory.getInstance().createSaveFileDialog(FileSaverDescriptor("Export", ""), project).save(file) ?: return
        try {
            Files.writeString(target.file.toPath(), text)
            notify(project, "Exported to ${target.file.path}")
        } catch (e: java.io.IOException) {
            Messages.showErrorDialog(project, "Could not write the file: ${e.message}", "RequestNest")
        }
    }

    override fun dispose() {}
}

class HistoryPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val store = Store.get(project)
    private val model = DefaultListModel<HistoryEntry>()
    private val list = JBList(model)

    init {
        list.emptyText.text = "Sent requests appear here"
        list.cellRenderer = object : ColoredListCellRenderer<HistoryEntry>() {
            override fun customizeCellRenderer(l: JList<out HistoryEntry>, v: HistoryEntry, i: Int, s: Boolean, f: Boolean) {
                append(v.request.method + "  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD or SimpleTextAttributes.STYLE_SMALLER, Palette.method(v.request.method)))
                append("${v.status}  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, Palette.status(v.status)))
                append(v.request.url)
                append("   " + DateFormatUtil.formatPrettyDateTime(v.time), SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                toolTipText = v.name
            }
        }
        object : DoubleClickListener() {
            override fun onDoubleClick(e: MouseEvent): Boolean {
                val h = list.selectedValue ?: return false
                RequestFile.draft(project, Json.copy(h.request), h.name)
                return true
            }
        }.installOn(list)
        val bar = ActionManager.getInstance().createActionToolbar("RequestNestHistory", DefaultActionGroup(
            action("Clear History", AllIcons.Actions.GC, { !model.isEmpty }) { store.local.history.clear(); store.changed(Store.Change.HISTORY) },
        ), true)
        bar.targetComponent = list
        add(bar.component, BorderLayout.NORTH)
        add(JBScrollPane(list).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        reload()
        store.subscribe(this) { if (it == Store.Change.HISTORY) reload() }
    }

    private fun reload() {
        model.clear()
        model.addAll(store.local.history)
    }

    override fun dispose() {}
}

fun importCurl(project: Project) {
    val d = CurlDialog(project)
    if (d.showAndGet()) d.spec?.let { RequestFile.draft(project, it) }
}

class NewRequestAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isEnabled = e.project != null }
    override fun actionPerformed(e: AnActionEvent) = RequestFile.draft(e.project!!)
}

class ImportCurlAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isEnabled = e.project != null }
    override fun actionPerformed(e: AnActionEvent) = importCurl(e.project!!)
}

/** In the editor menu when a cURL command is selected. */
class OpenSelectedCurlAction : DumbAwareAction() {
    private fun text(e: AnActionEvent) = e.getData(CommonDataKeys.EDITOR)?.selectionModel?.selectedText?.takeIf(Curl::looksLike)
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isEnabledAndVisible = e.project != null && text(e) != null }
    override fun actionPerformed(e: AnActionEvent) {
        try {
            RequestFile.draft(e.project!!, Curl.parse(text(e) ?: return))
        } catch (x: IllegalArgumentException) {
            Messages.showErrorDialog(e.project, x.message, "RequestNest")
        }
    }
}
