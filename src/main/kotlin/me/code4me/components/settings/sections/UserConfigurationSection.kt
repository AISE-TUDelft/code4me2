package me.code4me.components.settings.sections

import com.intellij.ide.DataManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.api.generated.infrastructure.ServerException
import me.code4me.api.generated.model.UpdateUser
import me.code4me.components.settings.fields.StateValueField
import me.code4me.services.app.AppService
import me.code4me.services.app.AuthenticationChangedException
import me.code4me.services.app.DataErasureException
import me.code4me.services.app.ErasedDataCounts
import me.code4me.services.app.accountDeletionRefusal
import me.code4me.services.app.getAppService
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.CredentialStoreBusyException
import me.code4me.services.state.AuthState
import me.code4me.services.state.LoginExpiredTexts
import me.code4me.settings.Code4MeConfigurable
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Component.LEFT_ALIGNMENT
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.Insets
import java.awt.RenderingHints
import java.io.IOException
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.border.AbstractBorder

/** The profile the server returned for the signed-in user. */
internal data class FetchedProfile(
    val name: String,
    val email: String,
    val verified: Boolean?,
)

/**
 * Opening the user page fetches the profile and stores it. A failure never removes the sign-in
 * (issue 25): an HTTP 401 marks the stored login expired ([AuthSettings.withStoredLogin]), and the
 * Code4Me page then offers the sign-in form; a network error, a timeout or a 5xx leaves the sign-in
 * and the stored profile as they were. A credential store that is busy on the UI thread
 * ([CredentialStoreBusyException]) is not a failure of the sign-in either (issue 24).
 */
internal fun refreshProfileOnOpen(
    authState: AuthSettings,
    fetchProfile: () -> FetchedProfile,
) {
    try {
        val profile = authState.withStoredLogin { fetchProfile() }
        authState.setUserName(profile.name)
        authState.setUserEmail(profile.email)
        authState.setVerified(profile.verified)
    } catch (_: CredentialStoreBusyException) {
        // Logged (as a warning) by the setter; the next opening stores the profile.
    } catch (e: Exception) {
        PROFILE_LOG.warn("The Code4Me profile could not be refreshed; the sign-in is kept: ${e.message}")
    }
}

private val PROFILE_LOG = com.intellij.openapi.diagnostic.Logger.getInstance(UserSection::class.java)

/**
 * The profile dialog's save: [update] (`AppService.updateUser`) sends [updateUser] and stores the
 * new name and e-mail once the server accepted them; they are not stored a second time here, which
 * kept the UI thread waiting up to three times the busy-store bound (issue 26, Gemini L4).
 */
internal fun saveProfileEdit(
    updateUser: UpdateUser,
    update: (UpdateUser) -> Unit,
) {
    update(updateUser)
}

/** Runs a store call from a UI action; a busy credential store (issue 24) skips it, the action goes on. */
internal fun storeIfNotBusy(store: () -> Unit) {
    try {
        store()
    } catch (_: CredentialStoreBusyException) {
        // Logged (as a warning) where it was thrown; nothing was stored, nothing else changes.
    }
}

/**
 * Settings section for user profile management.
 *
 * This section provides comprehensive user account management including:
 * - User profile information display and modification
 * - Email verification status and controls
 * - Opting out of data collection and erasing the collected data
 * - Account deletion functionality
 * - Sign out functionality
 * - Integration with ChatPanel overlay updates
 *
 * The section is only displayed when the user is authenticated.
 *
 * @since 1.0.0
 */
class UserSection(
    private val onBackToConfiguration: (() -> Unit)? = null,
) : SettingsSection {
    companion object {
        private val LOG = thisLogger()

        // UI Constants
        private const val FORM_PADDING = 20
        private const val SECTION_SPACING = 16
        private const val CARD_PADDING = 16
        private const val BUTTON_HEIGHT = 32
    }

    private var userNameLabelRef: JLabel? = null
    private var userEmailLabelRef: JLabel? = null
    private var verificationCardRef: JPanel? = null

    // Button styling enum
    private enum class ButtonType { PRIMARY, SECONDARY, DANGER }

    private val configurationButton =
        JButton("Manage configuration").apply {
            toolTipText = "Go to module & preferences configuration"
            addActionListener { navigateToConfiguration() }
            putClientProperty("JButton.buttonType", "link")
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
        }

    // Services
    private val appService = service<AppService>()
    private val authState = service<AuthState>().state

    // ================= UI COMPONENTS =================

    /**
     * Title label for user information section.
     */
    private val userInfoTitleLabel =
        JBLabel("User Profile").apply {
            font = font.deriveFont(font.style or Font.BOLD, 16f)
            border = JBUI.Borders.emptyBottom(8)
        }

    /**
     * Sign out button for user authentication management.
     */
    private val signOutButton =
        createStyledButton("Sign Out", ButtonType.SECONDARY).apply {
            toolTipText = "Sign out of your Code4Me account"
            addActionListener { handleSignOut() }
        }

    init {
        if (!authState.isAuthenticated()) {
            LOG.warn("UserSection initialized without authentication")
            authState.clearUserData()
        } else {
            refreshProfileOnOpen(authState) {
                val user = getAppService().getCurrentUser().user
                FetchedProfile(user.name, user.email, user.verified)
            }
            LOG.debug("UserSection initialized")
        }
    }

    /**
     * Creates a custom rounded border for cards and components.
     */
    private class RoundedBorder(
        private val color: java.awt.Color,
        private val thickness: Int,
        private val radius: Int,
    ) : AbstractBorder() {
        override fun paintBorder(
            c: Component,
            g: Graphics,
            x: Int,
            y: Int,
            width: Int,
            height: Int,
        ) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color
            g2.stroke = java.awt.BasicStroke(thickness.toFloat())
            g2.drawRoundRect(x, y, width - 1, height - 1, radius, radius)
            g2.dispose()
        }

        override fun getBorderInsets(c: Component): Insets {
            return Insets(thickness, thickness, thickness, thickness)
        }
    }

    /**
     * Creates a styled button with consistent appearance.
     */
    private fun createStyledButton(
        text: String,
        type: ButtonType = ButtonType.SECONDARY,
    ): JButton {
        return JButton(text).apply {
            when (type) {
                ButtonType.PRIMARY -> {
                    putClientProperty("JButton.buttonType", "default")
                }
                ButtonType.SECONDARY -> {
                    putClientProperty("JButton.buttonType", "borderless")
                }
                ButtonType.DANGER -> {
                    foreground = JBColor.RED
                    putClientProperty("JButton.buttonType", "borderless")
                }
            }

            preferredSize = Dimension(preferredSize.width, BUTTON_HEIGHT)
            font = font.deriveFont(Font.PLAIN, 13f)
        }
    }

    /**
     * Creates a card panel with rounded border and title.
     */
    private fun createCard(
        title: String,
        content: () -> JComponent,
    ): JPanel {
        return JPanel(BorderLayout()).apply {
            border =
                BorderFactory.createCompoundBorder(
                    RoundedBorder(JBColor.border(), 1, 8),
                    JBUI.Borders.empty(CARD_PADDING),
                )
            background = JBColor.background()

            val titleLabel =
                JBLabel(title).apply {
                    font = font.deriveFont(Font.BOLD, 14f)
                    border = JBUI.Borders.emptyBottom(12)
                }

            add(titleLabel, BorderLayout.NORTH)
            add(content(), BorderLayout.CENTER)
        }
    }

    /**
     * Creates a status badge component.
     */
    private fun createStatusBadge(
        text: String,
        isVerified: Boolean,
    ): JComponent {
        return JPanel().apply {
            layout = FlowLayout(FlowLayout.LEFT, 0, 0)
            isOpaque = false

            val badge =
                JPanel(FlowLayout(FlowLayout.CENTER, 8, 4)).apply {
                    val label =
                        JLabel(text).apply {
                            foreground = JBColor.WHITE
                            font = font.deriveFont(Font.BOLD, 11f)
                        }

                    background = if (isVerified) JBColor.GREEN.darker() else JBColor.ORANGE
                    border =
                        RoundedBorder(
                            if (isVerified) JBColor.GREEN.darker() else JBColor.ORANGE,
                            0,
                            12,
                        )
                    add(label)
                }

            add(badge)
        }
    }

    /**
     * Navigates back to the main Code4Me settings landing page.
     */
    private fun navigateToConfiguration() {
        ApplicationManager.getApplication().invokeLater {
            try {
                val dataContext = DataManager.getInstance().dataContextFromFocusAsync.blockingGet(100)
                val settingsDialog = dataContext?.let { Settings.KEY.getData(it) }
                val configurable = settingsDialog?.find(Code4MeConfigurable::class.java)
                if (configurable != null) {
                    settingsDialog.select(configurable)
                } else {
                    onBackToConfiguration?.invoke()
                }
            } catch (e: Exception) {
                LOG.error("Failed to navigate to Code4Me settings page", e)
                onBackToConfiguration?.invoke()
            }
        }
    }

    override fun applyTo(
        builder: FormBuilder,
        stateValueFields: MutableList<StateValueField<*>>,
    ) {
        val mainPanel =
            JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(FORM_PADDING)
                background = JBColor.background()
            }

        // Header with user info and back button
        val headerPanel =
            JPanel(BorderLayout()).apply {
                val leftPanel =
                    JPanel(BorderLayout()).apply {
                        add(Box.createHorizontalStrut(16), BorderLayout.CENTER)
                        add(createBasicUserInfo(), BorderLayout.EAST)
                    }

                add(leftPanel, BorderLayout.WEST)
                add(configurationButton, BorderLayout.EAST)
                border = JBUI.Borders.emptyBottom(24)
            }

        // Content sections with proper spacing
        val contentPanel =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                background = JBColor.background()

                add(createVerificationSection())
                add(Box.createVerticalStrut(SECTION_SPACING))
                add(createAccountManagementPanel())
                add(Box.createVerticalStrut(SECTION_SPACING))
            }

        mainPanel.add(headerPanel, BorderLayout.NORTH)
        mainPanel.add(contentPanel, BorderLayout.CENTER)

        builder.addComponent(mainPanel)

        LOG.debug("User section applied to form builder")
    }

    /**
     * Creates basic user information display.
     */
    private fun createBasicUserInfo(): JPanel {
        return JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = JBColor.background()
            alignmentX = LEFT_ALIGNMENT

            val nameLabel =
                JLabel(authState.getUserName() ?: "Unknown User").apply {
                    font = font.deriveFont(Font.BOLD, 16f)
                    alignmentX = LEFT_ALIGNMENT
                }

            val emailLabel =
                JLabel(authState.getUserEmail() ?: "Unknown Email").apply {
                    foreground = JBColor.GRAY
                    font = font.deriveFont(13f)
                    alignmentX = LEFT_ALIGNMENT
                }

            userNameLabelRef = nameLabel
            userEmailLabelRef = emailLabel

            add(nameLabel)
            add(Box.createVerticalStrut(4))
            add(emailLabel)
        }
    }

    /**
     * Creates the verification status section.
     */
    private fun createVerificationSection(): JPanel {
        val verificationCard =
            createCard("Verification Status") {
                JPanel(BorderLayout()).apply {
                    background = JBColor.background()
                }
            }

        verificationCardRef = verificationCard
        updateVerificationContent(verificationCard)
        return verificationCard
    }

    private fun refreshVerificationUI() {
        verificationCardRef?.let { updateVerificationContent(it) }
    }

    /**
     * Updates the verification section content based on current status.
     */
    private fun updateVerificationContent(verificationCard: JPanel) {
        val contentPanel =
            verificationCard.components
                .filterIsInstance<JPanel>()
                .firstOrNull { it.layout is BorderLayout }

        contentPanel?.let { panel ->
            panel.removeAll()

            val isVerified = authState.isVerified() ?: false

            if (isVerified) {
                panel.add(createStatusBadge("Verified", true), BorderLayout.WEST)
            } else {
                val leftPanel =
                    JPanel(BorderLayout()).apply {
                        background = JBColor.background()
                        add(createStatusBadge("Not Verified", false), BorderLayout.WEST)
                    }

                val rightPanel =
                    JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
                        background = JBColor.background()

                        val resendButton = createStyledButton("Resend Email", ButtonType.SECONDARY)
                        resendButton.toolTipText = "Resend verification email"
                        resendButton.addActionListener {
                            try {
                                appService.resendVerificationEmail()
                                Messages.showInfoMessage(
                                    "Verification email has been resent. Please check your inbox.",
                                    "Email Resent",
                                )
                                // disable the button for 5 minutes
                                resendButton.isEnabled = false
                                Timer(300000) { resendButton.isEnabled = true }.start()
                            } catch (e: Exception) {
                                LOG.error("Failed to resend verification email", e)
                                Messages.showErrorDialog(
                                    "Failed to resend verification email. Please try again later.",
                                    "Error",
                                )
                            }
                        }

                        val recheckButton = createStyledButton("Recheck Status", ButtonType.SECONDARY)
                        recheckButton.toolTipText = "Check if your account has been verified"
                        recheckButton.addActionListener {
                            // No answer (offline, or a login the server refused) is no "not verified".
                            val verified = appService.checkUserVerified()
                            if (verified == null) {
                                Messages.showInfoMessage(
                                    if (authState.isLoginExpired()) {
                                        LoginExpiredTexts.STATUS_HINT
                                    } else {
                                        "The verification status could not be checked. Try again later."
                                    },
                                    "Verification Status",
                                )
                                return@addActionListener
                            }
                            storeIfNotBusy { authState.setVerified(verified) }
                            if (verified) {
                                // Update the UI to show verified status
                                updateVerificationContent(verificationCard)
                                Messages.showInfoMessage(
                                    "Your account is now verified.",
                                    "Verification Status",
                                )
                            } else {
                                Messages.showInfoMessage(
                                    "Your account is still not verified.",
                                    "Verification Status",
                                )
                            }
                        }

                        add(resendButton)
                        add(recheckButton)
                    }

                panel.add(leftPanel, BorderLayout.WEST)
                panel.add(rightPanel, BorderLayout.EAST)
            }

            panel.revalidate()
            panel.repaint()
        }
    }

    /**
     * Creates the account management panel with profile modification and deletion.
     */
    private fun createAccountManagementPanel(): JPanel {
        val panel =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                background = JBColor.background()
            }

        // Profile Actions Card
        val profileCard =
            createCard("Profile Management") {
                JPanel(GridLayout(1, 2, 12, 0)).apply {
                    background = JBColor.background()

                    val modifyButton =
                        createStyledButton("Edit Profile", ButtonType.PRIMARY).apply {
                            toolTipText = "Change your profile information"
                            addActionListener { showProfileEditDialog() }
                        }

                    val changePasswordButton =
                        createStyledButton("Change Password", ButtonType.SECONDARY).apply {
                            toolTipText = "Update your account password"
                            addActionListener { showPasswordChangeDialog() }
                        }

                    add(modifyButton)
                    add(changePasswordButton)
                }
            }

        // Privacy Card: opt out of data collection and erase what was collected
        val privacyCard =
            createCard("Privacy") {
                JPanel(BorderLayout()).apply {
                    background = JBColor.background()

                    val descriptionLabel =
                        JBLabel(
                            "<html>Stop Code4Me from collecting data about you and permanently erase what it has " +
                                "collected.<br>Your account stays signed in.</html>",
                        ).apply {
                            border = JBUI.Borders.emptyBottom(12)
                        }

                    val eraseButton = createStyledButton("Opt out & erase my data", ButtonType.DANGER)
                    eraseButton.toolTipText = "Turn off data collection and permanently erase your collected data"
                    eraseButton.addActionListener { showDataErasureDialog(eraseButton) }

                    val buttonPanel =
                        JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                            background = JBColor.background()
                            add(eraseButton)
                        }

                    add(descriptionLabel, BorderLayout.NORTH)
                    add(buttonPanel, BorderLayout.CENTER)
                }
            }

        val dangerCard =
            createCard("Exit options") {
                JPanel(GridLayout(1, 2, 12, 0)).apply {
                    background = JBColor.background()

                    // Sign out button (moved here)
                    val signOutButton = createStyledButton("Sign Out", ButtonType.SECONDARY)
                    signOutButton.toolTipText = "Sign out of your Code4Me account"
                    signOutButton.addActionListener { handleSignOut() }

                    val deleteButton = createStyledButton("Delete Account", ButtonType.DANGER)
                    deleteButton.toolTipText = "Permanently delete your account"
                    deleteButton.addActionListener {
                        showAccountDeletionDialog()
                    }

                    add(signOutButton)
                    add(deleteButton)
                }
            }

        panel.add(profileCard)
        panel.add(Box.createVerticalStrut(SECTION_SPACING))
        panel.add(privacyCard)
        panel.add(Box.createVerticalStrut(SECTION_SPACING))
        panel.add(dangerCard)

        return panel
    }

    private fun refreshUserInfoUI() {
        userNameLabelRef?.text = authState.getUserName() ?: "Unknown User"
        userEmailLabelRef?.text = authState.getUserEmail() ?: "Unknown Email"
        userNameLabelRef?.parent?.revalidate()
        userNameLabelRef?.parent?.repaint()
    }

    private inner class ProfileEditDialog(
        private val authState: me.code4me.services.state.AuthSettings,
    ) : DialogWrapper(true) {
        private val nameField = JBTextField(authState.getUserName() ?: "")
        private val emailField = JBTextField(authState.getUserEmail() ?: "")

        init {
            title = "Edit Profile"
            init()
        }

        override fun createCenterPanel(): JComponent {
            val panel = JPanel()
            panel.layout = BoxLayout(panel, BoxLayout.Y_AXIS)
            panel.border = JBUI.Borders.empty(10)

            val namePanel =
                JPanel(BorderLayout()).apply {
                    border = JBUI.Borders.emptyBottom(10)
                    add(JLabel("New Name:"), BorderLayout.WEST)
                    add(nameField, BorderLayout.CENTER)
                }

            val emailPanel =
                JPanel(BorderLayout()).apply {
                    border = JBUI.Borders.emptyBottom(10)
                    add(JLabel("New Email:"), BorderLayout.WEST)
                    add(emailField, BorderLayout.CENTER)
                }

            panel.add(namePanel)
            panel.add(emailPanel)
            return panel
        }

        override fun doValidate(): ValidationInfo? {
            val nameChanged = nameField.text.trim() != (authState.getUserName() ?: "")
            val emailChanged = emailField.text.trim() != (authState.getUserEmail() ?: "")

            if (!nameChanged && !emailChanged) {
                return ValidationInfo("Please change at least one field to update your profile")
            }

            // Basic email sanity check (optional, server still validates)
            if (emailChanged && !emailField.text.contains("@")) {
                return ValidationInfo("Please enter a valid email address", emailField)
            }

            return null
        }

        fun getNewName(): String = nameField.text.trim()

        fun getNewEmail(): String = emailField.text.trim()
    }

    private inner class PasswordChangeDialog : DialogWrapper(true) {
        private val oldPasswordField = JBPasswordField()
        private val newPasswordField = JBPasswordField()
        private val confirmPasswordField = JBPasswordField()

        init {
            title = "Change Password"
            init()
        }

        override fun createCenterPanel(): JComponent {
            val dialogPanel = JPanel()
            dialogPanel.layout = BoxLayout(dialogPanel, BoxLayout.Y_AXIS)
            dialogPanel.border = JBUI.Borders.empty(10)

            fun row(
                label: String,
                field: JComponent,
            ) = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.emptyBottom(8)
                add(JLabel(label), BorderLayout.WEST)
                add(field, BorderLayout.CENTER)
            }

            dialogPanel.add(row("Current Password:", oldPasswordField))
            dialogPanel.add(row("New Password:", newPasswordField))
            dialogPanel.add(row("Confirm Password:", confirmPasswordField))

            val note = JLabel("Password must be at least 8 characters, include upper, lower, and a digit.")
            note.foreground = JBColor.GRAY
            dialogPanel.add(note)

            return dialogPanel
        }

        override fun doValidate(): ValidationInfo? {
            val oldPwd = String(oldPasswordField.password)
            val newPwd = String(newPasswordField.password)
            val confirm = String(confirmPasswordField.password)

            if (oldPwd.isBlank()) return ValidationInfo("Current password is required", oldPasswordField)
            if (newPwd.isBlank()) return ValidationInfo("New password cannot be empty", newPasswordField)
            if (newPwd != confirm) return ValidationInfo("Passwords do not match", confirmPasswordField)

            // strong password check (note: use OR not AND)
            if (!(newPwd.length >= 8 && newPwd.matches(Regex("^(?=.*[A-Z])(?=.*[a-z])(?=.*\\d)\\S{8,}$")))) {
                return ValidationInfo("Password must be 8+ chars with upper, lower, and a digit", newPasswordField)
            }

            return null
        }

        fun getOldPassword(): String = String(oldPasswordField.password)

        fun getNewPassword(): String = String(newPasswordField.password)
    }

    private fun showProfileEditDialog() {
        val dialog = ProfileEditDialog(authState)
        if (!dialog.showAndGet()) return

        val newName = dialog.getNewName()
        val newEmail = dialog.getNewEmail()

        try {
            val updateUser =
                UpdateUser(
                    name = if (newName.isNotBlank() && newName != authState.getUserName()) newName else null,
                    email = if (newEmail.isNotBlank() && newEmail != authState.getUserEmail()) newEmail else null,
                    previousPassword = null,
                    password = null,
                )

            val hasUpdates = listOf(updateUser.name, updateUser.email).any { it != null }
            if (!hasUpdates) {
                Messages.showInfoMessage("No changes were made to your profile.", "No Updates")
                return
            }

            saveProfileEdit(updateUser, appService::updateUser)

            refreshUserInfoUI()
            refreshVerificationUI()

            Messages.showInfoMessage("Your profile has been updated successfully.", "Profile Updated")
        } catch (e: Exception) {
            LOG.error("Failed to update user profile", e)
            val errorMessage =
                when (e) {
                    is ClientException -> "Invalid input or authentication failed."
                    is ServerException -> "Server error occurred. Please try again later."
                    is IOException -> "Network error occurred. Please check your connection."
                    else -> "An unexpected error occurred: ${e.message}"
                }
            Messages.showErrorDialog(errorMessage, "Profile Update Error")
        }
    }

    private fun showPasswordChangeDialog() {
        val dialog = PasswordChangeDialog()
        if (!dialog.showAndGet()) return

        val oldPassword = dialog.getOldPassword()
        val newPassword = dialog.getNewPassword()

        try {
            val updateUser =
                UpdateUser(
                    name = null,
                    email = null,
                    previousPassword = oldPassword.ifBlank { null },
                    password = newPassword.ifBlank { null },
                )

            if (updateUser.password == null || updateUser.previousPassword == null) {
                Messages.showInfoMessage("No password change requested.", "No Updates")
                return
            }

            appService.updateUser(updateUser)
            Messages.showInfoMessage("Your password has been updated successfully.", "Password Updated")
        } catch (e: Exception) {
            LOG.error("Failed to update password", e)
            val errorMessage =
                when (e) {
                    is ClientException -> "Invalid password or authentication failed. Please check your current password."
                    is ServerException -> "Server error occurred. Please try again later."
                    is IOException -> "Network error occurred. Please check your connection."
                    else -> "An unexpected error occurred: ${e.message}"
                }
            Messages.showErrorDialog(errorMessage, "Password Update Error")
        }
    }

    /**
     * Shows a dialog specifically for account deletion.
     *
     * Deleting the account always deletes the data Code4Me has collected too. The server refuses
     * (HTTP 409, with its reason) while the account owns research studies or agent profiles.
     */
    private fun showAccountDeletionDialog() {
        val dialog = AccountDeletionDialog()

        if (dialog.showAndGet()) {
            val confirmResult =
                Messages.showYesNoDialog(
                    "This will permanently delete your account and all data Code4Me has collected about you. " +
                        "This action cannot be undone.",
                    "Final Confirmation",
                    "Delete Account",
                    "Cancel",
                    Messages.getWarningIcon(),
                )

            if (confirmResult == Messages.YES) {
                try {
                    val deletionGeneration = authState.tokenGeneration()
                    // AppService clears local chats after the server confirms deletion.
                    appService.deleteUser(true, deletionGeneration)

                    Messages.showInfoMessage(
                        "Your account and all data Code4Me has collected about you have been deleted.",
                        "Account Deleted",
                    )
                } catch (e: Exception) {
                    val errorMessage =
                        when (e) {
                            is ClientException ->
                                accountDeletionRefusal(e) ?: "Failed to delete account. Please check your authentication."
                            is ServerException -> "Server error occurred during account deletion. Please try again later."
                            is IOException -> "Network error occurred. Please check your connection."
                            is ProcessCanceledException -> throw e // ProcessCanceledException cannot be caught
                            else -> "An error occurred while deleting your account: ${e.message}"
                        }

                    Messages.showErrorDialog(
                        errorMessage,
                        "Delete Account Error",
                    )
                }
            }
        }
    }

    /**
     * Confirms, then opts the user out of data collection and erases their collected data.
     *
     * The erase runs on a pooled thread: it's a blocking network call, and IntelliJ's threading
     * rules forbid slow I/O on the EDT (this button click starts on the EDT). Only the UI
     * follow-up hops back via `invokeLater`, in the settings dialog's modality so it shows while
     * the dialog is still open.
     */
    private fun showDataErasureDialog(eraseButton: JButton) {
        val confirmResult =
            Messages.showYesNoDialog(
                """
                This permanently erases the data Code4Me has collected about you:

                • Completion and chat requests, with their code context and telemetry
                • Chat conversations
                • Agent runs
                • Study participation and study telemetry

                Data collection is then turned off for your account. Your account stays signed in.

                This action cannot be undone.
                """.trimIndent(),
                "Opt Out & Erase My Data",
                "Erase My Data",
                "Cancel",
                Messages.getWarningIcon(),
            )
        if (confirmResult != Messages.YES) return

        val erasureGeneration = authState.tokenGeneration()
        val modalityState = ModalityState.stateForComponent(eraseButton)
        eraseButton.isEnabled = false
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                // AppService clears the local copies only after the server confirms the erase.
                val erased = appService.eraseCollectedData(erasureGeneration)
                ApplicationManager.getApplication().invokeLater(
                    {
                        eraseButton.isEnabled = true
                        Messages.showInfoMessage(dataErasedMessage(erased), "Data Erased")
                    },
                    modalityState,
                )
            } catch (e: Exception) {
                ApplicationManager.getApplication().invokeLater(
                    {
                        eraseButton.isEnabled = true
                        Messages.showErrorDialog(dataErasureErrorMessage(e), "Erase Data Error")
                    },
                    modalityState,
                )
            }
        }
    }

    /**
     * Success text for a privacy erase, with the server's counts when it reported them.
     */
    private fun dataErasedMessage(erased: ErasedDataCounts?): String =
        buildString {
            append("Your data has been erased.")
            if (erased != null) {
                append("\n\nCompletion and chat requests: ${erased.queries}")
                append("\nChat conversations: ${erased.chats}")
                append("\nAgent runs: ${erased.agentRuns}")
                append("\nStudy enrollments: ${erased.studyEnrollments}")
                append("\nStudy telemetry events: ${erased.studyEvents}")
            }
            append("\n\nData collection is now turned off for your account. You are still signed in.")
        }

    /**
     * Failure text for a privacy erase. Nothing was changed locally in any of these cases.
     */
    private fun dataErasureErrorMessage(e: Exception): String =
        when {
            e is DataErasureException && e.statusCode == 401 ->
                "You are no longer signed in to Code4Me, so nothing was erased. Please sign in again and retry."
            e is DataErasureException ->
                "The server could not erase your data (HTTP ${e.statusCode}). Please try again later."
            e is IOException ->
                "Network error occurred, so your data may not have been erased. Please check your connection and try again."
            e is AuthenticationChangedException ->
                "Your sign-in changed before the erase was sent, so nothing was erased. Please try again."
            else -> "An error occurred while erasing your data: ${e.message}"
        }

    /**
     * Handles user sign out operation with immediate chat panel updates.
     */
    private fun handleSignOut() {
        try {
            // A deliberate sign-out from here on: a background call that gets a 401 because
            // the deactivation below ended the login does not count as a refused login.
            authState.beginSignOut()
            // Deactivate server-side first while cookies/token are still present,
            // then stop local grants and clear user data.
            runCatching { appService.deactivateSession() }
                .onFailure { LOG.warn("Server session deactivation failed during sign out", it) }
            runCatching {
                me.code4me.services.agent.getParticipantAgentSetupService().onLogout()
            }.onFailure { LOG.warn("Failed to stop managed grants on sign out", it) }
            authState.clearUserData()
            LOG.info("User data cleared successfully during sign out")

            Messages.showInfoMessage(
                "You have been signed out successfully.",
                "Sign Out Complete",
            )

            LOG.info("User signed out successfully")
        } catch (e: Exception) {
            LOG.error("Failed to sign out user", e)
            Messages.showErrorDialog(
                "An error occurred while signing out. Please try again.",
                "Sign Out Error",
            )
        }
    }

    /**
     * Dialog for account deletion confirmation. The collected data is always deleted with the account.
     */
    private inner class AccountDeletionDialog : DialogWrapper(true) {
        init {
            title = "Delete Account"
            init()
        }

        override fun createCenterPanel(): JComponent {
            val panel = JPanel(BorderLayout())
            panel.border = JBUI.Borders.empty(10)

            val messageLabel = JLabel("Are you sure you want to delete your account?")
            messageLabel.border = JBUI.Borders.emptyBottom(10)

            val dataLabel = JLabel("Your account and all data Code4Me has collected about you will be permanently deleted.")

            panel.add(messageLabel, BorderLayout.NORTH)
            panel.add(dataLabel, BorderLayout.CENTER)

            return panel
        }
    }
}
