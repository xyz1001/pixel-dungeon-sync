package pdsync

import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pdsync.android.app.*
import kotlin.test.*

class AndroidWholeTreeFacadeTest {
 @TempDir lateinit var temp:Path
 private val identity=AndroidGameIdentity("com.example.app","Example","a".repeat(64),AndroidSaveCapabilities(802,896))
 private val connection=AndroidConnection("https://dav.example.test/","user","password","test")
 private class Store:SimpleSaveStore {
  var tip:String?=null
  val nodes=mutableMapOf<String,SaveNode>()
  val objects=mutableMapOf<String,ByteArray>()
  override fun latest()=tip
  override fun node(hashId:String)=nodes[hashId]
  override fun createObject(hashId:String,bytes:ByteArray)=objects.putIfAbsent(hashId,bytes)==null
  override fun createNode(node:SaveNode)=nodes.putIfAbsent(node.hashId,node)==null
  override fun setLatest(hashId:String){tip=hashId}
  override fun objectBytes(hashId:String)=objects.getValue(hashId)
 }
 private inner class Bridge:AndroidGameBridge {
  var enabled=true
  var entries=linkedMapOf("empty/" to byteArrayOf(),"custom" to byteArrayOf(7),"dir/" to byteArrayOf(),"dir/data" to byteArrayOf(1,2))
  var restores=0
  override fun supportsWholeSaveTree()=enabled
  override fun targetGame()=AndroidGameTarget(identity,"",1,"b".repeat(64))
  override fun exportArchive()=WholeSaveTree.encode(entries)
  override fun exportTo(emptyDestination:Path)=error("filtered fallback forbidden")
  override fun restoreFrom(preparedDirectory:Path,expectedCurrentFiles:Map<String,String>)=error("unverified fallback forbidden")
  override fun restoreVerified(snapshot:Snapshot,expectedCurrentFiles:Map<String,String>):AndroidRestoreReceipt {
   assertEquals(WholeSaveTree.hashes(entries),expectedCurrentFiles)
   entries=LinkedHashMap(WholeSaveTree.decode(snapshot.zip));restores++
   return AndroidRestoreReceipt(targetGame(),WholeSaveTree.hashes(entries),entries.values.sumOf {it.size.toLong()},true)
  }
 }
 private fun facade(bridge:Bridge,store:Store)=AndroidSyncFacade(temp,connection,bridge,identity,null,suppliedSimpleStore=store)
  @Test fun fullTreeRoundTripIncludesEmptyDirectoriesAndGenericFiles() {
   val bridge=Bridge();val store=Store();val facade=facade(bridge,store)
   bridge.entries.putAll(mapOf(
    "journal.dat" to byteArrayOf(2),
    "save-001.json" to byteArrayOf(3),
    "save-001.json.bak" to byteArrayOf(4),
    "save-001-levels/" to byteArrayOf(),
    "save-001-levels/depth_1_0-r1.dat" to byteArrayOf(5),
    "save-001-levels/depth_1_0-r11.dat" to byteArrayOf(6)
   ))
  val original=WholeSaveTree.hashes(bridge.entries)
  val first=facade.upload(facade.inspect())
  val id=assertNotNull(first.snapshotId)
   assertTrue(store.nodes.getValue(id).fullTree)
   assertFalse(store.nodes.getValue(id).automaticBackup)
  assertEquals(WholeSaveTree.contentId(original),id)
  bridge.entries=linkedMapOf("other" to byteArrayOf(9))
  val view=facade.inspectHomeHistory()
  facade.restoreSelected(view,id,true)
  assertEquals(original,WholeSaveTree.hashes(bridge.entries))
  assertEquals(1,bridge.restores)
  bridge.entries["custom"]=byteArrayOf(8)
  assertEquals("UPLOADED",facade.autoUpload().status)
  assertTrue(store.nodes.getValue(store.tip!!).automaticBackup)
 }
 @Test fun legacyHistoryCannotBeDestructivelyRestored() {
  val bridge=Bridge();val store=Store();val facade=facade(bridge,store)
  val id=hash("legacy".encodeToByteArray())
  store.tip=id;store.nodes[id]=SaveNode(id,null,"old")
  val view=facade.inspectHomeHistory()
  assertFalse(view.canAdoptRemote)
  assertFails {facade.restoreSelected(view,id,true)}
  assertEquals(0,bridge.restores)
 }
 @Test fun unsupportedBackendNeverFallsBackToPartialExport() {
  val bridge=Bridge();bridge.enabled=false
  val store=Store()
  assertFails {facade(bridge,store).inspect()}
  assertNull(store.tip)
 }
 @Test fun restoreRejectsChangedLocalTree() {
  val bridge=Bridge();val store=Store();val facade=facade(bridge,store)
  val id=assertNotNull(facade.upload(facade.inspect()).snapshotId)
  val view=facade.inspectHomeHistory()
  bridge.entries["other"]=byteArrayOf(3)
  assertFails {facade.restoreSelected(view,id,true)}
  assertEquals(0,bridge.restores)
 }
 @Test fun explicitEmptyBackupIsAllowedButAutomaticFirstBackupIsNot() {
  val bridge=Bridge();bridge.entries.clear();val store=Store();val facade=facade(bridge,store)
  assertEquals("UNCHANGED",facade.autoUpload().status)
  assertNull(store.tip)
  val id=assertNotNull(facade.upload(facade.inspect()).snapshotId)
  assertEquals(WholeSaveTree.contentId(emptyMap()),id)
  assertEquals("IDENTICAL",facade.inspect().kind)
 }
}
