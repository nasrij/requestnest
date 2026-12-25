package dev.requestnest.ide

import com.intellij.icons.AllIcons
import com.intellij.json.JsonFileType
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.EditorTextField
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.requestnest.core.Environment
import java.awt.Color
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.DefaultCellEditor
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellEditor
import javax.swing.text.JTextComponent

object Palette {
    private val methods = mapOf(
        "GET" to JBColor(0x1A7F8E, 0x56B6C2), "POST" to JBColor(0x7A4FC9, 0xB392F0), "PUT" to JBColor(0x2F6FDE, 0x79A8FF),
        "PATCH" to JBColor(0xB0418A, 0xE58AC8), "DELETE" to JBColor(0xC2384A, 0xF27A86),
    )

    fun method(m: String): Color = methods[m] ?: JBColor.GRAY

    val good: Color = JBColor(0x2B7D46, 0x6CC58A)
    val bad: Color = JBColor(0xC2384A, 0xF27A86)

    fun status(code: Int): Color = when (code) {
        in 200..299 -> good
        in 300..399 -> JBColor(0x2F6FDE, 0x79A8FF)
        else -> bad
    }
}

val METHODS = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")

fun JTextComponent.onChange(f: () -> Unit) = document.addDocumentListener(object : DocumentAdapter() {
    override fun textChanged(e: DocumentEvent) = f()
})

fun fileType(extension: String): FileType =
    if (extension == "json") JsonFileType.INSTANCE
    else FileTypeManager.getInstance().getFileTypeByExtension(extension).let { if (it.isBinary) PlainTextFileType.INSTANCE else it }

/** Multi-line code editor with line numbers and highlighting. */
class CodeField(project: Project?, extension: String, viewer: Boolean = false) :
    EditorTextField(EditorFactory.getInstance().createDocument(""), project, fileType(extension), viewer, false) {
    init {
        addSettingsProvider { e: EditorEx ->
            e.settings.isLineNumbersShown = true
            e.settings.isFoldingOutlineShown = true
            e.settings.isUseSoftWraps = viewer
            e.setVerticalScrollbarVisible(true)
            e.setHorizontalScrollbarVisible(true)
            e.colorsScheme = EditorColorsManager.getInstance().globalScheme
            e.backgroundColor = EditorColorsManager.getInstance().globalScheme.defaultBackground
            e.setBorder(JBUI.Borders.empty())
        }
    }

    fun show(content: String, extension: String) {
        val type = fileType(extension)
        if (fileType != type) fileType = type
        text = StringUtil.convertLineSeparators(content)
        setCaretPosition(0)
    }
}

/** A column of [RowTable]. With [choices] it is a drop-down list. */
class Col<T>(
    val title: String,
    val get: (T) -> Any?,
    val set: ((T, Any?) -> Unit)? = null,
    val width: Int? = null,
    val choices: ((T) -> List<Any>)? = null,
    val editable: (T) -> Boolean = { true },
    val masked: (T) -> Boolean = { false },
)

fun <T> textCol(title: String, get: (T) -> String, set: (T, String) -> Unit, width: Int? = null, masked: (T) -> Boolean = { false }, editable: (T) -> Boolean = { true }) =
    Col<T>(title, get, { r, v -> set(r, v?.toString().orEmpty()) }, width, masked = masked, editable = editable)

fun <T> flagCol(title: String, get: (T) -> Boolean, set: (T, Boolean) -> Unit) =
    Col<T>(title, get, { r, v -> set(r, v == true) }, if (title.isEmpty()) 30 else 60)

/** Editable rows with an empty last row: typing there adds a row. [create] is null for a fixed set of rows. */
class RowTable<T : Any>(private val cols: List<Col<T>>, private val create: (() -> T)?, private val onChange: () -> Unit) {
    var rows: MutableList<T> = mutableListOf()
        private set
    private var draft: T? = create?.invoke()

    private val model = object : AbstractTableModel() {
        override fun getRowCount() = rows.size + if (draft != null) 1 else 0
        override fun getColumnCount() = cols.size + if (create != null) 1 else 0
        override fun getColumnName(c: Int) = cols.getOrNull(c)?.title.orEmpty()
        override fun getColumnClass(c: Int): Class<*> = cols.getOrNull(c)?.let { col -> draft?.let { col.get(it) } }?.takeIf { it is Boolean }?.javaClass ?: Any::class.java
        override fun isCellEditable(r: Int, c: Int) = cols.getOrNull(c)?.let { it.set != null && it.editable(row(r)) && !(isDraft(r) && getColumnClass(c) == Boolean::class.javaObjectType) } ?: false
        override fun getValueAt(r: Int, c: Int): Any? = cols.getOrNull(c)?.get?.invoke(row(r))
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val target = row(r)
            if (cols[c].get(target) == v) return
            cols[c].set!!(target, v)
            if (isDraft(r)) {
                rows.add(target)
                draft = create?.invoke()
                fireTableRowsInserted(rows.size, rows.size)
            }
            fireTableRowsUpdated(r, r)
            onChange()
        }
    }

    private fun row(r: Int): T = if (r < rows.size) rows[r] else draft!!
    private fun isDraft(r: Int) = r >= rows.size

    val table = object : JBTable(model) {
        override fun getCellEditor(r: Int, c: Int): TableCellEditor {
            val choices = cols.getOrNull(c)?.choices ?: return super.getCellEditor(r, c)
            return DefaultCellEditor(ComboBox(choices(row(r)).toTypedArray()))
        }
    }

    init {
        table.putClientProperty("terminateEditOnFocusLost", true)
        table.setShowGrid(true)
        table.gridColor = JBColor.border()
        table.rowHeight = JBUI.scale(26)
        table.tableHeader.reorderingAllowed = false
        table.emptyText.text = "Nothing here"
        cols.forEachIndexed { i, c ->
            val tc = table.columnModel.getColumn(i)
            c.width?.let { w ->
                tc.preferredWidth = JBUI.scale(w)
                if (w <= 160) tc.maxWidth = JBUI.scale(w)
            }
            if (c.title.isNotEmpty() && c.title != "Secret") tc.cellRenderer = object : ColoredTableCellRenderer() {
                override fun customizeCellRenderer(t: JTable, v: Any?, sel: Boolean, focus: Boolean, r: Int, col: Int) {
                    val text = v?.toString().orEmpty()
                    when {
                        isDraft(r) && text.isEmpty() -> append(c.title, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        !c.editable(row(r)) -> append(text, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        c.masked(row(r)) -> append("•".repeat(minOf(text.length, 12)))
                        else -> append(text, if (isDraft(r)) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    }
                }
            }
        }
        if (create != null) {
            table.columnModel.getColumn(cols.size).apply {
                maxWidth = JBUI.scale(30)
                cellRenderer = object : ColoredTableCellRenderer() {
                    override fun customizeCellRenderer(t: JTable, v: Any?, sel: Boolean, focus: Boolean, r: Int, col: Int) {
                        if (!isDraft(r)) { icon = AllIcons.Actions.Close; toolTipText = "Remove row" }
                    }
                }
            }
            table.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (table.columnAtPoint(e.point) == cols.size) remove(table.rowAtPoint(e.point))
                }
            })
            table.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "requestnest.remove")
            table.actionMap.put("requestnest.remove", object : AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent?) = remove(table.selectedRow)
            })
        }
    }

    private fun remove(r: Int) {
        if (r !in rows.indices) return
        table.cellEditor?.cancelCellEditing()
        rows.removeAt(r)
        model.fireTableRowsDeleted(r, r)
        onChange()
    }

    /** Shows and edits [list] in place. */
    fun bind(list: MutableList<T>) {
        table.cellEditor?.cancelCellEditing()
        rows = list
        draft = create?.invoke()
        model.fireTableDataChanged()
    }

    fun commit() {
        table.cellEditor?.stopCellEditing()
    }

    fun scroll() = JBScrollPane(table).apply { border = JBUI.Borders.empty() }
}

/** Environment selector that follows the store. */
class EnvironmentBox(project: Project, parent: Disposable) : ComboBox<Environment?>() {
    private val store = Store.get(project)
    private var updating = false

    init {
        renderer = SimpleListCellRenderer.create("No environment") { e -> e?.let { if (store.isGlobal(it)) "${it.name} (global)" else it.name } }
        toolTipText = "Active environment"
        refresh()
        addActionListener {
            if (!updating) {
                store.local.activeEnvironment = (selectedItem as? Environment)?.id
                store.changed(Store.Change.ENVIRONMENTS)
            }
        }
        store.subscribe(parent) { if (it == Store.Change.ENVIRONMENTS) refresh() }
    }

    private fun refresh() {
        updating = true
        removeAllItems()
        addItem(null)
        store.environments.forEach { addItem(it) }
        selectedItem = store.activeEnvironment
        updating = false
    }
}
