@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.xyz1001.pdsync.android

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.toComposeEvent
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import java.awt.Canvas
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import pdsync.i18n.SharedMessages
import pdsync.presentation.HistoryNode
import pdsync.presentation.HistoryPresentation

class SharedCloudSaveMenuRenderTest {
    private val cloud = HistoryNode("commit", "snapshot", "远征存档", "10-15 09:30", "PC", "", 0, 0,
        selectable = true, cloudHead = true)
    private val baseline = cloud.copy(id = "local-baseline", name = "本机基线", column = 1, selectable = false)
    private val history = HistoryPresentation(listOf(cloud, baseline), emptyList(), 0, 1, 1, 1, false)
    private val keep = SharedMessages.KEEP_CLOUD_SAVE_MENU.text()
    private val deleteMenu = SharedMessages.DELETE_CLOUD_SAVE_MENU.text()
    private val deleteTitle = SharedMessages.DELETE_CLOUD_SAVE_TITLE.text()
    private val delete = SharedMessages.DELETE_CLOUD_SAVE.text()
    private val cancel = SharedMessages.CANCEL.text()
    private val rename = SharedMessages.RENAME.text()
    private val more = SharedMessages.SAVE_MORE.text()
    private var frame = 0L

    private class Host(history: HistoryPresentation) : SharedHomeActions {
        var state by mutableStateOf(SharedHomeState(null, "", pageActive = true, history = history))
        val calls = mutableListOf<String>()
        override fun settings() {}
        override fun upload() {}
        override fun restore() {}
        override fun launch() {}
        override fun changeHistoryPage(page: Int) {}
        override fun selectSnapshot(snapshotId: String) {
            calls += "select:$snapshotId"
            state = state.copy(selectedSnapshotId = snapshotId)
        }
        override fun rename(snapshotId: String?) { calls += "rename:$snapshotId" }
        override fun deleteSnapshot(snapshotId: String) { calls += "delete:$snapshotId" }
        override fun keepSnapshot(snapshotId: String) {
            calls += "keep:$snapshotId"
            state = state.copy(busy = true)
        }
    }

    @Test fun moreIsOptInAndConfirmationUsesTheExactCloudCardWithoutSelectingIt() {
        val host = Host(history)
        val scene = ImageComposeScene(800, 820, Density(1f)) { SharedHomeScreen(host.state, host) }
        try {
            draw(scene)
            assertEquals(0, buttons(scene, more).size)
            assertEquals(2, buttons(scene, rename).size)
            host.state = host.state.copy(canDeleteSnapshot = true)
            draw(scene)
            assertEquals(1, buttons(scene, more).size)
            assertEquals(1, buttons(scene, rename).size, "the baseline keeps its own Rename")
            click(scene, button(scene, more).boundsInRoot.center)
            await(scene, "shared menu") { texts(scene).contains(deleteMenu) }
            assertFalse(keep in texts(scene), "a manual save has no Keep entry")
            activate(button(scene, deleteMenu))
            await(scene, "delete confirmation") { texts(scene).contains(deleteTitle) }
            assertTrue(texts(scene).any { cloud.name in it && cloud.time in it })
            assertTrue(SharedMessages.DELETE_CLOUD_SAVE_SCOPE.text() in texts(scene))
            assertTrue(button(scene, cancel).config.getOrNull(SemanticsProperties.Focused) == true)
            activate(button(scene, cancel))
            await(scene, "cancel closes confirmation") { deleteTitle !in texts(scene) && deleteMenu !in texts(scene) }
            assertTrue(host.calls.isEmpty())

            click(scene, button(scene, more).boundsInRoot.center)
            await(scene, "reopen menu") { deleteMenu in texts(scene) }
            activate(button(scene, deleteMenu))
            await(scene, "reopen confirmation") { deleteTitle in texts(scene) }
            val stale = button(scene, delete).config.getOrNull(SemanticsActions.OnClick)?.action
            host.state = host.state.copy(history = history.copy(nodes = listOf(baseline)))
            await(scene, "target invalidates confirmation") { deleteTitle !in texts(scene) }
            stale?.invoke()
            assertTrue(host.calls.isEmpty())

            host.state = host.state.copy(history = history)
            draw(scene)
            click(scene, button(scene, more).boundsInRoot.center)
            await(scene, "open latest and only cloud save") { deleteMenu in texts(scene) }
            activate(button(scene, deleteMenu))
            await(scene, "confirm latest and only cloud save") { deleteTitle in texts(scene) }
            val submit = assertNotNull(button(scene, delete).config.getOrNull(SemanticsActions.OnClick)?.action)
            submit(); submit()
            await(scene, "confirmed once") { deleteTitle !in texts(scene) }
            assertEquals(listOf("delete:snapshot"), host.calls)
            assertEquals(null, host.state.selectedSnapshotId)
        } finally { scene.close() }
    }

    @Test fun keepIsImmediateForAnAutomaticCloudSaveAndReturnsFocusToMore() {
        val automaticHistory = history.copy(nodes = listOf(
            cloud.copy(automaticBackup = true), baseline.copy(automaticBackup = true),
        ))
        val host = Host(automaticHistory)
        val scene = ImageComposeScene(800, 820, Density(1f)) { SharedHomeScreen(host.state, host) }
        try {
            draw(scene)
            assertTrue(buttons(scene, more).isEmpty(), "Keep is not exposed without cloud write capability")
            host.state = host.state.copy(canDeleteSnapshot = true)
            draw(scene)
            click(scene, button(scene, more).boundsInRoot.center) // The local baseline never gets a menu.
            await(scene, "automatic save menu") { keep in texts(scene) }
            val renameItem = buttons(scene, rename).last()
            val keepItem = button(scene, keep)
            val deleteItem = button(scene, deleteMenu)
            assertTrue(renameItem.boundsInRoot.top < keepItem.boundsInRoot.top)
            assertTrue(keepItem.boundsInRoot.top < deleteItem.boundsInRoot.top)
            await(scene, "Rename receives initial focus") {
                buttons(scene, rename).last().config.getOrNull(SemanticsProperties.Focused) == true
            }
            key(scene, KeyEvent.VK_DOWN)
            await(scene, "Down arrow moves focus to Keep") {
                button(scene, keep).config.getOrNull(SemanticsProperties.Focused) == true
            }
            val submit = assertNotNull(button(scene, keep).config.getOrNull(SemanticsActions.OnClick)?.action)
            submit(); submit()
            await(scene, "Keep closes the menu directly") { keep !in texts(scene) && deleteMenu !in texts(scene) }
            assertFalse(deleteTitle in texts(scene))
            assertEquals(listOf("keep:snapshot"), host.calls)
            assertEquals(null, host.state.selectedSnapshotId)

            host.state = host.state.copy(busy = false, history = history)
            await(scene, "focus returns on the same card after the host write") {
                button(scene, more).config.getOrNull(SemanticsProperties.Focused) == true
            }
            key(scene, KeyEvent.VK_F10, KeyEvent.SHIFT_DOWN_MASK)
            await(scene, "kept save still has its regular menu") { deleteMenu in texts(scene) }
            assertFalse(keep in texts(scene))
        } finally { scene.close() }
    }

    @Test fun rightClickLongPressAndShiftF10ShareTheMenuButTapStillSelects() {
        val host = Host(history).apply { state = state.copy(canDeleteSnapshot = true) }
        val scene = ImageComposeScene(800, 820, Density(1f)) { SharedHomeScreen(host.state, host) }
        try {
            draw(scene)
            val card = nodes(scene).single { it.config.getOrNull(SemanticsProperties.Selected) == false }
            val point = card.boundsInRoot.center
            click(scene, point)
            draw(scene)
            assertEquals(listOf("select:snapshot"), host.calls)
            host.calls.clear()

            scene.sendPointerEvent(PointerEventType.Press, point, buttons = PointerButtons(isSecondaryPressed = true),
                button = PointerButton.Secondary)
            scene.sendPointerEvent(PointerEventType.Release, point, buttons = PointerButtons(),
                button = PointerButton.Secondary)
            await(scene, "secondary click opens menu") { deleteMenu in texts(scene) }
            assertTrue(host.calls.isEmpty())
            key(scene, KeyEvent.VK_ESCAPE)
            await(scene, "Escape closes menu") { deleteMenu !in texts(scene) }
            assertTrue(button(scene, more).config.getOrNull(SemanticsProperties.Focused) == true)

            key(scene, KeyEvent.VK_F10, KeyEvent.SHIFT_DOWN_MASK)
            await(scene, "Shift+F10 opens menu") { deleteMenu in texts(scene) }
            key(scene, KeyEvent.VK_ESCAPE)
            await(scene, "keyboard dismissal") { deleteMenu !in texts(scene) }
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            await(scene, "touch hold opens menu") { deleteMenu in texts(scene) }
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw(scene)
            assertTrue(host.calls.isEmpty(), "long press releases without selecting or invoking a menu action")
            assertFalse(deleteTitle in texts(scene))
            assertTrue(deleteMenu in texts(scene))
            val renameOptions = buttons(scene, rename)
            assertEquals(2, renameOptions.size)
            activate(renameOptions.last()) // The popup layer follows the home layer.
            assertEquals(listOf("rename:snapshot"), host.calls)
        } finally { scene.close() }
    }

    @Test fun touchDragsOnTheCloudCardScrollBothAxesWithoutSelectingOrOpeningTheMenu() {
        val rows = listOf(cloud, baseline) + (1..10).map { row ->
            cloud.copy(id = "extra-$row", snapshotId = "slot-$row", row = row)
        }
        val host = Host(history.copy(nodes = rows, rows = 11, cloudCount = 11)).apply {
            state = state.copy(canDeleteSnapshot = true)
        }
        var horizontal: ScrollState? = null
        var graphY = 0f
        val observer = object : SharedHistoryLayoutObserver {
            override fun viewport(boundsInRoot: Rect, scrollState: ScrollState) { horizontal = scrollState }
            override fun canvas(positionInRoot: Offset, layout: SharedHistoryCanvasLayout) { graphY = positionInRoot.y }
        }
        val scene = ImageComposeScene(390, 720, Density(1f)) {
            CompositionLocalProvider(LocalSharedHistoryLayoutObserver provides observer) { SharedHomeScreen(host.state, host) }
        }
        fun drag(start: Offset, delta: Offset) {
            val time = System.currentTimeMillis()
            scene.sendPointerEvent(PointerEventType.Press, start, type = PointerType.Touch, timeMillis = time)
            scene.sendPointerEvent(PointerEventType.Move, start + delta * .5f, type = PointerType.Touch, timeMillis = time + 120)
            scene.sendPointerEvent(PointerEventType.Move, start + delta, type = PointerType.Touch, timeMillis = time + 240)
            scene.sendPointerEvent(PointerEventType.Release, start + delta, type = PointerType.Touch, timeMillis = time + 400)
            draw(scene)
        }
        fun firstCard() = nodes(scene).first { it.config.getOrNull(SemanticsProperties.Selected) == false }.boundsInRoot.center
        try {
            draw(scene)
            drag(firstCard(), Offset(-95f, 0f))
            assertTrue(assertNotNull(horizontal).value > 0, "touch drag scrolls the history graph")
            val before = graphY
            drag(firstCard(), Offset(0f, -130f))
            assertTrue(graphY < before, "vertical drag still scrolls the home page")
            assertTrue(host.calls.isEmpty())
            assertFalse(deleteMenu in texts(scene))
        } finally { scene.close() }
    }

    private fun key(scene: ImageComposeScene, code: Int, modifiers: Int = 0) {
        val source = Canvas()
        for (id in listOf(KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)) {
            scene.sendKeyEvent(KeyEvent(source, id, 1L, modifiers, code, KeyEvent.CHAR_UNDEFINED).toComposeEvent())
        }
    }

    private fun click(scene: ImageComposeScene, point: Offset) {
        scene.sendPointerEvent(PointerEventType.Press, point)
        scene.sendPointerEvent(PointerEventType.Release, point)
    }

    private fun draw(scene: ImageComposeScene) {
        repeat(4) { scene.render(++frame * 16_666_667).close() }
    }

    private fun await(scene: ImageComposeScene, description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 2_000_000_000L
        do {
            draw(scene)
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        error("$description: ${texts(scene)}")
    }

    private fun activate(node: SemanticsNode) {
        assertNotNull(node.config.getOrNull(SemanticsActions.OnClick)?.action).invoke()
    }

    private fun nodeTexts(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun texts(scene: ImageComposeScene) = nodes(scene).flatMap(::nodeTexts)
    private fun button(scene: ImageComposeScene, label: String) = buttons(scene, label).single()
    private fun buttons(scene: ImageComposeScene, label: String) = nodes(scene).filter { node ->
        node.config.contains(SemanticsActions.OnClick) && descendants(node).any { label in nodeTexts(it) }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> {
        fun field(instance: Any, name: String): Any =
            instance.javaClass.getDeclaredField(name).run { isAccessible = true; get(instance) }
        val backing = field(scene, "scene")
        val roots = listOf(field(backing, "mainOwner")) +
            (field(backing, "layers") as List<*>).map { field(requireNotNull(it), "owner") }
        return roots.flatMap {
            val owner = it.javaClass.getMethod("getSemanticsOwner").invoke(it) as SemanticsOwner
            descendants(owner.unmergedRootSemanticsNode)
        }
    }
}
