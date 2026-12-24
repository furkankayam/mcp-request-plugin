package io.github.furkankayam.mcprequest.ui

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import io.github.furkankayam.mcprequest.core.AuthConfig
import io.github.furkankayam.mcprequest.core.AuthType
import io.github.furkankayam.mcprequest.core.OAuthTokens
import java.awt.BorderLayout
import java.awt.CardLayout
import java.text.DateFormat
import java.util.Date
import javax.swing.JButton
import javax.swing.JPanel

class AuthPanel(requestToken: () -> Unit) : JPanel(BorderLayout()) {
    private val type = ComboBox(AuthType.entries.toTypedArray())
    private val token = JBPasswordField()
    private val username = JBTextField()
    private val password = JBPasswordField()
    private val keyName = JBTextField()
    private val keyValue = JBPasswordField()
    private val keyPlace = ComboBox(arrayOf("Header", "Query Params"))
    private val clientId = JBTextField().apply { emptyText.text = "Leave empty to register automatically" }
    private val clientSecret = JBPasswordField()
    private val scope = JBTextField().apply { emptyText.text = "Optional" }
    private val tokenStatus = JBLabel()
    private val getToken = JButton("Get New Access Token").apply { addActionListener { requestToken() } }

    var tokens: OAuthTokens? = null
        set(value) {
            field = value
            tokenStatus.text = when {
                value == null -> "No access token yet"
                value.expiresAt == 0L -> "Access token available"
                value.isExpired() -> "Access token expired"
                else -> "Access token valid until " +
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(value.expiresAt))
            }
        }

    init {
        border = JBUI.Borders.empty(8)
        val cards = CardLayout()
        val details = JPanel(cards)
        details.add(form { addComponent(JBLabel("This request does not use any authorization.")) }, AuthType.NONE.name)
        details.add(form { addLabeledComponent("Token:", token) }, AuthType.BEARER.name)
        details.add(form {
            addLabeledComponent("Username:", username)
            addLabeledComponent("Password:", password)
        }, AuthType.BASIC.name)
        details.add(form {
            addLabeledComponent("Key:", keyName)
            addLabeledComponent("Value:", keyValue)
            addLabeledComponent("Add to:", keyPlace)
        }, AuthType.API_KEY.name)
        details.add(form {
            addLabeledComponent("Client ID:", clientId)
            addLabeledComponent("Client secret:", clientSecret)
            addLabeledComponent("Scope:", scope)
            addLabeledComponent("", tokenStatus)
            addLabeledComponent("", JPanel(BorderLayout()).apply { add(getToken, BorderLayout.WEST) })
        }, AuthType.OAUTH2.name)
        type.addActionListener { cards.show(details, (type.selectedItem as AuthType).name) }
        add(form { addLabeledComponent("Auth type:", type) }, BorderLayout.NORTH)
        add(details, BorderLayout.CENTER)
        tokens = null
    }

    private fun form(build: FormBuilder.() -> Unit): JPanel =
        FormBuilder.createFormBuilder().apply(build).addComponentFillVertically(JPanel(), 0).panel

    var config: AuthConfig
        get() = AuthConfig(
            type = type.selectedItem as AuthType,
            token = String(token.password),
            username = username.text,
            password = String(password.password),
            keyName = keyName.text,
            keyValue = String(keyValue.password),
            keyInQuery = keyPlace.selectedIndex == 1,
            clientId = clientId.text,
            clientSecret = String(clientSecret.password),
            scope = scope.text,
            oauth = tokens,
        )
        set(value) {
            type.selectedItem = value.type
            token.text = value.token
            username.text = value.username
            password.text = value.password
            keyName.text = value.keyName
            keyValue.text = value.keyValue
            keyPlace.selectedIndex = if (value.keyInQuery) 1 else 0
            clientId.text = value.clientId
            clientSecret.text = value.clientSecret
            scope.text = value.scope
            tokens = value.oauth
        }

    fun setBusy(busy: Boolean) {
        getToken.text = if (busy) "Cancel Authorization" else "Get New Access Token"
    }
}
