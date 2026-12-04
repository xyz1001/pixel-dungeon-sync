package pdsync.presentation

import pdsync.i18n.CoreMessages
import pdsync.i18n.UiLocale
import java.time.format.FormatStyle
import pdsync.AppendCommit
import pdsync.CommitGraph
import pdsync.SyncHistory
import pdsync.contentSha256
import pdsync.Shattered
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.PriorityQueue

data class HistoryNode(
 val id: String, val snapshotId: String?, val name: String, val time: String,
 val detail: String, val status: String, val column: Int, val row: Int,
 val dirty: Boolean = false, val selectable: Boolean = false, val cloudHead: Boolean = false,
 /** Display-only content digest, never a commit/snapshot handle or operation target. */
 val contentId: String? = null,
 val automaticBackup: Boolean = false
)

/** sameContent is a display-only content match, never an operation or ancestry edge. */
data class HistoryEdge(val fromId: String, val toId: String, val dashed: Boolean = false, val sameContent: Boolean = false)

/** Pure rendering model. Paging and rendering never export saves or refresh a comparison. */
data class HistoryPresentation(
 val nodes: List<HistoryNode>, val edges: List<HistoryEdge>, val page: Int,
 val pages: Int, val rows: Int, val cloudCount: Int, val localEmpty: Boolean
) {
 companion object {
  /** Pages contain complete time rows, so equal-time cloud/local pairs cannot be split. */
  const val PAGE_SIZE = 20

  @JvmStatic fun time(value: String?): String = instant(value)?.let {
   DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(UiLocale.formattingLocale()).withZone(ZoneId.systemDefault()).format(it)
  } ?: CoreMessages.TIME_UNKNOWN.text()

  private fun slots(value: Int?): String = if (value == 1) CoreMessages.ONE_SLOT.text() else CoreMessages.TEXT_1_S_SLOTS.text(value?.toString() ?: "?")

  private fun instant(value: String?): Instant? = value?.let { runCatching { Instant.parse(it) }.getOrNull() }

  /**
   * A record belongs to its own operation, not the age of the save files it contains. Older
   * ordinary snapshots can approximate that time with their capture. Restore, resolution and
   * import records may reuse an old snapshot, so its capture cannot date their new operation.
   */
  private fun recordTime(commit: AppendCommit): Instant? =
   if (commit.operation != null) instant(commit.operation.preparedAt)
   else if (commit.kind == "snapshot") instant(commit.snapshot.metadata?.capturedAt) else null

  /** Time is primary. Within a tied group, descendants precede parents and IDs settle branches. */
  private fun orderedRecords(graph: CommitGraph): List<AppendCommit> =
   graph.commits.values.groupBy(::recordTime).entries.sortedWith(compareByDescending { it.key }).flatMap { (_, group) ->
    val byId = group.associateBy { it.id }
    val remainingChildren = group.associate { it.id to 0 }.toMutableMap()
    group.forEach { child -> graph.parentIds(child).filter { it in byId }.forEach { parent ->
     remainingChildren[parent] = remainingChildren.getValue(parent) + 1
    } }
    val ready = PriorityQueue<String>()
    remainingChildren.filterValues { it == 0 }.keys.forEach(ready::add)
    val ordered = mutableListOf<AppendCommit>()
    while (ready.isNotEmpty()) {
     val child = byId.getValue(ready.remove())
     ordered += child
     graph.parentIds(child).filter { it in byId }.forEach { parent ->
      val remaining = remainingChildren.getValue(parent) - 1
      remainingChildren[parent] = remaining
      if (remaining == 0) ready.add(parent)
     }
    }
    // Verified history is acyclic; keep malformed in-memory input deterministic and visible too.
    val emitted = ordered.mapTo(mutableSetOf()) { it.id }
    ordered + group.filter { it.id !in emitted }.sortedBy { it.id }
   }

  /** A rendering key only: never a snapshot, commit, protection proof or restore authority. */
  private data class ContentIdentity(val game: String, val profile: String,
   val sha256: String, val files: Map<String, String>)

  private data class CloudGroup(val representative: AppendCommit, val members: List<AppendCommit>,
   val instant: Instant?, val cloudHead: Boolean, val content: ContentIdentity?)

  private fun contentIdentity(commit: AppendCommit): ContentIdentity? = runCatching {
   val snapshot = commit.snapshot
   val files = snapshot.files.toMap()
   require(files.isNotEmpty() && files.keys.all(Shattered::includes))
   // Do not turn an empty, malformed or partial run inventory into an equivalence class.
   val digest = contentSha256(files)
   files.keys.filter { it.startsWith("game") }.map { it.substringBefore('/') }.distinct().forEach {
    require("$it/game.dat" in files)
   }
   ContentIdentity(snapshot.game, snapshot.profile, digest, files)
  }.getOrNull()

  /** Global content groups precede paging; every retained handle is an actual original commit. */
  private fun cloudGroups(state: SyncHistory): List<CloudGroup> {
   val ordered = orderedRecords(state.graph)
   val groups = linkedMapOf<Any, MutableList<AppendCommit>>()
   ordered.forEach { commit ->
    // Invalid inventories are visible individually, never collapsed through a null key.
    val key: Any = contentIdentity(commit) ?: commit.id
    groups.getOrPut(key) { mutableListOf() }.add(commit)
   }
   val tips = state.graph.tips
   val matchingBaseline = state.displayBaselineCommit?.takeIf { it.snapshot.files == state.currentFiles }?.id
   return groups.map { (key, members) ->
    val representative = members.firstOrNull { it.id in tips }
     ?: members.firstOrNull { it.id == matchingBaseline } ?: members.first()
    CloudGroup(representative, members, recordTime(members.first()), members.any { it.id in tips }, key as? ContentIdentity)
   }
  }

  /**
   * Project every recorded parent→child relationship onto content cards. Resolve schema-3
   * parent hashes through the graph, while legacy UUID references keep their original meaning.
   * A representative is a display handle for all members, not a new ancestry claim about that
   * specific original commit. Equal bytes alone never create an edge; missing parents stay absent.
   * Hide within-card edges and deduplicate identical arrows only. Legacy returns to old content
   * may produce opposing arrows after grouping: retain both recorded relationships rather than
   * dropping evidence to manufacture a DAG. Paging only filters the projected endpoints.
   */
  private fun cloudEdges(state: SyncHistory, groups: List<CloudGroup>): List<HistoryEdge> {
   val groupIds = groups.flatMap { group -> group.members.map { it.id to group.representative.id } }.toMap()
   return state.graph.commits.values.sortedBy { it.id }.flatMap { child ->
    val to = groupIds.getValue(child.id)
    state.graph.parentIds(child).sorted().mapNotNull { parent ->
     val from = groupIds[parent]
     if (from == null || from == to) null else HistoryEdge(from, to)
    }
   }.distinct()
  }

  /** Map a saved selection for display only. Callers must retain its original operation target. */
  @JvmStatic fun representativeSnapshotId(state: SyncHistory, snapshotId: String?): String? {
   if (snapshotId == null) return null
   return cloudGroups(state).firstOrNull { group -> group.members.any { it.snapshot.id == snapshotId } }
    ?.representative?.snapshot?.id ?: snapshotId
  }

  /** Missing counts display as zero without changing the nullable save summary or game data. */
  @JvmStatic fun plays(value: Int?): String = if (value == 1) CoreMessages.ONE_GAME_PLAYED.text() else CoreMessages.TEXT_1_S_GAMES_PLAYED.text(value ?: 0)

  /**
   * Assign global rows before paging. Simple history keeps unmatched local progress at the top
   * and aligns the local baseline with its cloud record.
   *
   * Legacy history is newest-first. Equal-time children precede parents with stable IDs for
   * unrelated branches. Opposite lanes can share a row, while two
   * nodes in one lane cannot. Exact complete file maps share one cloud card, displaying the newest
   * member's record time. Local content is paired with the matching card. Only unmatched local
   * progress uses its own save-file time. Unknown times sort last.
   *
   * The history supplied by the facade is the sole source of nodes and true graph edges.
   * Cloud arrows retain all recorded cross-group member relationships, including legacy returns.
   * Off-page endpoints are omitted. Content equality alone never creates a cloud ancestry edge.
   */
  @JvmStatic fun from(state: SyncHistory, requestedPage: Int): HistoryPresentation {
   state.simple?.let {simple->
    val ordered=simple.nodes.distinctBy {it.hashId}
    val matchingCurrent=ordered.firstOrNull {it.hashId==simple.currentId}
    val baseline=ordered.firstOrNull {it.hashId==state.baseline}
    val showBaseline=simple.currentId!=null && matchingCurrent==null && baseline!=null
    // Move the extra local-progress row to the top without separating the baseline pair.
    val cloudRowOffset=if(showBaseline)1 else 0
    val all=ordered.mapIndexed {row,node->HistoryNode(
     node.hashId,node.hashId,node.name,
     node.operation?.let { time(it.preparedAt) }.orEmpty(),
     node.operation?.device?.let { pdsync.i18n.SharedMessages.DEVICE_NAME.text(it.label) }.orEmpty(),
     if(node.hashId==simple.latest)CoreMessages.CURRENT_CLOUD_BRANCH.text() else CoreMessages.CLOUD_HISTORY.text(),
     0,row+cloudRowOffset,
      selectable=true,cloudHead=node.hashId==simple.latest,contentId=node.hashId,automaticBackup=node.automaticBackup)
    }.toMutableList()
    if(showBaseline) {
     val node=requireNotNull(baseline)
     all+=HistoryNode("local-baseline",node.hashId,node.name,
      node.operation?.let { time(it.preparedAt) }.orEmpty(),
      node.operation?.device?.let { pdsync.i18n.SharedMessages.DEVICE_NAME.text(it.label) }.orEmpty(),
      CoreMessages.SYNCED_TO_CLOUD.text(),1,ordered.indexOf(node)+cloudRowOffset,contentId=node.hashId)
    }
    if(simple.currentId!=null)all+=HistoryNode("local-current",null,state.currentName,
     simple.localModifiedAt?.let { time(it) }.orEmpty(),simple.localDevice?.let { pdsync.i18n.SharedMessages.DEVICE_NAME.text(it.label) }.orEmpty(),
     if(matchingCurrent!=null)CoreMessages.SYNCED_TO_CLOUD.text() else CoreMessages.NOT_SYNCED_TO_CLOUD.text(),
     1,ordered.indexOf(matchingCurrent).coerceAtLeast(0),
     dirty=matchingCurrent==null,contentId=simple.currentId)
    val totalRows=maxOf(1,all.maxOfOrNull {it.row+1}?:0)
    val pages=maxOf(1,(totalRows+PAGE_SIZE-1)/PAGE_SIZE);val page=requestedPage.coerceIn(0,pages-1)
    val shown=all.filter {it.row/PAGE_SIZE==page}.map {it.copy(row=it.row%PAGE_SIZE)};val ids=shown.map {it.id}.toSet()
    val edges=ordered.mapNotNull {n->n.parentId?.takeIf {it in ids && n.hashId in ids}?.let {HistoryEdge(it,n.hashId)}}.toMutableList()
    // Content associations and local progress are displayed only with both endpoints visible.
    if("local-current" in ids && matchingCurrent?.hashId in ids)
     edges+=HistoryEdge("local-current",requireNotNull(matchingCurrent).hashId,sameContent=true)
    if("local-baseline" in ids && baseline?.hashId in ids)
     edges+=HistoryEdge("local-baseline",requireNotNull(baseline).hashId,sameContent=true)
    if("local-baseline" in ids && "local-current" in ids)
     edges+=HistoryEdge("local-baseline","local-current",dashed=true)
    return HistoryPresentation(shown,edges,page,pages,maxOf(1,shown.maxOfOrNull {it.row+1}?:1),ordered.size,simple.currentId==null)
   }
   data class TimedNode(val node: HistoryNode, val instant: Instant?)
   val groups = cloudGroups(state)
   val allCloud = groups.map { it.representative }
   val cloudOrder = allCloud.mapIndexed { index, commit -> commit.id to index }.toMap()
   val baseline = state.displayBaselineCommit
   val baselineGroup = baseline?.let { original -> groups.firstOrNull { group -> group.members.any { it.id == original.id } } }
   // File-map equality permits display association even after reinstall loses verification caches.
   // It does not prove cloud protection, establish a baseline, or authorize any operation.
   val matchingCurrent = if (state.currentFiles.isEmpty()) null else
    baselineGroup?.takeIf { it.content != null && it.representative.snapshot.files == state.currentFiles }
     ?: groups.firstOrNull { it.content != null && it.representative.snapshot.files == state.currentFiles }
   val all = mutableListOf<TimedNode>()
   groups.forEach { group ->
    val commit = group.representative
    val snapshot = commit.snapshot
    val recordedAt = group.instant
    all += TimedNode(HistoryNode(
     commit.id, snapshot.id,
     state.aliases[snapshot.id]?.takeIf(String::isNotBlank)
      ?: snapshot.directoryMetadata?.displayName?.takeIf(String::isNotBlank)
      ?: CoreMessages.SAVE_1_S.text((group.content?.sha256 ?: commit.id).take(6)),
     time(recordedAt?.toString()),
     CoreMessages.SOURCE_AND_SLOTS.text(snapshot.metadata?.device?.label ?: CoreMessages.UNKNOWN_SOURCE.text(), slots(snapshot.saveVersions?.runs?.size)),
     if (group.cloudHead && groups.count { it.cloudHead }==1) CoreMessages.CURRENT_CLOUD_BRANCH.text() else CoreMessages.CLOUD_HISTORY.text(),
     0, 0, selectable = true, cloudHead = group.cloudHead
    ), recordedAt)
   }
   if (state.localNodeCount > 0) {
    val recordedAt = if (matchingCurrent != null) matchingCurrent.instant
     else state.summary?.slots?.values?.mapNotNull(::instant)?.maxOrNull()
    all += TimedNode(HistoryNode(
     "local-current", null, state.currentName.ifBlank { CoreMessages.CURRENT_LOCAL.text() }, time(recordedAt?.toString()),
     CoreMessages.SLOTS_AND_PLAYS.text(slots(state.summary?.slots?.size), plays(state.summary?.plays)),
     if (matchingCurrent != null) CoreMessages.SYNCED_TO_CLOUD.text() else CoreMessages.NOT_SYNCED_TO_CLOUD.text(), 1, 0, dirty = matchingCurrent == null
    ), recordedAt)
   }
   if (state.localNodeCount == 2 && baseline != null) {
    val snapshot = baseline.snapshot
    val recordedAt = baselineGroup?.instant ?: recordTime(baseline)
    all += TimedNode(HistoryNode(
     "local-baseline", snapshot.id,
     state.aliases[snapshot.id]?.takeIf(String::isNotBlank)
      ?: snapshot.directoryMetadata?.displayName?.takeIf(String::isNotBlank) ?: CoreMessages.SYNC_BASELINE.text(),
     time(recordedAt?.toString()), slots(snapshot.saveVersions?.runs?.size), CoreMessages.SYNCED_TO_CLOUD.text(), 1, 0
    ), recordedAt)
   }
   val ordered = all.sortedWith(compareByDescending<TimedNode> { it.instant }.thenBy { it.node.column }
    .thenBy { cloudOrder[it.node.id] ?: Int.MAX_VALUE }.thenBy { it.node.id })
   val globalRows = mutableListOf<MutableList<HistoryNode>>()
   var groupStart = 0
   var previous: Instant? = null
   ordered.forEachIndexed { index, entry ->
    if (index == 0 || entry.instant != previous) {
     groupStart = globalRows.size
     previous = entry.instant
    }
    // Identical file contents share the cloud row despite device timestamp precision differences.
    // This is a visual pairing only, never an invented upload/restore edge or baseline mutation.
    val matchingId = when (entry.node.id) {
     "local-current" -> matchingCurrent?.representative?.id
     "local-baseline" -> baselineGroup?.representative?.id
     else -> null
    }
    val matchedRow = matchingId?.let { id ->
     globalRows.indexOfFirst { row -> row.any { it.id == id } }
      .takeIf { it >= 0 && globalRows[it].none { node -> node.column == 1 } }
    }
    // Clouds are emitted first within a time group, so only the local lane can reuse a row.
    val existing = matchedRow ?: if (entry.node.column == 1) (groupStart until globalRows.size).firstOrNull { row ->
     globalRows[row].none { it.column == entry.node.column }
    } else null
    val row = existing ?: globalRows.size.also { globalRows.add(mutableListOf()) }
    globalRows[row] += entry.node.copy(row = row)
   }
   val pages = maxOf(1, (globalRows.size + PAGE_SIZE - 1) / PAGE_SIZE)
   val page = requestedPage.coerceIn(0, pages - 1)
   val firstRow = page * PAGE_SIZE
   val pageRows = globalRows.drop(firstRow).take(PAGE_SIZE)
   val nodes = pageRows.flatten().map { it.copy(row = it.row - firstRow) }
   val visible = nodes.map { it.id }.toSet()
   val edges = mutableListOf<HistoryEdge>()
   edges += cloudEdges(state, groups).filter { it.fromId in visible && it.toId in visible }
   if (state.localNodeCount > 0 && baseline != null && (state.clean || state.localNodeCount == 2)) {
    val local = if (state.localNodeCount == 2) "local-baseline" else "local-current"
    if (local in visible && baseline.id in visible) when (state.baselineDirection) {
     "upload" -> edges += HistoryEdge(local, baseline.id)
     // Restore provenance stays in state; the cross-lane arrow describes matching content.
     "restore" -> edges += HistoryEdge(local, baseline.id, sameContent = true)
    }
   }
   // Exact file-map equality is the canonical content hash input (no time/name/device metadata).
   // Show a local-to-cloud content match, never infer an upload/restore event or mutate the DAG.
   for ((localId, cloud) in listOf("local-current" to matchingCurrent?.representative,
    "local-baseline" to baselineGroup?.representative)) {
    if (cloud != null && localId in visible && cloud.id in visible &&
     edges.none { setOf(it.fromId, it.toId) == setOf(localId, cloud.id) }) {
     edges += HistoryEdge(localId, cloud.id, sameContent = true)
    }
   }
   if ("local-baseline" in visible && "local-current" in visible) {
    edges += HistoryEdge("local-baseline", "local-current", true)
   }
   return HistoryPresentation(nodes, edges, page, pages, maxOf(1, pageRows.size),
    allCloud.size, state.localNodeCount == 0)
  }
 }
}
