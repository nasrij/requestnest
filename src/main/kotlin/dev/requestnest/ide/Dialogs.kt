package dev.requestnest.ide

import com.intellij.icons.AllIcons
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.CollectionListModel
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.requestnest.core.*
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel

private fun variableTable(onChange: () -> Unit = {}) = RowTable(listOf(
    flagCol<Variable>("", { it.enabled }, { x, v -> x.enabled = v }),
    textCol("Name", { it.key }, { x, v -> x.key = v }),
    textCol("Value", { it.value }, { x, v -> x.value = v }, masked = { it.secret }),
    flagCol("Secret", { it.secret }, { x, v -> x.secret = v }),
), { Variable() }, onChange)

private const val SECRET_HINT = "Secret values are kept in the IDE password store, not in the workspace file."

/** Writes secrets that are new or changed, and deletes those that are no longer needed. */
private fun syncSecrets(old: List<Variable>, new: List<Variable>) {
    val before = old.filter { it.secret }.associateBy { it.id }
    val after = new.filter { it.secret }.associateBy { it.id }
    after.values.filter { before[it.id]?.value != it.value }.forEach(Secrets::save)
    (before.keys - after.keys).forEach(Secrets::forget)
}

private fun hint(s: String) = JBLabel(s).apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.emptyTop(6) }

class EnvironmentsDialog(private val project: Project) : DialogWrapper(project) {
    private class Row(val env: Environment, var global: Boolean)

    private val store = Store.get(project)
    private val model = CollectionListModel(store.environments.map { Row(Json.copy(it), store.isGlobal(it)) })
    private val list = JBList(model)
    private val table = variableTable()
    private val global = JBCheckBox("Global: use this environment in all projects")

    init {
        title = "Environments"
        init()
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = SimpleListCellRenderer.create("") { if (it.global) "${it.env.name} (global)" else it.env.name }
        list.emptyText.text = "No environments"
        list.addListSelectionListener { select() }
        global.addActionListener { list.selectedValue?.let { it.global = global.isSelected; model.contentsChanged(it) } }
        list.selectedIndex = model.items.indexOfFirst { it.env.id == store.local.activeEnvironment }.coerceAtLeast(0)
        select()
    }

    private fun select() {
        table.commit()
        val row = list.selectedValue
        table.bind(row?.env?.variables ?: mutableListOf())
        table.table.isEnabled = row != null
        global.isEnabled = row != null
        global.isSelected = row?.global == true
    }

    private fun askName(initial: String, title: String) = Messages.showInputDialog(project, "Name:", title, null, initial, null)?.trim()?.ifEmpty { null }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        val left = ToolbarDecorator.createDecorator(list)
            .setAddAction { askName("", "New Environment")?.let { model.add(Row(Environment(name = it), false)); list.selectedIndex = model.size - 1 } }
            .setEditAction { list.selectedValue?.let { r -> askName(r.env.name, "Rename Environment")?.let { r.env.name = it; model.contentsChanged(r) } } }
            .setRemoveAction { val i = list.selectedIndex; model.remove(i); list.selectedIndex = minOf(i, model.size - 1); select() }
            .disableUpDownActions().createPanel()
        val right = JPanel(BorderLayout()).apply { add(table.scroll(), BorderLayout.CENTER); add(global, BorderLayout.SOUTH) }
        add(OnePixelSplitter(false, 0.3f).apply { firstComponent = left; secondComponent = right }, BorderLayout.CENTER)
        add(hint("Use a variable anywhere as {{name}}. $SECRET_HINT"), BorderLayout.SOUTH)
        preferredSize = JBUI.size(760, 420)
    }

    override fun getDimensionServiceKey() = "requestnest.environments"

    override fun doOKAction() {
        table.commit()
        syncSecrets(store.environments.flatMap { it.variables }, model.items.flatMap { it.env.variables })
        store.project.environments = model.items.filter { !it.global }.map { it.env }.toMutableList()
        store.global.environments = model.items.filter { it.global }.map { it.env }.toMutableList()
        // The first environment becomes active, since that is why people make one.
        if (store.activeEnvironment == null) store.local.activeEnvironment = store.environments.singleOrNull()?.id
        store.changed(Store.Change.ENVIRONMENTS)
        super.doOKAction()
    }
}

/** Where a collection or environment is kept. The project is the default. */
class ScopeBox : ComboBox<String>(arrayOf("This project", "Global (all projects)")) {
    var isGlobal: Boolean
        get() = selectedIndex == 1
        set(v) { selectedIndex = if (v) 1 else 0 }
}

/** Asks where to keep something, and for a name when [initial] is given. */
class ScopeDialog(project: Project, title: String, initial: String?) : DialogWrapper(project) {
    private val nameField = JBTextField(initial.orEmpty())
    private val withName = initial != null
    private val scope = ScopeBox()
    val chosenName get() = nameField.text.trim()
    val isGlobal get() = scope.isGlobal

    init {
        this.title = title
        init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder().apply {
        if (withName) addLabeledComponent("Name:", nameField)
        addLabeledComponent("Available in:", scope)
        addComponent(hint("Project items are saved in the .requestnest folder of the project."))
    }.panel.apply { preferredSize = JBUI.size(440, preferredSize.height) }

    override fun getPreferredFocusedComponent(): JComponent = if (withName) nameField else scope
    override fun doValidate() = if (withName && nameField.text.isBlank()) ValidationInfo("Enter a name", nameField) else null
}

/** Name, auth and variables of a collection or folder. */
class FolderDialog(private val project: Project, private val node: Node) : DialogWrapper(project) {
    private val nameField = JBTextField(node.name)
    private val auth = Json.copy(node.auth)
    private val variables = node.variables.map { it.copy() }.toMutableList()
    private val table = variableTable()

    init {
        title = "Edit \"${node.name}\""
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        add(FormBuilder.createFormBuilder().addLabeledComponent("Name:", nameField).panel, BorderLayout.NORTH)
        table.bind(variables)
        add(JBTabbedPane().apply {
            addTab("Auth", AuthPanel {}.apply { bind(auth, "Uses the auth of the folder above, if it has one.") })
            addTab("Variables", JPanel(BorderLayout()).apply {
                add(table.scroll(), BorderLayout.CENTER)
                add(hint("An environment variable with the same name comes first. $SECRET_HINT"), BorderLayout.SOUTH)
            })
        }, BorderLayout.CENTER)
        preferredSize = JBUI.size(620, 380)
    }

    override fun doValidate() = if (nameField.text.isBlank()) ValidationInfo("Enter a name", nameField) else null

    override fun doOKAction() {
        table.commit()
        syncSecrets(node.variables, variables)
        node.name = nameField.text.trim()
        node.auth = auth
        node.variables = variables
        Store.get(project).changed(Store.Change.TREE)
        super.doOKAction()
    }
}

/** Asks for a folder, and optionally a name. */
class SaveDialog(private val project: Project, initial: String?, private val exclude: Node? = null) : DialogWrapper(project) {
    private class Target(val node: Node?, val label: String)

    private val name = JBTextField(initial.orEmpty())
    private val withName = initial != null
    private val folder = ComboBox(buildList {
        fun visit(n: Node, prefix: String) {
            if (!n.isFolder || n === exclude) return
            add(Target(n, prefix + n.name))
            n.children.forEach { visit(it, "$prefix${n.name} / ") }
        }
        Store.get(project).let { s -> s.collections.forEach { visit(it, if (s.isGlobal(it)) "Global: " else "") } }
        if (exclude == null) add(Target(null, "New collection…"))
    }.toTypedArray())
    private val newName = JBTextField("My collection")
    private val scope = ScopeBox()

    init {
        title = if (withName) "Save Request" else "Move To"
        folder.renderer = SimpleListCellRenderer.create("") { it.label }
        folder.addActionListener { showNew() }
        showNew()
        init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder().apply {
        if (withName) addLabeledComponent("Name:", name)
        addLabeledComponent("Folder:", folder)
        if (exclude == null) addLabeledComponent("Collection name:", newName).addLabeledComponent("Available in:", scope)
    }.panel.apply { preferredSize = JBUI.size(420, preferredSize.height) }

    private fun showNew() {
        val new = folder.item?.node == null
        newName.isEnabled = new
        scope.isEnabled = new
    }

    override fun getPreferredFocusedComponent(): JComponent = if (withName) name else folder

    override fun doValidate(): ValidationInfo? = when {
        withName && name.text.isBlank() -> ValidationInfo("Enter a name", name)
        folder.item == null -> ValidationInfo("There is no folder to move to", folder)
        folder.item.node == null && newName.text.isBlank() -> ValidationInfo("Enter a name", newName)
        else -> null
    }

    fun ask(): Pair<Node, String>? {
        if (!showAndGet()) return null
        val target = folder.item.node ?: Node(name = newName.text.trim(), auth = Auth(AuthType.NONE)).also { Store.get(project).listFor(scope.isGlobal) += it }
        return target to name.text.trim()
    }
}

class CurlDialog(project: Project) : DialogWrapper(project) {
    private val field = CodeField(project, "sh")
    var spec: RequestSpec? = null
        private set

    init {
        title = "Import cURL"
        setOKButtonText("Import")
        CopyPasteManager.getInstance().getContents<String>(java.awt.datatransfer.DataFlavor.stringFlavor)?.takeIf(Curl::looksLike)?.let { field.show(it, "sh") }
        init()
    }

    override fun createCenterPanel(): JComponent = field.apply { preferredSize = JBUI.size(640, 260) }
    override fun getPreferredFocusedComponent(): JComponent = field

    override fun doOKAction() {
        try {
            spec = Curl.parse(field.text)
            super.doOKAction()
        } catch (e: IllegalArgumentException) {
            setErrorText(e.message, field)
        }
    }
}

class SnippetDialog(project: Project, private val request: Prepared) : DialogWrapper(project) {
    private val field = CodeField(project, "sh", viewer = true)
    private val language = ComboBox(Snippet.entries.toTypedArray())

    init {
        title = "Code"
        language.addActionListener { render() }
        render()
        init()
    }

    private fun render() = language.item.let { field.show(it.render(request), it.extension) }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 4)).apply {
            add(language)
            add(JButton("Copy", AllIcons.Actions.Copy).apply { addActionListener { CopyPasteManager.getInstance().setContents(StringSelection(field.text)) } })
        }, BorderLayout.NORTH)
        add(field, BorderLayout.CENTER)
        add(hint("Variables are filled in, so this can contain passwords and tokens."), BorderLayout.SOUTH)
        preferredSize = JBUI.size(720, 420)
    }

    override fun createActions() = arrayOf(okAction.apply { putValue(javax.swing.Action.NAME, "Close") })
}
