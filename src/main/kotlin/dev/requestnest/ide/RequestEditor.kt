package dev.requestnest.ide

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBSplitter
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.fields.ExtendableTextComponent
import com.intellij.ui.components.fields.ExtendableTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.requestnest.core.*
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.beans.PropertyChangeListener
import java.util.concurrent.Future
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities

object RequestFileType : FileType {
    override fun getName() = "RequestNestRequest"
    override fun getDescription() = "RequestNest request"
    override fun getDefaultExtension() = ""
    override fun getIcon(): Icon = Icons.ToolWindow
    override fun isBinary() = true
    override fun isReadOnly() = true
}

/** An open request tab. [node] is the stored request, or a draft that is not in any collection yet. */
class RequestFile(var node: Node) : LightVirtualFile(node.name.ifBlank { "Untitled" }, RequestFileType, "") {
    val spec get() = node.request!!

    companion object {
        fun open(project: Project, node: Node) {
            val m = FileEditorManager.getInstance(project)
            val file = m.openFiles.firstOrNull { it is RequestFile && it.node.id == node.id } ?: RequestFile(node)
            m.openFile(file, true)
        }

        fun draft(project: Project, spec: RequestSpec = RequestSpec(), name: String = "New request") =
            open(project, Node(kind = NodeKind.REQUEST, name = name, request = spec))

        /** Updates tab titles, and closes the tabs of removed requests. */
        fun refresh(project: Project, removed: Set<Node> = emptySet()) {
            val m = FileEditorManager.getInstance(project)
            for (f in m.openFiles.filterIsInstance<RequestFile>()) {
                if (removed.any { it.id == f.node.id }) m.closeFile(f) else {
                    if (f.name != f.node.name) f.rename(null, f.node.name.ifBlank { "Untitled" })
                    FileEditorManagerEx.getInstanceEx(project).updateFilePresentation(f)
                }
            }
        }
    }
}

class RequestEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is RequestFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = RequestEditor(project, file as RequestFile)
    override fun getEditorTypeId() = "requestnest-request"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

class RequestEditor(private val project: Project, private val file: RequestFile) : UserDataHolderBase(), FileEditor {
    private val store = Store.get(project)
    private val spec get() = file.spec
    private var loading = false
    private var running: Future<*>? = null

    private val breadcrumb = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val saveButton = JButton("Save to Collection…")
    private val method = ComboBox(METHODS.toTypedArray()).apply { isEditable = false }
    private val url = ExtendableTextField()
    private val send = JButton("Send")
    private val tabs = JBTabbedPane()

    private val params = RowTable(fieldCols(), { Field() }) { url.set(Urls.withQuery(spec.url, spec.params)); touched() }
    private val pathVars = RowTable(listOf(
        textCol<Field>("Name", { it.key }, { _, _ -> }, editable = { false }),
        textCol("Value", { it.value }, { f, v -> f.value = v }),
        textCol("Description", { it.description }, { f, v -> f.description = v }),
    ), null, ::touched)
    private val pathPanel = JPanel(BorderLayout())
    private val headers = RowTable(fieldCols(), { Field() }, ::touched)
    private val auth = AuthPanel(::touched)
    private val bodyMode = ComboBox(BodyMode.entries.toTypedArray())
    private val bodyCards = JPanel(CardLayout())
    private val bodyText = CodeField(project, "json")
    private val form = RowTable(fieldCols(), { Field() }, ::touched)
    private val multipart = RowTable(listOf(
        flagCol<Field>("", { it.enabled }, { f, v -> f.enabled = v }),
        textCol("Key", { it.key }, { f, v -> f.key = v }),
        Col("Type", { if (it.isFile) "File" else "Text" }, { f, v -> setPartType(f, v == "File") }, 90, choices = { listOf("Text", "File") }),
        textCol("Value", { it.value }, { f, v -> f.value = v }),
        textCol("Description", { it.description }, { f, v -> f.description = v }),
    ), { Field() }, ::touched)
    private val gqlQuery = CodeField(project, "graphql")
    private val gqlVars = CodeField(project, "json")
    private val filePath = ExtendableTextField()
    private val checks = RowTable(listOf(
        flagCol<Check>("", { it.enabled }, { c, v -> c.enabled = v }),
        Col("Check", { it.source }, { c, v -> c.source = v as Source }, 130, choices = { Source.entries }),
        textCol("Path or header", { it.path }, { c, v -> c.path = v }, editable = { it.source == Source.JSON || it.source == Source.HEADER }),
        Col("Condition", { it.op }, { c, v -> c.op = v as Op }, 150, choices = { Op.entries }),
        textCol("Expected", { it.expected }, { c, v -> c.expected = v }, editable = { it.op != Op.EXISTS }),
    ), { Check() }, ::touched)
    private val captures = RowTable(listOf(
        flagCol<Capture>("", { it.enabled }, { c, v -> c.enabled = v }),
        Col("Take from", { it.source }, { c, v -> c.source = v as Source }, 130, choices = { listOf(Source.JSON, Source.HEADER, Source.BODY) }),
        textCol("Path or header", { it.path }, { c, v -> c.path = v }, editable = { it.source != Source.BODY }),
        textCol("Save in variable", { it.variable }, { c, v -> c.variable = v }),
    ), { Capture() }, ::touched)
    private val scriptNote = JBLabel("This request came with Postman scripts. They are kept for export, but not run.", AllIcons.General.Information, JBLabel.LEFT)
    private val redirects = JBCheckBox("Follow redirects")
    private val verify = JBCheckBox("Verify SSL certificate")
    private val timeout = JSpinner(SpinnerNumberModel(60, 1, 3600, 5))
    private val response = ResponsePanel(project) { running?.cancel(true) }
    private val root = JPanel(BorderLayout())

    init {
        buildTop()
        buildTabs()
        load()
        if (spec.params.isEmpty() && spec.pathVars.isEmpty() && spec.body.mode != BodyMode.NONE) tabs.selectedIndex = 3
        store.subscribe(this) { if (it == Store.Change.TREE) follow() }
    }

    private fun <T : JComponent> T.shortcut(keys: String, text: String, run: () -> Unit) = apply {
        DumbAwareAction.create(text) { run() }.registerCustomShortcutSet(CustomShortcutSet.fromString(keys), root, this@RequestEditor)
    }

    private fun buildTop() {
        method.renderer = object : ColoredListCellRenderer<String>() {
            override fun customizeCellRenderer(l: JList<out String>, v: String?, i: Int, s: Boolean, f: Boolean) {
                append(v.orEmpty(), SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.method(v.orEmpty())))
            }
        }
        method.isSwingPopup = false
        url.emptyText.text = "Enter a URL, or paste a cURL command"
        // Keeps the line breaks of a pasted cURL command, which mark where it continues.
        url.document.putProperty("filterNewlines", false)
        val meta = if (SystemInfo.isMac) "meta" else "control"
        send.shortcut("$meta ENTER", "Send Request", ::send).toolTipText = "Send (${if (SystemInfo.isMac) "⌘" else "Ctrl+"}Enter)"
        send.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
        send.addActionListener { if (running != null) running?.cancel(true) else send() }
        url.addActionListener { send() }
        saveButton.addActionListener { saveDraft() }
        val code = JButton("Code").apply { toolTipText = "Show this request as cURL, Java, Kotlin, Python or JavaScript"; addActionListener { showCode() } }

        val place = JPanel(BorderLayout()).apply {
            add(breadcrumb, BorderLayout.CENTER)
            add(JPanel(BorderLayout(JBUI.scale(6), 0)).apply { add(saveButton, BorderLayout.CENTER); add(EnvironmentBox(project, this@RequestEditor), BorderLayout.EAST) }, BorderLayout.EAST)
            border = JBUI.Borders.emptyBottom(6)
        }
        val line = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            add(method, BorderLayout.WEST)
            add(url, BorderLayout.CENTER)
            add(JPanel(BorderLayout(JBUI.scale(4), 0)).apply { add(send, BorderLayout.CENTER); add(code, BorderLayout.EAST) }, BorderLayout.EAST)
        }
        root.add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8, 10)
            add(place, BorderLayout.NORTH)
            add(line, BorderLayout.CENTER)
        }, BorderLayout.NORTH)

        method.addActionListener { if (!loading) { spec.method = method.item; touched(Store.Change.TREE) } }
        url.onChange { if (!loading) urlEdited() }
    }

    private fun buildTabs() {
        pathPanel.add(TitledSeparator("Path variables").apply { border = JBUI.Borders.empty(4, 8) }, BorderLayout.NORTH)
        pathPanel.add(pathVars.scroll().apply { preferredSize = JBUI.size(100, 100) }, BorderLayout.CENTER)
        tabs.addTab("Params", JPanel(BorderLayout()).apply { add(params.scroll(), BorderLayout.CENTER); add(pathPanel, BorderLayout.SOUTH) })
        tabs.addTab("Auth", auth)
        tabs.addTab("Headers", headers.scroll())

        val graphql = OnePixelSplitter(false, 0.65f).apply {
            firstComponent = titled("Query", gqlQuery)
            secondComponent = titled("Variables (JSON)", gqlVars)
        }
        filePath.addExtension(ExtendableTextComponent.Extension.create(AllIcons.General.OpenDisk, "Choose File") { chooseFile { filePath.text = it } })
        bodyCards.add(JPanel(), "none")
        bodyCards.add(bodyText, "text")
        bodyCards.add(form.scroll(), "form")
        bodyCards.add(multipart.scroll(), "multipart")
        bodyCards.add(graphql, "graphql")
        bodyCards.add(FormBuilder.createFormBuilder().addLabeledComponent("File:", filePath).addComponentFillVertically(JPanel(), 0).panel.apply { border = JBUI.Borders.empty(10) }, "file")
        val formatButton = JButton("Format").apply { toolTipText = "Indent the JSON"; addActionListener { formatBody() } }
        bodyMode.addActionListener { formatButton.isVisible = bodyMode.item == BodyMode.JSON; if (!loading) { spec.body.mode = bodyMode.item; touched() }; showBodyCard() }
        tabs.addTab("Body", JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(bodyMode); add(formatButton) }, BorderLayout.NORTH)
            add(bodyCards, BorderLayout.CENTER)
        })

        scriptNote.border = JBUI.Borders.empty(6, 10)
        tabs.addTab("Checks", JPanel(BorderLayout()).apply {
            add(scriptNote, BorderLayout.NORTH)
            add(OnePixelSplitter(true, 0.55f).apply {
                firstComponent = titled("Check the response", checks.scroll())
                secondComponent = titled("Save values for later requests", captures.scroll())
            }, BorderLayout.CENTER)
        })
        tabs.addTab("Settings", FormBuilder.createFormBuilder().addComponent(redirects).addComponent(verify)
            .addLabeledComponent("Timeout (seconds):", JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(timeout) })
            .addComponentFillVertically(JPanel(), 0).panel.apply { border = JBUI.Borders.empty(10) })

        fun CodeField.store(f: (String) -> Unit) = document.addDocumentListener(object : com.intellij.openapi.editor.event.DocumentListener {
            override fun documentChanged(e: com.intellij.openapi.editor.event.DocumentEvent) { if (!loading) { f(e.document.text); touched() } }
        }, this@RequestEditor)
        bodyText.store { spec.body.text = it }
        gqlQuery.store { spec.body.graphqlQuery = it }
        gqlVars.store { spec.body.graphqlVariables = it }
        filePath.onChange { if (!loading) { spec.body.filePath = filePath.text; touched() } }
        redirects.addActionListener { spec.followRedirects = redirects.isSelected; touched() }
        verify.addActionListener { spec.verifySsl = verify.isSelected; touched() }
        timeout.addChangeListener { if (!loading) { spec.timeoutSeconds = timeout.value as Int; touched() } }

        root.add(JBSplitter(true, "requestnest.request.split", 0.42f).apply { firstComponent = tabs; secondComponent = response }, BorderLayout.CENTER)
    }

    private fun titled(title: String, c: JComponent) = JPanel(BorderLayout()).apply {
        add(JBLabel(title).apply { border = JBUI.Borders.empty(6, 10); foreground = UIUtil.getContextHelpForeground() }, BorderLayout.NORTH)
        add(c, BorderLayout.CENTER)
    }

    private fun load() {
        loading = true
        val s = spec
        if (s.method !in METHODS) method.addItem(s.method)
        method.selectedItem = s.method
        url.text = s.url
        params.bind(s.params)
        pathVars.bind(s.pathVars)
        headers.bind(s.headers)
        bodyMode.selectedItem = s.body.mode
        bodyText.show(s.body.text, if (s.body.mode == BodyMode.XML) "xml" else "json")
        form.bind(s.body.form)
        multipart.bind(s.body.multipart)
        gqlQuery.show(s.body.graphqlQuery, "graphql")
        gqlVars.show(s.body.graphqlVariables, "json")
        filePath.text = s.body.filePath
        checks.bind(s.checks)
        captures.bind(s.captures)
        scriptNote.isVisible = s.postmanEvents != null
        redirects.isSelected = s.followRedirects
        verify.isSelected = s.verifySsl
        timeout.value = s.timeoutSeconds.coerceIn(1, 3600)
        loading = false
        showBodyCard()
        showLocation()
        titles()
    }

    /** After a reload from disk the same request is a new object. */
    private fun follow() {
        val current = store.find(file.node.id)
        if (current?.request != null && current !== file.node) {
            file.node = current
            load()
            RequestFile.refresh(project)
        } else showLocation()
    }

    private fun showLocation() {
        val path = store.pathTo(file.node)
        saveButton.isVisible = path.isEmpty()
        breadcrumb.text = if (path.isEmpty()) "Not saved in a collection" else (if (store.isGlobal(path[0])) "Global  /  " else "") + path.joinToString("  /  ") { it.name }
        val parent = path.dropLast(1).asReversed().firstOrNull { it.auth.type != AuthType.INHERIT }
        auth.bind(spec.auth, if (parent == null) "No parent folder sets an auth method, so none is sent." else "Uses ${parent.auth.type.label.lowercase()} from \"${parent.name}\".")
    }

    private fun showBodyCard() {
        val mode = bodyMode.item
        (bodyCards.layout as CardLayout).show(bodyCards, when (mode) {
            BodyMode.JSON, BodyMode.TEXT, BodyMode.XML -> "text"
            else -> mode.name.lowercase()
        })
        val ext = when (mode) { BodyMode.XML -> "xml"; BodyMode.TEXT -> "txt"; else -> "json" }
        if (bodyText.fileType != fileType(ext)) bodyText.fileType = fileType(ext)
    }

    private fun titles() {
        fun set(i: Int, name: String, n: Int) = tabs.setTitleAt(i, if (n > 0) "$name ($n)" else name)
        set(0, "Params", spec.params.count { it.enabled } + spec.pathVars.size)
        set(2, "Headers", spec.headers.count { it.enabled })
        tabs.setTitleAt(3, if (spec.body.mode == BodyMode.NONE) "Body" else "Body •")
        set(4, "Checks", spec.checks.size + spec.captures.size)
        pathPanel.isVisible = spec.pathVars.isNotEmpty()
    }

    private fun touched() = touched(null)

    private fun touched(what: Store.Change?) {
        if (loading) return
        titles()
        store.changed(what)
    }

    private fun JBTextField.set(value: String) {
        if (text == value) return
        val was = loading
        loading = true
        text = value
        loading = was
        spec.url = value
        syncPath()
    }

    private fun syncPath() {
        if (Urls.pathVarNames(spec.url) != spec.pathVars.map { it.key }) {
            spec.pathVars = Urls.syncPathVars(spec.url, spec.pathVars)
            pathVars.bind(spec.pathVars)
        }
    }

    private fun urlEdited() {
        val t = url.text
        if (Curl.looksLike(t)) return SwingUtilities.invokeLater { replaceWithCurl(url.text) }
        if ('\n' in t || '\r' in t) return SwingUtilities.invokeLater { url.text = url.text.replace(Regex("[\\r\\n]+"), "").trim() }
        spec.url = t
        spec.params = Urls.syncParams(t, spec.params)
        params.bind(spec.params)
        syncPath()
        touched()
    }

    private fun replaceWithCurl(text: String) {
        // Typing "curl " by hand arrives here too; wait until there is something to read.
        val parsed = runCatching { Curl.parse(text) }.getOrNull()?.takeIf { it.url.contains('.') || it.url.contains(':') || "{{" in it.url } ?: return
        file.node.request = parsed
        load()
        store.changed(Store.Change.TREE)
    }

    private fun setPartType(f: Field, isFile: Boolean) {
        f.isFile = isFile
        if (isFile && f.value.isBlank()) SwingUtilities.invokeLater { chooseFile { f.value = it; multipart.table.repaint(); touched() } }
    }

    private fun chooseFile(use: (String) -> Unit) {
        FileChooser.chooseFile(FileChooserDescriptorFactory.singleFile(), project, null) { use(it.path) }
    }

    private fun formatBody() {
        if (JsonPath.parse(bodyText.text) != null) bodyText.text = Json.pretty(bodyText.text)
    }

    private fun commit() = listOf(params, pathVars, headers, form, multipart, checks, captures).forEach { it.commit() }

    fun send() {
        if (running != null) return
        commit()
        response.waiting()
        send.text = "Cancel"
        val parents = store.pathTo(file.node).dropLast(1)
        running = Job(project, file.node.name, spec, parents).start { outcome ->
            running = null
            send.text = "Send"
            response.show(outcome)
        }
    }

    private fun saveDraft() {
        commit()
        val target = SaveDialog(project, file.node.name).ask() ?: return
        file.node.name = target.second
        target.first.children += file.node
        store.changed(Store.Change.TREE)
        RequestFile.refresh(project)
    }

    private fun showCode() {
        commit()
        val parents = store.pathTo(file.node).dropLast(1)
        try {
            SnippetDialog(project, RequestBuilder.prepare(spec, store.effectiveAuth(spec, parents), store.resolver(parents))).show()
        } catch (e: IllegalArgumentException) {
            com.intellij.openapi.ui.Messages.showErrorDialog(project, e.message, "RequestNest")
        }
    }

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent = url
    override fun getName() = "Request"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(l: PropertyChangeListener) {}
    override fun removePropertyChangeListener(l: PropertyChangeListener) {}
    override fun dispose() { running?.cancel(true) }

    companion object {
        private fun fieldCols() = listOf(
            flagCol<Field>("", { it.enabled }, { f, v -> f.enabled = v }),
            textCol("Key", { it.key }, { f, v -> f.key = v }),
            textCol("Value", { it.value }, { f, v -> f.value = v }),
            textCol("Description", { it.description }, { f, v -> f.description = v }),
        )
    }
}
