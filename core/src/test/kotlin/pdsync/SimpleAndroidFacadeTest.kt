package pdsync

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pdsync.android.app.*
import kotlin.io.path.*
import kotlin.test.*

/** Real restore, same-content no-op, and concurrent branches have distinct assertions. */
class SimpleAndroidFacadeTest {
 @TempDir lateinit var temp:Path
 private var sequence=0
 private val identity=AndroidGameIdentity("com.shatteredpixel.shatteredpixeldungeon","Synthetic Shattered","a".repeat(64),AndroidSaveCapabilities(802,896))
 private val connection=AndroidConnection("https://dav.example.test/synthetic/","synthetic","test-only","hero")
 private fun files(turn:Int=1)=linkedMapOf("game1/game.dat" to """{"version":896,"init_ver":896,"turn":$turn}""".encodeToByteArray(),"game1/depth1.dat" to byteArrayOf(turn.toByte()))
  private inner class Bridge(initial:Map<String,ByteArray> = files()):AndroidGameBridge {
  var content=initial.toMutableMap();var exports=0;var restores=0;var afterExport:(()->Unit)?=null;var afterRestore:(()->Unit)?=null
   var archiveMode=false;var archiveFailure:Exception?=null;var archiveExports=0;var sentArchive:ByteArray?=null
   var observationSupported=true
   override fun supportsWholeSaveTree()=true
   fun tree():Map<String,ByteArray> {
    val entries=linkedMapOf<String,ByteArray>()
    content.forEach { (name,bytes) ->
     var parent=name.substringBeforeLast('/',"")
     while(parent.isNotEmpty()) {entries["$parent/"]=byteArrayOf();parent=parent.substringBeforeLast('/',"")}
     entries[name]=bytes
    }
    return entries
   }
   override fun exportArchive():ByteArray {
    archiveFailure?.let {throw it}
    archiveExports++;exports++;return WholeSaveTree.encode(tree()).also {sentArchive=it;afterExport?.also {afterExport=null}?.invoke()}
  }
  var targetChanged=false;var failRestore=false;var targetReads=0
  val target=AndroidGameTarget(identity,"synthetic-896",896,"b".repeat(64),"c".repeat(64))
  override fun targetGame():AndroidGameTarget {targetReads++;return if(targetChanged)target.copy(apkSha256="d".repeat(64)) else target}
  override fun exportTo(emptyDestination:Path) {
   exports++;content.forEach {(name,bytes)->val p=emptyDestination.resolve(name);p.parent.createDirectories();p.writeBytes(bytes)}
   afterExport?.also {afterExport=null}?.invoke()
  }
  override fun restoreFrom(preparedDirectory:Path,expectedCurrentFiles:Map<String,String>)=error("unexpected fallback restore")
  override fun restoreVerified(snapshot:Snapshot,expectedCurrentFiles:Map<String,String>):AndroidRestoreReceipt {
    require(WholeSaveTree.hashes(tree())==expectedCurrentFiles)
    restores++;check(!failRestore) {"Synthetic helper unavailable"};content=WholeSaveTree.decode(snapshot.zip).filterKeys {!it.endsWith('/')}.toMutableMap()
   afterRestore?.also {afterRestore=null}?.invoke()
    return AndroidRestoreReceipt(targetGame(),snapshot.manifest.files,content.values.sumOf {it.size.toLong()},true)
  }
   override fun readSnapshot()=if(!observationSupported)null else AndroidSaveObservation(targetGame(),content.mapValues {(name,bytes)->AndroidSaveFile(hash(bytes),bytes.size.toLong(),if(name=="rankings.dat")1700000100000 else 1700000000000)},content.filterKeys {it.endsWith("/game.dat") || it=="rankings.dat"})
 }
  private class Store:SimpleSaveStore {
    var tip:String?=null;val nodes=linkedMapOf<String,SaveNode>();val objects=linkedMapOf<String,ByteArray>();val calls=mutableListOf<String>();val renames=mutableListOf<SaveNode>()
   val deletions=mutableMapOf<String,SaveDeletion>()
   override fun deletion(id:String)=deletions[id]
   override fun markDeleted(deletion:SaveDeletion) {deletions[deletion.target]=deletion}
  override fun latest():String? {calls+="GET latest";return tip}
  override fun node(hashId:String):SaveNode? {calls+="GET metadata";return nodes[hashId]}
  override fun createObject(hashId:String,bytes:ByteArray):Boolean {calls+="PUT zip";return objects.putIfAbsent(hashId,bytes)==null}
  override fun createNode(node:SaveNode):Boolean {calls+="PUT metadata";return nodes.putIfAbsent(node.hashId,node)==null}
  override fun setLatest(hashId:String){calls+="PUT latest";tip=hashId}
   override fun objectBytes(hashId:String):ByteArray {calls+="GET zip";return objects.getValue(hashId)}
    override fun rename(node:SaveNode) {renames+=node;nodes[node.hashId]=SimpleSaveSync.decode(SimpleSaveSync.encode(node))}
 }
   private fun facade(bridge:Bridge,store:Store)=AndroidSyncFacade(temp.resolve("work-${sequence++}"),connection,bridge,identity,null,suppliedSimpleStore=store)
   @Test fun reuploadedDeletedContentCanBeMatchedRenamedAndRestored() {
    val store=Store();val bridge=Bridge();val f=facade(bridge,store)
    val original=requireNotNull(f.upload(f.inspectHome()).snapshotId)
    f.deleteHistory(f.inspectHomeHistory(),original)
    val replacement=requireNotNull(f.upload(f.inspectHome()).snapshotId)
    assertNotEquals(original,replacement);assertNotNull(store.deletions[original])
    val inspection=f.inspectHomeHistory();val history=f.historyPresentation(inspection)
    assertEquals("IDENTICAL",inspection.kind);assertTrue(history.clean)
    assertEquals(replacement,history.baseline);assertEquals(replacement,HistoryNamePresentation.currentCloudId(history))
    f.renameCurrent(inspection,"replacement")
    assertEquals("replacement",store.nodes.getValue(replacement).name)
    bridge.content=files(2).toMutableMap()
    val zip=store.objects.getValue(replacement)
    store.objects[replacement]=WholeSaveTree.encode(bridge.tree())
    assertFails {f.restoreSelected(f.inspectHomeHistory(),replacement,true)}
    assertEquals(0,bridge.restores)
    store.objects[replacement]=zip
    val restored=f.restoreSelected(f.inspectHomeHistory(),replacement,true)
    assertEquals(replacement,f.historyPresentation(requireNotNull(restored.refreshedInspection)).baseline)
    files().forEach {(name,bytes)->assertContentEquals(bytes,bridge.content.getValue(name))}
   }
   @Test fun renameKeepsRawParentAndStaleCurrentRenameStaysLocal() {
    val store=Store();val bridge=Bridge();val f=facade(bridge,store)
    val first=requireNotNull(f.upload(f.inspectHome()).snapshotId)
    bridge.content=files(2).toMutableMap();val second=requireNotNull(f.upload(f.inspectHome()).snapshotId)
    f.deleteHistory(f.inspectHomeHistory(),first)
    val observed=f.inspectHomeHistory()
    f.renameHistory(observed,second,"cloud")
    assertEquals(first,store.nodes.getValue(second).parentId)
    store.deletions[second]=SaveDeletion(second,first)
    f.renameCurrent(observed,"local")
    assertEquals("cloud",store.nodes.getValue(second).name)
    assertEquals("local",f.historyPresentation(f.inspectHome()).currentName)
   }
   @Test fun staleInspectionCannotRestoreOrRenameDeletedHistory() {
    val store=Store();val bridge=Bridge();val f=facade(bridge,store)
    val first=requireNotNull(f.upload(f.inspectHome()).snapshotId)
    bridge.content=files(2).toMutableMap();val second=requireNotNull(f.upload(f.inspectHome()).snapshotId)
    val observed=f.inspectHomeHistory();val exports=bridge.exports
    f.deleteHistory(observed,first)
    assertEquals(exports,bridge.exports);assertEquals(0,bridge.restores);assertTrue(first in store.objects)
    assertFails {f.restoreSelected(observed,first,true)}
    assertFails {f.renameHistory(observed,first,"deleted")}
    val nodes=f.historyPresentation(f.inspectHomeHistory()).simple!!.nodes
    assertEquals(listOf(second),nodes.map {it.hashId});assertNull(nodes.single().parentId)
   }
  @Test fun renameCurrentWritesOnlyWhenCurrentContentMatchesObservedCloudNode() {
   val store=Store();val bridge=Bridge();val f=facade(bridge,store)
   val id=requireNotNull(f.upload(f.inspectHome()).snapshotId)
   val original=store.nodes.getValue(id)
   f.renameCurrent(f.inspectHome(),"Matched")
   assertEquals(listOf(original.copy(name="Matched")),store.renames)
   bridge.content=files(2).toMutableMap()
   f.renameCurrent(f.inspectHome(),"Local only")
   assertEquals(1,store.renames.size)
   assertEquals(original.copy(name="Matched"),store.nodes.getValue(id))
   assertEquals("Local only",f.historyPresentation(f.inspectHome()).currentName)
  }
  @Test fun namePresentationCopiesOnlyNamesAndKeepsOriginalEvidence() {
   val store=Store();val bridge=Bridge();val f=facade(bridge,store)
   val first=requireNotNull(f.upload(f.inspectHome()).snapshotId)
   bridge.content=files(2).toMutableMap();val last=requireNotNull(f.upload(f.inspectHome()).snapshotId)
   val original=f.historyPresentation(f.inspectHomeHistory());val nodes=original.simple!!.nodes
   val view=HistoryNamePresentation.display(original,mapOf(first to "cloud"),"local")
   assertEquals("cloud",view.simple!!.nodes[1].name);assertEquals("local",view.currentName)
   assertEquals(nodes[1].copy(name="cloud"),view.simple!!.nodes[1]);assertEquals(nodes[0],view.simple!!.nodes[0])
   assertEquals("",original.simple!!.nodes[1].name);assertEquals("",original.currentName)
   assertSame(original.graph,view.graph);assertSame(original.currentFiles,view.currentFiles)
   assertEquals(original.simple!!.localModifiedAt,view.simple!!.localModifiedAt);assertEquals(original.simple!!.localDevice,view.simple!!.localDevice)
   assertEquals(last,HistoryNamePresentation.currentCloudId(original))
   bridge.content=files(3).toMutableMap();assertNull(HistoryNamePresentation.currentCloudId(f.historyPresentation(f.inspectHomeHistory())))
  }
  @Test fun renamedHistoryIsReadFreshForAncestorAndTipAndCanBeCleared() {
   val store=Store();val bridge=Bridge();val f=facade(bridge,store)
   val first=requireNotNull(f.upload(f.inspectHome()).snapshotId)
   bridge.content=files(2).toMutableMap();val last=requireNotNull(f.upload(f.inspectHome()).snapshotId)
   val originals=store.nodes.toMap();val observed=f.inspectHomeHistory()
   f.renameHistory(observed,first,"Ancestor")
   assertEquals(listOf(last),f.historyPresentation(f.inspectHome()).simple!!.nodes.map {it.hashId})
   var nodes=f.historyPresentation(f.inspectHomeHistory()).simple!!.nodes
   assertEquals(listOf(last,first),nodes.map {it.hashId});assertEquals("Ancestor",nodes[1].name)
   f.renameHistory(f.inspectHomeHistory(),last,"Latest")
   val reopened=facade(bridge,store)
   nodes=reopened.historyPresentation(reopened.inspectHomeHistory()).simple!!.nodes
   assertEquals(listOf("Latest","Ancestor"),nodes.map {it.name})
   f.renameHistory(f.inspectHomeHistory(),first,"")
   assertEquals("",f.historyPresentation(f.inspectHomeHistory()).simple!!.nodes[1].name)
   assertEquals(originals.getValue(first),store.nodes.getValue(first))
   assertEquals(originals.getValue(last).copy(name="Latest"),store.nodes.getValue(last))
  }
 @Test fun localObservationTimeSurvivesHistoryAndUnknownExportDoesNotInventTime() {
  val store=Store();val bridge=Bridge().also {it.content["rankings.dat"]="{}".encodeToByteArray()};val facade=facade(bridge,store)
  val first=facade.historyPresentation(facade.inspectHome()).simple!!
   assertNull(first.localModifiedAt)
  assertEquals("Android",first.localDevice!!.label)
  val full=facade.historyPresentation(facade.inspectHomeHistory()).simple!!
  assertEquals(first.localModifiedAt,full.localModifiedAt);assertEquals(first.localDevice,full.localDevice)
  val uploaded=facade.upload(facade.inspectHome())
  assertNull(facade.historyPresentation(uploaded.refreshedInspection!!).simple!!.localModifiedAt)
  bridge.observationSupported=false
  assertNull(facade.historyPresentation(facade.inspectHome()).simple!!.localModifiedAt)
  bridge.content.clear();bridge.observationSupported=true
  assertNull(facade.historyPresentation(facade.inspectHome()).simple!!.localModifiedAt)
 }
 @Test fun changedUploadsUseTheirOwnDefaultNamesAndPreserveExplicitCurrentName() {
  val store=Store();val bridge=Bridge();val facade=facade(bridge,store)
  val ids=(1..3).map {turn->
   bridge.content=files(turn).toMutableMap()
    val expected=WholeSaveTree.contentId(WholeSaveTree.hashes(bridge.tree()))
   val id=requireNotNull(facade.upload(facade.inspectHome()).snapshotId)
   assertEquals(expected,id);assertEquals("",store.nodes.getValue(id).name)
   id
  }
  assertEquals(3,ids.toSet().size);assertEquals(3,store.nodes.size)
  store.calls.clear();assertEquals(ids.last(),facade.upload(facade.inspectHome()).snapshotId)
  assertEquals(3,store.nodes.size);assertEquals(3,store.objects.size)
  assertFalse(store.calls.any {it.startsWith("PUT ")})
  bridge.content=files(4).toMutableMap();val view=facade.inspectHome()
  facade.renameCurrent(view,"Custom name")
  val named=requireNotNull(facade.upload(view).snapshotId)
   assertEquals(WholeSaveTree.contentId(WholeSaveTree.hashes(bridge.tree())),named)
   assertEquals("Custom name",store.nodes.getValue(named).name)
   bridge.content=files(5).toMutableMap()
   val next=requireNotNull(facade.upload(facade.inspectHome()).snapshotId)
   assertEquals(named,store.nodes.getValue(next).parentId);assertEquals("",store.nodes.getValue(next).name)
   facade.renameHistory(facade.inspectHomeHistory(),next,"Renamed")
   assertEquals("Renamed",facade.historyPresentation(facade.inspectHomeHistory()).simple!!.nodes.first().name)
   assertEquals("Custom name",store.nodes.getValue(named).name)
 }
 @Test fun uploadHistoryRestoreUsesOnlyNewLayout() {
  val store=Store();val bridge=Bridge();val facade=facade(bridge,store)
  val initial=facade.inspectHome();store.calls.clear();val exports=bridge.exports
  val first=facade.upload(initial);assertFalse(first.isConflict);assertTrue(first.configurationComplete)
  assertEquals(exports+1,bridge.exports)
  assertEquals(listOf("GET latest","PUT zip","PUT metadata","PUT latest"),store.calls)
   val firstId=requireNotNull(first.snapshotId)
   val operation=assertNotNull(store.nodes.getValue(firstId).operation)
   assertEquals("Android",operation.device.label)
   facade.renameHistory(firstId,"First")
   assertEquals(operation,store.nodes.getValue(firstId).operation)
  bridge.content=files(2).toMutableMap();val view=facade.inspectHome();store.calls.clear()
  val second=facade.upload(view);assertEquals(firstId,store.nodes.getValue(requireNotNull(second.snapshotId)).parentId)
  val history=facade.historyPresentation(requireNotNull(second.refreshedInspection));assertEquals(2,history.simple!!.nodes.size)
  store.calls.clear();val restored=facade.restoreSelected(requireNotNull(second.refreshedInspection),firstId,true)
  assertFalse(restored.isConflict,"successful historical restore is not an upload conflict")
  assertTrue(requireNotNull(restored.refreshedInspection).isOverwriteConflict,"explicit later upload still needs confirmation")
  assertEquals(second.snapshotId,store.tip,"restore must not publish or switch latest")
   assertEquals(listOf("GET metadata","GET zip"),store.calls);assertEquals(1,bridge.restores)
  assertEquals(files().keys,bridge.content.keys);files().forEach {(name,bytes)->assertContentEquals(bytes,bridge.content.getValue(name))}
  val forbidden=Files.walk(temp).use {paths->paths.filter {it.fileName.toString() in setOf("known","observations","history")}.toList()}
  assertTrue(forbidden.isEmpty(),"no old history database or local archive")
 }
 @Test fun directArchiveUploadsSameBytesWithoutFilesystemExportAndRestores() {
  val store=Store();val bridge=Bridge().also {it.archiveMode=true};val facade=facade(bridge,store)
  val first=facade.upload(facade.inspectHome());val id=requireNotNull(first.snapshotId)
   assertEquals(2,bridge.exports);assertEquals(2,bridge.archiveExports)
   assertContentEquals(WholeSaveTree.encode(bridge.tree()),store.objects.getValue(id))
   assertEquals(WholeSaveTree.contentId(WholeSaveTree.hashes(bridge.tree())),id)
  bridge.content=files(2).toMutableMap()
   facade.restoreSelected(facade.inspectHomeHistory(),id,true)
  files().forEach {(name,bytes)->assertContentEquals(bytes,bridge.content.getValue(name))}
 }
 @Test fun archiveIoFailureAndCancellationDoNotPublish() {
  for(failure in listOf(java.io.IOException("synthetic read failure"),InterruptedException())) {
   val store=Store();val bridge=Bridge().also {it.archiveMode=true};val facade=facade(bridge,store)
   val view=facade.inspectHome();bridge.archiveFailure=failure;store.calls.clear()
   assertFails {facade.upload(view)}
   assertTrue(store.calls.isEmpty());assertNull(store.tip)
  }
 }
 @Test fun homeRequestsStayConstantAndHistoryLoadsOnDemand() {
  val store=Store();val bridge=Bridge();val facade=facade(bridge,store)
  var parent:String?=null
  repeat(100) {i->val id=hash("node-$i".encodeToByteArray());store.nodes[id]=SaveNode(id,parent,"node");parent=id}
  store.tip=parent
  facade.inspectHome();assertEquals(listOf("GET latest","GET metadata"),store.calls)
  store.calls.clear();val full=facade.inspectHomeHistory()
  assertEquals(100,facade.historyPresentation(full).simple!!.nodes.size)
  assertEquals(1,store.calls.count {it=="GET latest"});assertEquals(100,store.calls.count {it=="GET metadata"})
 }
 @Test fun conflictAndExplicitConfirmationUseExistingFacade() {
  val store=Store();val a=facade(Bridge(),store);a.upload(a.inspectHome())
  val bridge=Bridge(files(3));val b=facade(bridge,store);val view=b.inspectHome()
  assertTrue(view.isOverwriteConflict);val rejected=b.upload(view);assertTrue(rejected.isConflict)
  val refreshed=requireNotNull(rejected.refreshedInspection);val old=store.tip
  val accepted=b.overwriteCloudSuccessors(refreshed,requireNotNull(refreshed.overwriteTargetSnapshotId))
   assertFalse(accepted.isConflict);assertEquals(old,store.nodes.getValue(requireNotNull(accepted.snapshotId)).parentId);assertTrue(store.nodes.containsKey(old))
    assertEquals(listOf(accepted.snapshotId,old),b.historyPresentation(requireNotNull(accepted.refreshedInspection)).simple!!.nodes.map {it.hashId})
 }
  @Test fun overwriteReceiptExcludesReplacedBranchWithoutReadingFullHistory() {
  val store=Store();val bridge=Bridge();val facade=facade(bridge,store)
  val a=facade.upload(facade.inspectHome())
  bridge.content=files(2).toMutableMap();val b=facade.upload(facade.inspectHome())
  bridge.content=files(3).toMutableMap();val c=facade.upload(facade.inspectHome())
  facade.restoreSelected(facade.inspectHomeHistory(),requireNotNull(b.snapshotId),true)
  bridge.content=files(4).toMutableMap()
  val conflict=facade.upload(facade.inspectHome())
  val view=requireNotNull(conflict.refreshedInspection);store.calls.clear()
  val e=facade.overwriteCloudSuccessors(view,requireNotNull(c.snapshotId))
  assertEquals(b.snapshotId,store.nodes.getValue(requireNotNull(e.snapshotId)).parentId)
  assertEquals(listOf(e.snapshotId),facade.historyPresentation(requireNotNull(e.refreshedInspection)).simple!!.nodes.map {it.hashId})
   assertEquals(listOf("GET latest","PUT zip","PUT metadata","PUT latest","GET metadata"),store.calls)
  assertTrue(store.nodes.containsKey(c.snapshotId));assertTrue(store.objects.containsKey(c.snapshotId))
  assertEquals(listOf(e.snapshotId,b.snapshotId,a.snapshotId),facade.historyPresentation(facade.inspectHomeHistory()).simple!!.nodes.map {it.hashId})
 }
}
