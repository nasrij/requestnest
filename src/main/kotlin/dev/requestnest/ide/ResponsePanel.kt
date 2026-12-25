package dev.requestnest.ide

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.requestnest.core.CheckResult
import dev.requestnest.core.Json
import dev.requestnest.core.Response
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import javax.swing.DefaultListModel
import javax.swing.ImageIcon
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.table.DefaultTableModel

class ResponsePanel(private val project: Project, private val onCancel: () -> Unit) : JPanel(CardLayout()) {
    private val message = JBLabel("", SwingConstants.CENTER)
    private val status = JBLabel()
    private val facts = JBLabel()
    private val notes = JBLabel()
    private val body = CodeField(project, "json", viewer = true)
    private val image = JBLabel("", SwingConstants.CENTER)
    private val bodyCards = JPanel(CardLayout())
    private val headers = readOnlyTable()
    private val sent = readOnlyTable()
    private val checksModel = DefaultListModel<CheckResult>()
    private val tabs = JBTabbedPane()
    private var pretty = true
    private var response: Response? = null

    init {
        val checks = JBList(checksModel).apply {
            emptyText.text = "No checks. Add them in the Checks tab of the request."
            cellRenderer = object : ColoredListCellRenderer<CheckResult>() {
                override fun customizeCellRenderer(l: JList<out CheckResult>, v: CheckResult, i: Int, s: Boolean, f: Boolean) {
                    icon = if (v.passed) AllIcons.RunConfigurations.TestPassed else AllIcons.RunConfigurations.TestFailed
                    append(v.description)
                    append("   ${v.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
        }
        bodyCards.add(body, "text")
        bodyCards.add(JBScrollPane(image), "image")
        val bodyTab = JPanel(BorderLayout()).apply {
            add(bodyCards, BorderLayout.CENTER)
            add(toolbar(), BorderLayout.WEST)
        }
        tabs.addTab("Body", bodyTab)
        tabs.addTab("Headers", JBScrollPane(headers))
        tabs.addTab("Checks", JBScrollPane(checks))
        tabs.addTab("Sent", JBScrollPane(sent))

        val line = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), JBUI.scale(4))).apply {
            status.font = JBUI.Fonts.label().asBold()
            facts.foreground = UIUtil.getContextHelpForeground()
            add(status)
            add(facts)
        }
        notes.icon = AllIcons.General.Information
        notes.border = JBUI.Borders.empty(0, 10, 4, 10)
        val result = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply { add(line, BorderLayout.NORTH); add(notes, BorderLayout.SOUTH) }, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
        }
        message.foreground = UIUtil.getContextHelpForeground()
        val waiting = JPanel(java.awt.GridBagLayout()).apply {
            add(JPanel(FlowLayout()).apply {
                add(JBLabel("Sending…", com.intellij.ui.AnimatedIcon.Default(), SwingConstants.LEFT))
                add(javax.swing.JButton("Cancel").apply { addActionListener { onCancel() } })
            })
        }
        add(message, "message")
        add(waiting, "waiting")
        add(result, "result")
        text("Send the request to see the response here.")
    }

    private fun card(name: String) = (layout as CardLayout).show(this, name)

    private fun text(s: String) {
        message.text = "<html><div style='text-align:center'>${StringUtil.escapeXmlEntities(s).replace("\n", "<br>")}</div></html>"
        card("message")
    }

    fun waiting() = card("waiting")

    fun show(o: Outcome) {
        val r = o.response
        response = r
        if (r == null) {
            message.icon = AllIcons.General.Error
            return text(o.error ?: "Failed.")
        }
        message.icon = null
        status.text = "${r.status} ${REASONS[r.status].orEmpty()}".trim()
        status.foreground = Palette.status(r.status)
        val size = StringUtil.formatFileSize(r.body.size.toLong())
        facts.text = listOfNotNull(
            "${r.millis} ms", size, r.httpVersion,
            r.redirects.size.takeIf { it > 0 }?.let { "$it redirect${if (it > 1) "s" else ""}" },
        ).joinToString("  ·  ")
        facts.toolTipText = r.url
        notes.isVisible = o.notes.isNotEmpty()
        notes.text = "<html>${o.notes.joinToString("<br>") { StringUtil.escapeXmlEntities(it) }}</html>"
        fill(headers, r.headers)
        fill(sent, listOf("URL" to r.url) + r.sentHeaders)
        checksModel.clear()
        o.checks.forEach(checksModel::addElement)
        tabs.setTitleAt(1, "Headers (${r.headers.size})")
        tabs.setTitleAt(2, if (o.checks.isEmpty()) "Checks" else "Checks (${o.checks.count { it.passed }}/${o.checks.size})")
        tabs.setForegroundAt(2, if (o.checks.any { !it.passed }) Palette.bad else null)
        showBody()
        card("result")
    }

    private fun showBody() {
        val r = response ?: return
        val icon = if (r.contentType.startsWith("image/") && "svg" !in r.contentType) ImageIcon(r.body).takeIf { it.iconWidth > 0 } else null
        image.icon = icon
        (bodyCards.layout as CardLayout).show(bodyCards, if (icon != null) "image" else "text")
        if (icon != null) return
        val ext = extension(r)
        when {
            r.body.isEmpty() -> body.show("", "txt")
            r.isBinary -> body.show("Binary data, ${StringUtil.formatFileSize(r.body.size.toLong())}. Use Save to file.", "txt")
            r.body.size > LARGE -> body.show(
                r.text.take(LARGE) + "\n\n… cut at ${StringUtil.formatFileSize(LARGE.toLong())}. Use Save to file for everything.", "txt",
            )
            else -> body.show(if (pretty && ext == "json") Json.pretty(r.text) else r.text, ext)
        }
    }

    private fun extension(r: Response): String {
        val t = r.contentType
        val start = r.text.trimStart().take(1)
        return when {
            "json" in t || (("text/plain" == t || t.isEmpty()) && start in setOf("{", "[")) -> "json"
            "html" in t -> "html"
            "xml" in t -> "xml"
            "javascript" in t -> "js"
            "css" in t -> "css"
            else -> "txt"
        }
    }

    private fun toolbar() = ActionManager.getInstance().createActionToolbar("RequestNestResponse", DefaultActionGroup(
        object : ToggleAction("Format JSON", "Indent JSON responses", AllIcons.Json.Object), com.intellij.openapi.project.DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = pretty
            override fun setSelected(e: AnActionEvent, on: Boolean) { pretty = on; showBody() }
        },
        DumbAwareAction.create("Copy Body", AllIcons.Actions.Copy) {
            response?.let { CopyPasteManager.getInstance().setContents(StringSelection(it.text)) }
        },
        DumbAwareAction.create("Save to File…", AllIcons.Actions.MenuSaveall) { save() },
    ), false).apply { targetComponent = this@ResponsePanel }.component

    private fun save() {
        val r = response ?: return
        val name = r.url.substringBefore('?').substringAfterLast('/').ifBlank { "response" }.let {
            if ('.' in it) it else "$it.${if (r.isBinary) "bin" else extension(r)}"
        }.replace(Regex("[^\\w.-]"), "_")
        val target = FileChooserFactory.getInstance().createSaveFileDialog(FileSaverDescriptor("Save Response", ""), project).save(name) ?: return
        try {
            Files.write(target.file.toPath(), r.body)
        } catch (e: java.io.IOException) {
            Messages.showErrorDialog(project, "Could not save the file: ${e.message}", "RequestNest")
        }
    }

    private fun readOnlyTable() = JBTable(object : DefaultTableModel(arrayOf("Name", "Value"), 0) {
        override fun isCellEditable(r: Int, c: Int) = false
    }).apply { setShowGrid(false); columnModel.getColumn(1).preferredWidth = JBUI.scale(500) }

    private fun fill(t: JBTable, rows: List<Pair<String, String>>) = (t.model as DefaultTableModel).let { m ->
        m.rowCount = 0
        rows.forEach { m.addRow(arrayOf(it.first, it.second)) }
    }

    companion object {
        private const val LARGE = 3 * 1024 * 1024
        val REASONS = mapOf(
            200 to "OK", 201 to "Created", 202 to "Accepted", 204 to "No Content", 206 to "Partial Content", 301 to "Moved Permanently",
            302 to "Found", 303 to "See Other", 304 to "Not Modified", 307 to "Temporary Redirect", 308 to "Permanent Redirect",
            400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed",
            406 to "Not Acceptable", 408 to "Request Timeout", 409 to "Conflict", 410 to "Gone", 413 to "Content Too Large",
            415 to "Unsupported Media Type", 422 to "Unprocessable Content", 429 to "Too Many Requests", 500 to "Internal Server Error",
            501 to "Not Implemented", 502 to "Bad Gateway", 503 to "Service Unavailable", 504 to "Gateway Timeout",
        )
    }
}
