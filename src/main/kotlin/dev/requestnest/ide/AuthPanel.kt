package dev.requestnest.ide

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.requestnest.core.Auth
import dev.requestnest.core.AuthType
import java.awt.BorderLayout
import java.awt.CardLayout
import javax.swing.JPanel
import javax.swing.JPasswordField

class AuthPanel(private val onChange: () -> Unit) : JPanel(BorderLayout()) {
    private var auth = Auth()
    private var loading = false
    private val type = ComboBox(AuthType.entries.toTypedArray())
    private val token = JBTextField()
    private val user = JBTextField()
    private val password = JPasswordField()
    private val keyName = JBTextField()
    private val keyValue = JBTextField()
    private val inQuery = JBCheckBox("Send in the query string instead of a header")
    private val hint = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val cards = JPanel(CardLayout())

    init {
        border = JBUI.Borders.empty(10)
        token.emptyText.text = "Token, or a variable such as {{token}}"
        fun form(vararg rows: Pair<String, java.awt.Component>) = FormBuilder.createFormBuilder().apply {
            rows.forEach { (l, c) -> addLabeledComponent(l, c as javax.swing.JComponent) }
        }.addComponentFillVertically(JPanel(), 0).panel
        cards.add(FormBuilder.createFormBuilder().addComponent(hint).addComponentFillVertically(JPanel(), 0).panel, AuthType.INHERIT.name)
        cards.add(JPanel(), AuthType.NONE.name)
        cards.add(form("Token:" to token), AuthType.BEARER.name)
        cards.add(form("Username:" to user, "Password:" to password), AuthType.BASIC.name)
        cards.add(form("Name:" to keyName, "Value:" to keyValue, "" to inQuery), AuthType.API_KEY.name)
        add(FormBuilder.createFormBuilder().addLabeledComponent("Type:", type).panel, BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)
        type.addActionListener { store() }
        inQuery.addActionListener { store() }
        listOf(token, user, password, keyName, keyValue).forEach { it.onChange(::store) }
    }

    fun bind(a: Auth, inheritHint: String) {
        loading = true
        auth = a
        hint.text = inheritHint
        type.selectedItem = a.type
        token.text = a.token
        user.text = a.username
        password.text = a.password
        keyName.text = a.keyName
        keyValue.text = a.keyValue
        inQuery.isSelected = a.keyInQuery
        loading = false
        showCard()
    }

    private fun showCard() = (cards.layout as CardLayout).show(cards, auth.type.name)

    private fun store() {
        if (loading) return
        auth.type = type.selectedItem as AuthType
        auth.token = token.text
        auth.username = user.text
        auth.password = String(password.password)
        auth.keyName = keyName.text
        auth.keyValue = keyValue.text
        auth.keyInQuery = inQuery.isSelected
        showCard()
        onChange()
    }
}
