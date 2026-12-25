package dev.requestnest.ide

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import dev.requestnest.core.Node
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.util.concurrent.Future
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/** Sends every request of a folder in order and lists the results. */
class RunnerPanel(private val project: Project, private var folder: Node) : JPanel(BorderLayout()), Disposable {
    private class Row(val node: Node, var outcome: Outcome? = null)

    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply { isRootVisible = false; showsRootHandles = true }
    private val summary = JBLabel()
    private val button = JButton("Stop")
    @Volatile private var stopped = false
    private var task: Future<*>? = null

    init {
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(t: JTree, v: Any?, s: Boolean, e: Boolean, l: Boolean, r: Int, f: Boolean) {
                when (val o = (v as DefaultMutableTreeNode).userObject) {
                    is Row -> {
                        val out = o.outcome
                        val bad = out != null && failed(out)
                        icon = if (out == null) AllIcons.RunConfigurations.TestNotRan else if (bad) AllIcons.RunConfigurations.TestFailed else AllIcons.RunConfigurations.TestPassed
                        append(o.node.request!!.method + " ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.method(o.node.request!!.method)))
                        append(o.node.name)
                        out?.response?.let { append("   ${it.status}  ·  ${it.millis} ms", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                    }
                    is dev.requestnest.core.CheckResult -> {
                        icon = if (o.passed) AllIcons.RunConfigurations.TestPassed else AllIcons.RunConfigurations.TestFailed
                        append(o.description)
                        append("   ${o.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    is String -> append(o, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
        }
        add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(button); add(summary) }, BorderLayout.NORTH)
        add(JBScrollPane(tree).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        button.addActionListener { if (task != null) { stopped = true; task?.cancel(true) } else start() }
    }

    /** With checks, they decide. Without checks, a 4xx or 5xx answer counts as a failure. */
    private fun failed(o: Outcome) = o.response == null || if (o.checks.isEmpty()) o.response.status >= 400 else o.checks.any { !it.passed }

    fun start() {
        // The collection may have been read again from disk since the last run.
        Store.get(project).find(folder.id)?.let { folder = it }
        root.removeAllChildren()
        val rows = folder.walk().filter { !it.isFolder }.map { DefaultMutableTreeNode(Row(it)) }.toList()
        rows.forEach(root::add)
        model.reload()
        stopped = false
        button.text = "Stop"
        summarize(rows, running = true)
        val app = ApplicationManager.getApplication()
        task = app.executeOnPooledThread {
            for (tn in rows) {
                if (stopped) break
                val row = tn.userObject as Row
                var job: Job? = null
                // Built one at a time, so each request sees the variables that earlier ones saved.
                try {
                    app.invokeAndWait({ job = Job(project, row.node.name, row.node.request!!, Store.get(project).pathTo(row.node).dropLast(1)) }, ModalityState.any())
                    val (outcome, captured) = job!!.execute()
                    if (stopped) break
                    app.invokeAndWait({
                        val o = job!!.finish(outcome, captured)
                        row.outcome = o
                        o.error?.let { tn.add(DefaultMutableTreeNode(it.replace('\n', ' '))) }
                        o.checks.forEach { tn.add(DefaultMutableTreeNode(it)) }
                        o.notes.forEach { tn.add(DefaultMutableTreeNode(it)) }
                        model.nodeStructureChanged(tn)
                        if (failed(o)) tree.expandPath(javax.swing.tree.TreePath(tn.path))
                        summarize(rows, running = true)
                    }, ModalityState.any())
                } catch (e: Exception) {
                    if (stopped) break
                    throw e
                }
            }
            app.invokeLater({
                task = null
                button.text = "Run Again"
                summarize(rows, running = false)
            }, ModalityState.any())
        }
    }

    private fun summarize(rows: List<DefaultMutableTreeNode>, running: Boolean) {
        val done = rows.mapNotNull { (it.userObject as Row).outcome }
        val bad = done.count(::failed)
        summary.text = "${done.size} of ${rows.size} sent, ${done.size - bad} passed, $bad failed" + if (!running && done.size < rows.size) " (stopped)" else ""
        summary.foreground = if (bad > 0) Palette.bad else if (!running && done.isNotEmpty()) Palette.good else null
    }

    override fun dispose() {
        stopped = true
        task?.cancel(true)
    }

    companion object {
        fun run(project: Project, folder: Node) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW) ?: return
            val panel = RunnerPanel(project, folder)
            val content = ContentFactory.getInstance().createContent(panel, "Run: ${folder.name}", false)
            content.isCloseable = true
            content.setDisposer(panel)
            tw.contentManager.contents.filter { it.displayName == content.displayName }.forEach { tw.contentManager.removeContent(it, true) }
            tw.contentManager.addContent(content)
            tw.contentManager.setSelectedContent(content)
            tw.show()
            panel.start()
        }
    }
}
