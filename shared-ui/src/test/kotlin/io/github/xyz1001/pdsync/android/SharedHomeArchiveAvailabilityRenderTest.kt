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
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat
import pdsync.AppendCommit
import pdsync.CommitGraph
import pdsync.DeviceIdentity
import pdsync.Manifest
import pdsync.SnapshotMetadata
import pdsync.SyncHistory
import pdsync.presentation.HistoryPresentation

/** Render the shared production page and dispatch real pointers; no alternate test-only controls. */
class SharedHomeArchiveAvailabilityRenderTest {
    private var frame = 0L
    private val localFiles = mapOf("game1/game.dat" to "a".repeat(64))
    private val cloudFiles = mapOf("game2/game.dat" to "b".repeat(64))
    private fun commit(id: String = "cloud", files: Map<String, String> = cloudFiles) =
        AppendCommit(id = id, parents = emptyList(), objectBytes = 1,
            snapshot = Manifest(game = "shattered", profile = "isolated-render-test", version = "922",
                id = "snapshot-$id", parent = null, sha256 = "c".repeat(64), files = files))
    private fun history(local: Map<String, String> = localFiles,
        commits: List<AppendCommit> = listOf(commit())) = SyncHistory(
        CommitGraph(commits.associateBy { it.id }, emptyMap()), null, local, "本机进度", null, emptyMap())

    private fun state(history: SyncHistory?, selectedId: String? = null, verified: Boolean = true): SharedHomeState {
        val available = SharedHomeArchiveAvailability.from(history, selectedId, verified)
        val unchanged = SharedHomeContent.fromHome(history, selectedId, verified, false, false)
        return SharedHomeState(SharedGameIdentity("Shattered Pixel Dungeon", "4.0.2"), "云端已连接",
            pageActive = true, canLaunch = true,
            canUpload = available.uploadSourceAvailable && !unchanged.uploadUnnecessary,
            canRestore = available.restoreSourceAvailable && !unchanged.restoreUnnecessary,
            selectedSnapshotId = history?.let { HistoryPresentation.representativeSnapshotId(it, selectedId) } ?: selectedId,
            history = history?.let { HistoryPresentation.from(it, 0) })
    }

    private class Host(initial: SharedHomeState) : SharedHomeActions {
        var state by mutableStateOf(initial)
        val calls = mutableListOf<String>()
        var onSelect: (String) -> Unit = {}
        var onRestore: () -> Unit = {}
        override fun upload() { calls += "upload" }
        override fun restore() { calls += "restore"; onRestore() }
        override fun launch() { calls += "launch" }
        override fun settings() { calls += "settings" }
        override fun selectSnapshot(snapshotId: String) { calls += "select:$snapshotId"; onSelect(snapshotId) }
        override fun rename(snapshotId: String?) { calls += "rename:$snapshotId" }
        override fun changeHistoryPage(page: Int) { calls += "page:$page" }
    }

    private data class Case(val name: String, val state: SharedHomeState, val expected: List<String>)

    @Test fun selectedHistoryPointersRecomputeRealPoliciesAndRestoreExactTargetsAcrossReceipts() {
        val tipFiles = mapOf("game1/game.dat" to "a".repeat(64), "game1/depth1.dat" to "b".repeat(64),
            "badges.dat" to "c".repeat(64))
        val oldFiles = tipFiles + ("game1/depth1.dat" to "d".repeat(64))
        val device = DeviceIdentity("12345678-1234-1234-1234-123456789abc", "History pointer fixture")
        fun record(id: String, files: Map<String, String>, time: String, parents: List<String>) =
            commit(id, files).let { it.copy(parents = parents, snapshot = it.snapshot.copy(
                metadata = SnapshotMetadata(device = device, capturedAt = time,
                    fileModifiedAt = files.keys.associateWith { time }))) }
        val old = record("old-a", oldFiles, "2026-10-19T01:00:00Z", emptyList())
        val sameBytesOlder = record("same-b-older", tipFiles, "2026-10-20T01:00:00Z", listOf(old.id))
        val tip = record("tip-b", tipFiles, "2026-10-21T01:00:00Z", listOf(sameBytesOlder.id))
        val complete = history(tipFiles, listOf(old, sameBytesOlder, tip))
        assertEquals(setOf(tip.id), complete.graph.tips, "This is one history chain, not a branch chooser")
        assertEquals(oldFiles.keys, tipFiles.keys, "Only actual bytes differ; counts and paths cannot identify the target")

        for (width in listOf(1165, 320)) for (metadataOnly in listOf(true, false)) {
            var observed = if (metadataOnly) complete.copy(verifiedCommitIds = emptySet()) else complete
            val initialProof = observed.verifiedCommitIds
            val host = Host(state(observed))
            val bounds = Observation()
            val requestedTargets = mutableListOf<String>()
            var selectedTargetId: String? = null
            host.onSelect = { selectedId -> selectedTargetId = selectedId; host.state = state(observed, selectedId) }
            host.onRestore = { requestedTargets += checkNotNull(selectedTargetId) }
            val scene = scene(width, host, bounds, height = 1800)
            val label = "selected-history-$width-${if (metadataOnly) "metadata" else "objects"}"
            try {
                render(scene, "$label-initial")
                revealCloudLane(scene, bounds, "$label-cloud")
                assertEquals(2, host.state.history!!.cloudCount, "Different snapshot UUIDs with identical complete maps share one cloud card")
                assertEquals(setOf(old.id, tip.id), host.state.history!!.nodes.filter { it.selectable }.map { it.id }.toSet())
                assertFalse(sameBytesOlder.id in bounds.layout!!.cards, "The older duplicate must not remain an extra selectable save")
                assertEquals(tip.snapshot.id, HistoryPresentation.representativeSnapshotId(observed, sameBytesOlder.snapshot.id))
                assertArchiveButtonEnabled(scene, bounds, "upload", false)
                assertArchiveButtonEnabled(scene, bounds, "restore", false)
                clickArchives(scene, bounds)
                assertTrue(host.calls.isEmpty(), "Initial equality disables transfer, but must not disable choosing another target")

                fun select(target: AppendCommit, expectedRestore: Boolean, phase: String) {
                    val point = bounds.origin + bounds.layout!!.cards.getValue(target.id).center
                    assertTrue(point.x in 0f..width.toFloat() && point.y in 0f..1800f,
                        "The actual history card must receive the pointer: $label/$phase")
                    click(scene, point)
                    render(scene, "$label-$phase")
                    assertEquals(target.snapshot.id, host.state.selectedSnapshotId)
                    val selectedCards = semanticsNodes(scene).filter {
                        it.config.getOrNull(SemanticsProperties.Selected) == true
                    }
                    assertEquals(1, selectedCards.size, "Exactly the requested snapshot card is selected")
                    assertTrue(texts(descendants(selectedCards.single())).contains(
                        host.state.history!!.nodes.single { it.id == target.id }.name))
                    assertArchiveButtonEnabled(scene, bounds, "restore", expectedRestore)
                }

                select(old, true, "old-selected")
                assertArchiveButtonEnabled(scene, bounds, "upload", false)
                select(tip, false, "tip-selected")
                // Hiding the older duplicate changes presentation only. Its original operation
                // policy still distinguishes metadata equality from verified object equality.
                assertEquals(!metadataOnly, SharedHomeContent.fromHome(observed, sameBytesOlder.snapshot.id,
                    true, false, false).restoreUnnecessary)
                assertEquals(initialProof, observed.verifiedCommitIds, "Selection must not manufacture object proof")
                assertEquals(complete.graph, observed.graph, "Grouping must preserve all original commits and parent links")
                assertTrue(requestedTargets.isEmpty(), "Selecting a card never requests restoration")

                for ((index, target) in listOf(old, tip, old).withIndex()) {
                    select(target, true, "roundtrip-$index-selected")
                    click(scene, bounds.elements.getValue("restore").center)
                    assertEquals(listOf(old, tip, old).take(index + 1).map { it.snapshot.id }, requestedTargets,
                        "The real restore pointer must request the selected ID, not the tip or previous target")
                    // The host receives a successful apply receipt. Only observation facts are supplied;
                    // both capabilities are recomputed by the production content/availability policies.
                    observed = observed.copy(currentFiles = target.snapshot.files, baseline = target.id,
                        baselineDirection = "restore", verifiedCommitIds = observed.verifiedCommitIds + target.id)
                    host.state = state(observed, target.snapshot.id)
                    render(scene, "$label-roundtrip-$index-receipt")
                    assertArchiveButtonEnabled(scene, bounds, "restore", false)
                    repeat(2) { click(scene, bounds.elements.getValue("restore").center) }
                    assertEquals(index + 1, requestedTargets.size, "An applied target cannot be dispatched again")
                }
                assertEquals(listOf(old.snapshot.id, tip.snapshot.id, old.snapshot.id), requestedTargets)
                assertEquals(oldFiles, observed.currentFiles)
            } finally { scene.close() }
        }
    }

    @Test fun hiddenSelectedSnapshotHighlightsItsRepresentativeWithoutChangingTheRestoreTarget() {
        val hidden = commit("hidden-old")
        val representative = commit("visible-tip").copy(parents = listOf(hidden.id))
        val observed = history(commits = listOf(hidden, representative))
        for (width in listOf(1165, 320)) {
            var actualTarget = hidden.snapshot.id
            val host = Host(state(observed, actualTarget))
            val bounds = Observation()
            val requested = mutableListOf<String>()
            host.onSelect = { actualTarget = it; host.state = state(observed, actualTarget) }
            host.onRestore = { requested += actualTarget }
            val scene = scene(width, host, bounds, height = 1800)
            try {
                render(scene, "grouped-hidden-selection-$width")
                revealCloudLane(scene, bounds, "grouped-hidden-selection-$width-cloud")
                assertEquals(1, host.state.history!!.cloudCount)
                assertFalse(hidden.id in bounds.layout!!.cards)
                assertEquals(representative.snapshot.id, host.state.selectedSnapshotId)
                val highlighted = semanticsNodes(scene).filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
                assertEquals(1, highlighted.size)
                assertTrue(texts(descendants(highlighted.single())).contains(
                    host.state.history!!.nodes.single { it.id == representative.id }.name))
                assertEquals(hidden.snapshot.id, actualTarget, "A retained hidden ID is only mapped for highlight")
                assertArchiveButtonEnabled(scene, bounds, "restore", true)
                click(scene, bounds.elements.getValue("restore").center)
                assertEquals(listOf(hidden.snapshot.id), requested, "Display grouping cannot redirect a retained restore request")

                click(scene, bounds.origin + bounds.layout!!.cards.getValue(representative.id).center)
                render(scene, "grouped-representative-selected-$width")
                assertEquals(representative.snapshot.id, actualTarget, "A new pointer selects the actual visible representative")
                click(scene, bounds.elements.getValue("restore").center)
                assertEquals(listOf(hidden.snapshot.id, representative.snapshot.id), requested)

                actualTarget = "missing-snapshot"
                host.state = state(observed, actualTarget)
                render(scene, "grouped-unknown-selection-$width")
                assertEquals("missing-snapshot", host.state.selectedSnapshotId)
                assertTrue(semanticsNodes(scene).none { it.config.getOrNull(SemanticsProperties.Selected) == true },
                    "An unknown ID must not silently select the content representative")
                assertArchiveButtonEnabled(scene, bounds, "restore", false)
                repeat(2) { click(scene, bounds.elements.getValue("restore").center) }
                assertEquals(2, requested.size)
                assertEquals(setOf(hidden.id, representative.id), observed.graph.commits.keys)
                assertEquals(listOf(hidden.id), observed.graph.commits.getValue(representative.id).parents)
                assertEquals(localFiles, observed.currentFiles)
            } finally { scene.close() }
        }
    }

    @Test fun archiveMatrixRendersDisabledButtonsAndNeverDispatchesTheirRepeatedPointers() {
        val observed = history()
        val cases = listOf(
            Case("both-empty", state(history(emptyMap(), emptyList())), emptyList()),
            Case("local-only", state(history(commits = emptyList())), listOf("upload")),
            Case("cloud-only", state(history(local = emptyMap())), listOf("restore")),
            Case("both-different", state(observed), listOf("upload", "restore")),
            Case("both-identical", state(history(local = cloudFiles)), emptyList()),
            Case("metadata-identical", state(history(local = cloudFiles).copy(verifiedCommitIds = emptySet())), emptyList()),
            Case("empty-cloud-snapshot", state(history(emptyMap(), listOf(commit(files = emptyMap())))), emptyList()),
            Case("missing-selection", state(observed, selectedId = "missing-snapshot"), listOf("upload")),
            Case("unknown", state(null), emptyList()),
            Case("unverified", state(observed, verified = false), emptyList()),
            Case("pending-cloud", state(observed.copy(graph = observed.graph.copy(
                pending = mapOf("incomplete" to "unverified archive")))), emptyList()),
            Case("branch-chooser", state(history(emptyMap(), listOf(commit("left"), commit("right")))), listOf("restore")),
        )
        for (width in listOf(1165, 320)) for (case in cases) {
            val host = Host(case.state)
            val bounds = Observation()
            val scene = scene(width, host, bounds)
            try {
                val pixels = render(scene, "${case.name}-$width")
                assertEquals(setOf("settings", "status", "upload", "restore", "launch", "history"), bounds.elements.keys,
                    "Archive availability changes existing buttons only: ${case.name} at $width")
                for (action in listOf("upload", "restore")) {
                    val rect = bounds.elements.getValue(action)
                    assertTrue(rect.left >= 0 && rect.right <= width && rect.top >= 0 && rect.bottom <= 757)
                    val button = semanticsNodes(scene).single {
                        it.config.contains(SemanticsActions.OnClick) && it.boundsInRoot == rect
                    }
                    assertEquals(action !in case.expected, button.config.contains(SemanticsProperties.Disabled))
                    if (action !in case.expected) {
                        assertDisabledFill(pixels, rect, "${case.name}: $action")
                        assertTrue(texts(descendants(button)).none { it in setOf("推荐", "解决冲突") },
                            "A disabled $action must not retain a recommendation badge")
                    }
                }
                if (case.expected.isEmpty()) assertTrue(texts(semanticsNodes(scene)).none { it in setOf("推荐", "解决冲突") })
                repeat(3) { clickArchives(scene, bounds) }
                assertEquals(List(3) { case.expected }.flatten(), host.calls,
                    "Only nonempty verified sources can reach host actions: ${case.name} at $width")
                click(scene, bounds.elements.getValue("settings").center)
                click(scene, bounds.elements.getValue("launch").center)
                assertEquals(listOf("settings", "launch"), host.calls.takeLast(2),
                    "Empty archives do not disable unrelated settings or launch")
            } finally { scene.close() }
        }
    }

    @Test fun repeatedReadsFailureAndGameSwitchClearOldCapabilitiesWithoutChangingTheOverlay() {
        for (width in listOf(1165, 320)) {
            val ready = state(history())
            val empty = state(history(emptyMap(), emptyList()))
            val failed = state(history(), verified = false).copy(notice = "读取云端失败，请重试。", noticeError = true)
            val switched = state(null).copy(game = SharedGameIdentity("另一游戏", "1.0"))
            val host = Host(ready)
            val bounds = Observation()
            val scene = scene(width, host, bounds)
            try {
                render(scene, "sequence-ready-$width")
                clickArchives(scene, bounds)
                assertEquals(listOf("upload", "restore"), host.calls)
                host.calls.clear()
                for ((phase, next) in listOf("empty" to empty, "failure" to failed, "game-switch" to switched,
                    "empty-again" to empty, "recovered" to ready)) {
                    host.state = host.state.copy(archiveLoading = true)
                    render(scene, "sequence-loading-$phase-$width")
                    assertEquals(Rect(0f, 0f, width.toFloat(), 757f), bounds.elements.getValue("archive-loading-scrim"))
                    val panel = bounds.elements.getValue("archive-loading-panel")
                    assertEquals(width / 2f, panel.center.x, 1f)
                    assertEquals(757 / 2f, panel.center.y, 1f)
                    repeat(3) {
                        clickArchives(scene, bounds)
                        click(scene, bounds.elements.getValue("settings").center)
                        click(scene, bounds.elements.getValue("launch").center)
                    }
                    assertEquals(List(3) { "settings" }, host.calls, "Read loading preserves navigation during $phase")
                    host.calls.clear()
                    bounds.elements.clear()
                    host.state = next
                    render(scene, "sequence-$phase-$width")
                    assertFalse("archive-loading-scrim" in bounds.elements)
                    assertFalse("archive-loading-panel" in bounds.elements)
                    repeat(3) { clickArchives(scene, bounds) }
                    assertEquals(if (phase == "recovered") List(3) { listOf("upload", "restore") }.flatten() else emptyList(),
                        host.calls, "Stale capabilities cannot survive $phase")
                    host.calls.clear()
                }
            } finally { scene.close() }
        }
    }

    @Test fun nullHistoryStopsReadingAfterFailureOrIdleWhileConfirmedEmptyStillRendersEmptyHistory() {
        for (width in listOf(1165, 320)) {
            val host = Host(state(null).copy(archiveLoading = true))
            val bounds = Observation()
            val scene = scene(width, host, bounds)
            try {
                render(scene, "null-history-loading-$width")
                assertTrue("正在读取存档历史…" in texts(semanticsNodes(scene)))
                assertTrue("archive-loading-scrim" in bounds.elements)
                assertTrue("archive-loading-panel" in bounds.elements)

                val failed = state(null).copy(notice = "读取云端失败，请重试。", noticeError = true)
                for ((phase, terminal) in listOf("failure" to failed, "idle" to state(null))) {
                    bounds.elements.clear()
                    host.state = terminal
                    render(scene, "null-history-$phase-$width")
                    val visibleTexts = texts(semanticsNodes(scene))
                    assertFalse("正在读取存档历史…" in visibleTexts,
                        "Null history must not imply an active read after $phase at $width")
                    assertFalse("archive-loading-scrim" in bounds.elements)
                    assertFalse("archive-loading-panel" in bounds.elements)
                    assertFalse("暂无存档历史" in visibleTexts,
                        "An unavailable history is not a verified empty history")
                    if (phase == "failure") assertTrue("读取云端失败，请重试。" in visibleTexts)
                }

                host.state = state(history(emptyMap(), emptyList()))
                render(scene, "confirmed-empty-history-$width")
                val visibleTexts = texts(semanticsNodes(scene))
                assertTrue("暂无存档历史" in visibleTexts)
                assertFalse("正在读取存档历史…" in visibleTexts)
                assertFalse("archive-loading-scrim" in bounds.elements)
                assertFalse("archive-loading-panel" in bounds.elements)
            } finally { scene.close() }
        }
    }

    @Test fun retainedCallbacksReadNewArchiveCapabilitiesAndNeverKeepAnOldGameSource() {
        val host = Host(state(history()))
        val interactions = SharedHomeInteractions({ host.state }, { host })
        val retainedUpload = interactions::upload
        val retainedRestore = interactions::restore
        retainedUpload(); retainedRestore()
        assertEquals(listOf("upload", "restore"), host.calls)
        host.calls.clear()
        val transitions = listOf(
            host.state.copy(archiveLoading = true),
            state(history(emptyMap(), emptyList())),
            state(history(), verified = false),
            state(null).copy(game = SharedGameIdentity("另一游戏", "1.0")),
            state(history()).copy(pageActive = false),
            state(history()).copy(busy = true),
        )
        for (next in transitions) {
            host.state = next
            repeat(3) { retainedUpload(); retainedRestore() }
            assertTrue(host.calls.isEmpty())
        }
        host.state = state(history(local = emptyMap()))
        retainedUpload(); retainedRestore()
        assertEquals(listOf("restore"), host.calls)
    }

    private class Observation : SharedHomeLayoutObserver, SharedHistoryLayoutObserver {
        val elements = mutableMapOf<String, Rect>()
        var origin = Offset.Zero
        var layout: SharedHistoryCanvasLayout? = null
        var viewport: Rect? = null
        override fun element(name: String, boundsInRoot: Rect) { elements[name] = boundsInRoot }
        override fun canvas(positionInRoot: Offset, layout: SharedHistoryCanvasLayout) {
            origin = positionInRoot; this.layout = layout
        }
        override fun viewport(boundsInRoot: Rect, scrollState: ScrollState) { viewport = boundsInRoot }
    }

    private fun scene(width: Int, host: Host, bounds: Observation, height: Int = 757) =
        ImageComposeScene(width = width, height = height, density = Density(1f)) {
            CompositionLocalProvider(LocalSharedHomeLayoutObserver provides bounds,
                LocalSharedHistoryLayoutObserver provides bounds) { SharedHomeScreen(host.state, host) }
        }

    private fun assertArchiveButtonEnabled(scene: ImageComposeScene, bounds: Observation, action: String, enabled: Boolean) {
        val button = semanticsNodes(scene).single {
            it.config.contains(SemanticsActions.OnClick) && it.boundsInRoot == bounds.elements.getValue(action)
        }
        assertEquals(!enabled, button.config.contains(SemanticsProperties.Disabled), "$action capability")
    }

    private fun clickArchives(scene: ImageComposeScene, bounds: Observation) {
        click(scene, bounds.elements.getValue("upload").center)
        click(scene, bounds.elements.getValue("restore").center)
    }

    private fun revealCloudLane(scene: ImageComposeScene, bounds: Observation, screenshot: String) {
        val viewport = checkNotNull(bounds.viewport)
        if (viewport.width >= checkNotNull(bounds.layout).width) return
        scene.sendPointerEvent(PointerEventType.Scroll, viewport.center, scrollDelta = Offset(80f, 0f))
        render(scene, screenshot)
    }

    private fun click(scene: ImageComposeScene, point: Offset) {
        scene.sendPointerEvent(PointerEventType.Press, point)
        scene.sendPointerEvent(PointerEventType.Release, point)
    }

    private fun assertDisabledFill(image: BufferedImage, bounds: Rect, context: String) {
        var disabledPixels = 0
        var pixels = 0
        for (y in bounds.top.toInt() until bounds.bottom.toInt()) {
            for (x in bounds.left.toInt() until bounds.right.toInt()) {
                if (image.getRGB(x, y) and 0xffffff == 0xf9fafc) disabledPixels++
                pixels++
            }
        }
        assertTrue(disabledPixels > pixels / 2, "The existing button has its disabled background: $context")
    }

    /** The pinned Compose version has no public ImageComposeScene semantics accessor. */
    private fun semanticsNodes(scene: ImageComposeScene): List<SemanticsNode> {
        val backing = ImageComposeScene::class.java.getDeclaredField("scene").run { isAccessible = true; get(scene) }
        val root = backing.javaClass.getDeclaredField("mainOwner").run { isAccessible = true; get(backing) }
        val owner = root.javaClass.getMethod("getSemanticsOwner").invoke(root) as SemanticsOwner
        return descendants(owner.unmergedRootSemanticsNode)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun texts(nodes: List<SemanticsNode>) = nodes.flatMap {
        it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text }
    }

    private fun render(scene: ImageComposeScene, name: String): BufferedImage {
        repeat(4) { scene.render(++frame * 16_000_000).close() }
        return scene.render(++frame * 16_000_000).use { image ->
            val file = Path.of("build/reports/shared-home-availability", "$name.png")
            Files.createDirectories(file.parent)
            val nodes = semanticsNodes(scene)
            Files.writeString(file.resolveSibling("$name.semantics.txt"), texts(nodes).joinToString("\n") +
                "\n\nACTIONS\n" + nodes.filter { it.config.contains(SemanticsActions.OnClick) }.joinToString("\n") {
                    "${texts(descendants(it)).joinToString(" / ")}; disabled=${it.config.contains(SemanticsProperties.Disabled)}"
                })
            image.encodeToData(EncodedImageFormat.PNG)!!.use { data ->
                Files.write(file, data.bytes)
                ImageIO.read(ByteArrayInputStream(data.bytes))
            }
        }
    }
}
