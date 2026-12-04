package io.github.xyz1001.pdsync.android

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import pdsync.i18n.SharedMessages
import pdsync.i18n.UiLocale
import pdsync.i18n.UiText
import pdsync.presentation.HistoryNode

class SharedLocalizationTest {
    private fun withLocale(locale: Locale, block: () -> Unit) {
        val previous = UiLocale.locale()
        try { UiLocale.setLocale(locale); block() } finally { UiLocale.setLocale(previous) }
    }

    @Test fun allSharedResourcesHaveUniquePairedKeys() {
        val resources = SharedMessages::class.java.fields.filter { it.type == UiText::class.java }
            .map { it.get(null) as UiText }
        assertTrue(resources.size > 150)
        assertEquals(resources.size, resources.map { it.key() }.toSet().size)
        resources.forEach {
            assertTrue(it.key().startsWith("shared."))
            assertTrue(it.chinese().isNotBlank())
            assertTrue(it.english().isNotBlank())
        }
    }

    @Test fun systemLanguageChangesResolveCurrentLabelsAndPreserveUserText() {
        val raw = "已同步 / My save 100%"
        withLocale(Locale.SIMPLIFIED_CHINESE) {
            assertEquals("设置", SharedMessages.SETTINGS.text())
            assertEquals("保留", SharedMessages.KEEP_CLOUD_SAVE_MENU.text())
            assertEquals("所选存档：$raw", SharedMessages.SELECTED_SAVE.text(raw))
            assertEquals("下一步", SharedSavePathState("/saves", false, null).primaryLabel)
        }
        withLocale(Locale.ENGLISH) {
            assertEquals("Settings", SharedMessages.SETTINGS.text())
            assertEquals("Keep", SharedMessages.KEEP_CLOUD_SAVE_MENU.text())
            assertEquals("Selected save: $raw", SharedMessages.SELECTED_SAVE.text(raw))
            assertEquals("Next", SharedSavePathState("/saves", false, null).primaryLabel)
            assertEquals("Page 2 of 7", SharedMessages.PAGE_NUMBER.text(2, 7))
        }
        withLocale(Locale.FRENCH) { assertEquals("Settings", SharedMessages.SETTINGS.text()) }
    }

    @Test fun historyMarksOnlyAutomaticBackupsAfterTheirNameAndContentReference() {
        val name = "存档 / My save 100%"
        val digest = "1234567890"
        val unknown = HistoryNode("cloud", "snapshot-id", name, "", "", "Status", 0, 0, contentId = digest)
        val automatic = unknown.copy(automaticBackup = true)
        val unnamed = automatic.copy(name = " ")
        val manual = unnamed.copy(automaticBackup = false)

        for ((locale, marker) in listOf(
            Locale.SIMPLIFIED_CHINESE to "(自动备份)",
            Locale.ENGLISH to "(Automatic backup)",
        )) withLocale(locale) {
            assertEquals("$name（123456） $marker", sharedHistoryCardTitle(automatic))
            assertEquals("123456 $marker", sharedHistoryCardTitle(unnamed))
            assertEquals("$name（123456）", sharedHistoryCardTitle(unknown))
            assertEquals("123456", sharedHistoryCardTitle(manual))
            assertEquals("$name $marker", sharedHistoryCardTitle(automatic.copy(contentId = null)))

            val fullReference = SharedMessages.FULL_CONTENT_ID.text(digest)
            assertEquals("$name · $fullReference $marker · Status", sharedHistoryCardDescription(automatic))
            assertEquals("$fullReference $marker · Status", sharedHistoryCardDescription(unnamed))
            assertEquals("$name · $fullReference · Status", sharedHistoryCardDescription(unknown))
            assertEquals("$fullReference · Status", sharedHistoryCardDescription(manual))
        }
    }

    @Test fun translatedLabelsCannotChangeActionSemantics() {
        withLocale(Locale.ENGLISH) {
            val home = SharedHomeState(null, "已同步", statusKind = SharedHomeStatusKind.WARNING)
            assertEquals(SharedHomeStatusKind.WARNING, home.statusKind)
            val confirmation = SharedConfirmationState(1, "Title", "Message", "恢复", destructive = false)
            assertEquals(false, confirmation.destructive)
            val row = SharedSettingsRow(SharedSettingsKey.AUTOMATIC_UPLOAD, "Title", "Paused", toggleEnabled = true)
            assertEquals(true, row.toggleEnabled)
        }
    }
    @Test fun settingsPauseLabelsAreShortInBothLanguagesWithoutChangingActions() {
        for ((locale, pause) in listOf(Locale.SIMPLIFIED_CHINESE to "暂停", Locale.ENGLISH to "Pause")) {
            withLocale(locale) {
                val enabled = SharedSettingsRow(SharedSettingsKey.AUTOMATIC_UPLOAD,
                    "title", "value", "action", true, toggleEnabled = true)
                val enabledView = automaticUploadSettingsRow(enabled)
                assertEquals(pause, enabledView.actionLabel)
                assertEquals(enabled.toggleEnabled, enabledView.toggleEnabled)
                assertEquals(enabled.actionEnabled, enabledView.actionEnabled)
                val pausedView = automaticUploadSettingsRow(enabled.copy(toggleEnabled = false))
                assertEquals(SharedMessages.AUTO_UPLOAD_PAUSED.text(), pausedView.currentValue)
                assertEquals(SharedMessages.ENABLE_AUTO_BACKUP.text(), pausedView.actionLabel)
                assertEquals(null, automaticUploadSettingsRow(enabled.copy(actionLabel = null)).actionLabel)
            }
        }
    }

}
