package pdsync

import java.io.IOException
import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class SimpleSaveRetentionTest {
 @TempDir lateinit var root:Path

 private class Store:SimpleSaveStore {
  var tip:String?=null
  val nodes=mutableMapOf<String,SaveNode>()
  val objects=mutableMapOf<String,ByteArray>()
  val deletions=mutableMapOf<String,SaveDeletion>()
  val events=mutableListOf<String>()
  var failLatest=false
  var onNode:((String)->Unit)?=null
  override fun latest()=tip
  override fun node(hashId:String):SaveNode? {onNode?.invoke(hashId);return nodes[hashId]}
  override fun deletion(id:String)=deletions[id]
  override fun markDeleted(deletion:SaveDeletion) {
   events+="tombstone:${deletion.target}"
   deletions.putIfAbsent(deletion.target,deletion)
  }
   override fun deleteObject(hashId:String) {
    assertNotNull(deletions[hashId], "ZIP deletion must follow its tombstone")
    events+="delete:$hashId"
    objects.remove(hashId)
  }
  override fun createObject(hashId:String,bytes:ByteArray)=objects.putIfAbsent(hashId,bytes)==null
  override fun createNode(node:SaveNode)=nodes.putIfAbsent(node.hashId,node)==null
  override fun setLatest(hashId:String) {
   if(failLatest) throw IOException("latest failed")
   events+="latest:$hashId"
   tip=hashId
  }
  override fun objectBytes(hashId:String)=objects.getValue(hashId)
  override fun rename(node:SaveNode) {nodes[node.hashId]=node}

  fun seed(vararg automatic:Boolean):List<SaveNode> {
   var parent:String?=null
   return automatic.mapIndexed { index, auto ->
    val id=contentSha256(snapshot(index+1).files)
    SaveNode(id,parent,"$index",automaticBackup=auto).also {
     nodes[id]=it;objects[id]=snapshot(index+1).zip;parent=id;tip=id
    }
   }
  }
 }
 private companion object {
  fun snapshot(n:Int)=SaveUpload(mapOf("slot" to hash("save$n".encodeToByteArray())),byteArrayOf(n.toByte()),"save$n")
 }
 private fun sync(store:Store):SimpleSaveSync {
  val result=SimpleSaveSync(store,root.resolve("baseline"))
  store.tip?.let(result::acceptBaseline)
  return result
 }
  private fun SimpleSaveSync.publish(n:Int,auto:Boolean=false)=
   upload({},{snapshot(n)},automaticBackup=auto) as SaveUploadResult.Complete
 private fun history(store:Store)=SimpleSaveProtocol.history(store,store.tip).map {it.hashId}
 private fun assertRemoved(store:Store,vararg nodes:SaveNode) {
  nodes.forEach {
   assertNotNull(store.deletions[it.hashId])
   assertFalse(it.hashId in store.objects)
  }
 }

 @Test fun manualUploadRemovesOnlyTrailingAutomaticBackups() {
  val store=Store()
  val (a,b,c,d)=store.seed(false,false,true,true)
   val result=sync(store).publish(5)
   val e=result.node
   assertEquals(listOf(e.hashId,b.hashId,a.hashId),history(store))
   assertEquals(listOf(e,b,a),result.knownHistory(listOf(d,c,b,a)))
  assertRemoved(store,c,d)
  assertTrue(a.hashId in store.objects && b.hashId in store.objects && e.hashId in store.objects)
  assertTrue(store.events.indexOf("latest:${e.hashId}") < store.events.indexOf("tombstone:${d.hashId}"))
 }

 @Test fun automaticUploadKeepsNewestThree() {
  val store=Store()
  val (a,b,c,d)=store.seed(false,true,true,true)
   val result=sync(store).publish(5,true)
   val e=result.node
   assertEquals(listOf(e.hashId,d.hashId,c.hashId,a.hashId),history(store))
   assertEquals(history(store),result.knownHistory(listOf(d,c,b,a)).map {it.hashId})
  assertRemoved(store,b)
  listOf(a,c,d,e).forEach {assertTrue(it.hashId in store.objects)}
 }

 @Test fun manualCleanupStopsAtFirstManualEvenWithOlderAutomatic() {
  val store=Store()
  val (a,b,c,d)=store.seed(true,false,true,true)
   val e=sync(store).publish(5).node
  assertEquals(listOf(e.hashId,b.hashId,a.hashId),history(store))
  assertRemoved(store,c,d)
  assertTrue(a.hashId in store.objects)
  assertNull(store.deletions[a.hashId])
 }

 @Test fun automaticLimitSpansManualNodesAndTombstoneRedirects() {
  val store=Store()
  val seeded=store.seed(true,false,true,true,false,true)
  val a=seeded[0];val b=seeded[1];val c=seeded[2];val d=seeded[3];val e=seeded[4];val f=seeded[5]
  // Simulate a previously deleted manual record between active ancestors.
  store.deletions[e.hashId]=SaveDeletion(e.hashId,e.parentId)
   val g=sync(store).publish(7,true).node
  assertEquals(listOf(g.hashId,f.hashId,d.hashId,b.hashId),history(store))
  assertRemoved(store,a,c)
  listOf(b,d,f,g).forEach {assertTrue(it.hashId in store.objects)}
  assertNull(store.deletions[b.hashId])
 }

 @Test fun conflictAndFailedLatestDoNotPrune() {
  val store=Store()
  val initial=store.seed(false,true,true,true)
  val sync=sync(store)
  sync.acceptBaseline(initial.first().hashId)
  assertIs<SaveUploadResult.Conflict>(sync.upload({},{snapshot(5)}))
  assertTrue(store.deletions.isEmpty())
  assertTrue(initial.all {it.hashId in store.objects})
  sync.acceptBaseline(initial.last().hashId)
  store.failLatest=true
  assertFailsWith<IOException> {sync.publish(5)}
  assertTrue(store.deletions.isEmpty())
  assertTrue(initial.all {it.hashId in store.objects})
  assertEquals(initial.last().hashId,store.tip)
 }
 @Test fun keptMetadataAndPointersRemainAndBothRetentionModesSkipIt() {
  for(auto in listOf(false,true)) {
   val store=Store();val seeded=store.seed(false,true,true,true)
   val kept=seeded[1];val sync=sync(store)
   val zip=store.objectBytes(kept.hashId).clone();val tip=store.tip;val baseline=sync.baseline()
   SimpleSaveProtocol.keep(store,kept.hashId)
   assertEquals(kept.copy(automaticBackup=false),store.nodes[kept.hashId])
   assertContentEquals(zip,store.objectBytes(kept.hashId))
   assertEquals(tip,store.tip);assertEquals(baseline,sync.baseline())
   SimpleSaveProtocol.keep(store,kept.hashId)
   sync.publish(5,auto)
   assertNull(store.deletions[kept.hashId]);assertContentEquals(zip,store.objectBytes(kept.hashId))
  }
 }
 @Test fun freshVictimFlagStopsRemainingCleanup() {
  val store=Store();val seeded=store.seed(false,true,true,true)
  val victim=seeded[1]
  var reads=0
  store.onNode={id->if(id==victim.hashId && ++reads==2)store.nodes[id]=store.nodes.getValue(id).copy(automaticBackup=false)}
  val result=sync(store).publish(5)
  assertEquals(result.node.hashId,store.tip)
  assertNull(store.deletions[victim.hashId])
  assertTrue(seeded.all {it.hashId in store.objects})
 }
}
