package pdsync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SimpleSaveDeletionTest {
 @TempDir lateinit var workspace:Path
 private class Store:SimpleSaveStore {
  var head:String?=null
  val nodes=mutableMapOf<String,SaveNode>()
   val deleted=mutableMapOf<String,SaveDeletion>()
   var writes=0
  override fun latest()=head
  override fun node(hashId:String)=nodes[hashId]
  override fun deletion(id:String)=deleted[id]
  override fun markDeleted(deletion:SaveDeletion) {deleted.putIfAbsent(deletion.target,deletion)}
   override fun createObject(hashId:String,bytes:ByteArray):Boolean {writes++;return true}
   override fun createNode(node:SaveNode):Boolean {writes++;return nodes.putIfAbsent(node.hashId,node)==null}
   override fun setLatest(hashId:String) {writes++;head=hashId}
  override fun objectBytes(hashId:String)=byteArrayOf()
 }
 @Test fun redirectsAndKeepsRawNodes() {
  val a="a".repeat(64);val b="b".repeat(64);val c="c".repeat(64)
  val store=Store()
  store.nodes[a]=SaveNode(a,null,"a");store.nodes[b]=SaveNode(b,a,"b");store.nodes[c]=SaveNode(c,b,"c")
  store.head=c
  val old=store.nodes.values.toList()
  SimpleSaveProtocol.delete(store,b)
  assertEquals(b,store.nodes[c]?.parentId)
  assertEquals(a,SimpleSaveProtocol.node(store,c)?.parentId)
  assertEquals(listOf(c,a),SimpleSaveProtocol.history(store,c,old).map {it.hashId})
  assertNull(SimpleSaveProtocol.node(store,b))
  SimpleSaveProtocol.delete(store,c)
  assertEquals(a,SimpleSaveProtocol.latest(store))
  SimpleSaveProtocol.delete(store,a)
  assertNull(SimpleSaveProtocol.latest(store))
  SimpleSaveProtocol.delete(store,b)
 }
 @Test fun uncertainWriteIsReported() {
  val a="a".repeat(64)
  val store=object:SimpleSaveStore {
   var wrote=false
   override fun latest()=a
   override fun node(hashId:String)=SaveNode(a,null,"a")
   override fun deletion(id:String):SaveDeletion? {if(wrote)throw java.io.IOException();return null}
   override fun markDeleted(deletion:SaveDeletion) {wrote=true;throw java.io.IOException()}
   override fun createObject(hashId:String,bytes:ByteArray)=true
   override fun createNode(node:SaveNode)=true
   override fun setLatest(hashId:String) {}
   override fun objectBytes(hashId:String)=byteArrayOf()
  }
  assertFailsWith<SaveDeletionUnconfirmedException> {SimpleSaveProtocol.delete(store,a)}
 }
 @Test fun timeoutReadbackAndExplicitRejection() {
  val a="a".repeat(64)
  class FaultStore:SimpleSaveStore {
   var record:SaveDeletion?=null
   var error:java.io.IOException=java.net.SocketTimeoutException()
   var reads=0
   override fun latest()=a
   override fun node(hashId:String)=SaveNode(a,null,"a")
   override fun deletion(id:String):SaveDeletion? {reads++;return record}
   override fun markDeleted(deletion:SaveDeletion) {record=deletion;throw error}
   override fun createObject(hashId:String,bytes:ByteArray)=true
   override fun createNode(node:SaveNode)=true
   override fun setLatest(hashId:String) {}
   override fun objectBytes(hashId:String)=byteArrayOf()
  }
  val timed=FaultStore()
  SimpleSaveProtocol.delete(timed,a)
  assertEquals(2,timed.reads)
  for(status in listOf(403,405,507)) {
   val denied=FaultStore();denied.error=WebDavException(status,"PUT")
   assertEquals(status,assertFailsWith<WebDavException> {SimpleSaveProtocol.delete(denied,a)}.statusCode)
   assertEquals(1,denied.reads)
  }
  val interrupted=FaultStore();interrupted.error=java.io.InterruptedIOException()
  assertFailsWith<java.io.InterruptedIOException> {SimpleSaveProtocol.delete(interrupted,a)}
  assertEquals(1,interrupted.reads)
 }
  @Test fun keepReadbackDistinguishesLostResponseUnknownRejectionAndTombstone() {
   val id="a".repeat(64)
   class FaultStore:SimpleSaveStore {
    var record=SaveNode(id,null,"original",automaticBackup=true)
    var tombstone:SaveDeletion?=null
    var writes=0
    var commit=true
    var failure:java.io.IOException?=null
    var failRead=false
    var malformed=false
    var deleteOnWrite=false
    override fun latest()=id
    override fun node(hashId:String):SaveNode? {
     if(failRead && writes>0)throw java.io.IOException("read")
     if(malformed && writes>0)throw IllegalArgumentException("malformed metadata")
     return record
    }
    override fun deletion(id:String)=tombstone
    override fun rename(node:SaveNode) {
     writes++
     if(commit)record=node
     if(deleteOnWrite)tombstone=SaveDeletion(id,null)
     failure?.let {throw it}
    }
    override fun createObject(hashId:String,bytes:ByteArray)=true
    override fun createNode(node:SaveNode)=true
    override fun setLatest(hashId:String) {}
    override fun objectBytes(hashId:String)=byteArrayOf()
   }
   val lost=FaultStore().apply {failure=java.net.SocketTimeoutException()}
   assertFalse(SimpleSaveProtocol.keep(lost,id).automaticBackup)
   assertEquals(1,lost.writes)
   val unknown=FaultStore().apply {commit=false;failure=java.net.SocketTimeoutException()}
   assertFailsWith<SaveKeepUnconfirmedException> {SimpleSaveProtocol.keep(unknown,id)}
   assertEquals(1,unknown.writes)
   val unreadable=FaultStore().apply {failRead=true}
   assertFailsWith<SaveKeepUnconfirmedException> {SimpleSaveProtocol.keep(unreadable,id)}
   val malformed=FaultStore().apply {malformed=true}
   assertFailsWith<SaveKeepUnconfirmedException> {SimpleSaveProtocol.keep(malformed,id)}
   val raced=FaultStore().apply {deleteOnWrite=true;failure=java.net.SocketTimeoutException()}
   assertFailsWith<SaveKeepUnconfirmedException> {SimpleSaveProtocol.keep(raced,id)}
   assertEquals(1,raced.writes);assertEquals(SaveDeletion(id,null),raced.tombstone)
   val denied=FaultStore().apply {failure=WebDavException(403,"PUT");commit=false}
   assertFailsWith<WebDavException> {SimpleSaveProtocol.keep(denied,id)}
   val cancelled=FaultStore().apply {failure=java.io.InterruptedIOException();commit=false}
   assertFailsWith<java.io.InterruptedIOException> {SimpleSaveProtocol.keep(cancelled,id)}
   val deleted=FaultStore().apply {tombstone=SaveDeletion(id,null)}
   assertFailsWith<IllegalArgumentException> {SimpleSaveProtocol.keep(deleted,id)}
   assertEquals(0,deleted.writes);assertTrue(deleted.record.automaticBackup)
  }
 @Test fun knownHistoryReusesMetadataButChecksDeletions() {
  val a="a".repeat(64);val b="b".repeat(64)
  val store=Store()
  val known=listOf(SaveNode(b,a,"b"),SaveNode(a,null,"a"))
  store.deleted[a]=SaveDeletion(a,null)
   assertEquals(listOf(SaveNode(b,null,"b")),SimpleSaveProtocol.history(store,b,known))
  }
  @Test fun deletedBaselineReattachesRepublishedContent() {
  val store=Store()
  val path=workspace.resolve("baseline")
  val sync=SimpleSaveSync(store,path)
  fun snapshot(value:Byte)=SaveUpload(mapOf("slot" to hash(byteArrayOf(value))),byteArrayOf(value),"")
  fun publish(value:Byte)=(sync.upload({},{snapshot(value)}) as SaveUploadResult.Complete).node
  val a=publish(1);val b=publish(2)
  SimpleSaveProtocol.delete(store,b.hashId)
  assertEquals(b.hashId,sync.baseline())
   val republished=(sync.upload({},{snapshot(2)},automaticBackup=true) as SaveUploadResult.Complete).node
   assertNotEquals(b.hashId,republished.hashId)
   assertEquals(b.contentId,republished.contentId)
   assertEquals(a.hashId,republished.parentId)
   assertTrue(republished.automaticBackup)
   SimpleSaveProtocol.delete(store,republished.hashId)
  val c=publish(3)
  assertEquals(a.hashId,c.parentId)
  SimpleSaveProtocol.delete(store,a.hashId)
  assertEquals(listOf(c.copy(parentId=null)),SimpleSaveProtocol.history(store,c.hashId))
  }
  @Test fun repeatedDeletionAndRepublishingPreservesTombstonesAndSkipsIdentical() {
   for(automatic in listOf(false,true)) {
    val store=Store()
    val sync=SimpleSaveSync(store,workspace.resolve("baseline-$automatic"))
    val snapshot=SaveUpload(mapOf("slot" to hash(byteArrayOf(1))),byteArrayOf(1),"")
    fun publish()=sync.upload({},{snapshot},automaticBackup=automatic) as SaveUploadResult.Complete
    val original=publish().node
    var previous=original
    repeat(3) {
     SimpleSaveProtocol.delete(store,previous.hashId)
     val next=publish()
     assertTrue(next.uploaded)
     assertNotEquals(previous.hashId,next.node.hashId)
     assertEquals(original.contentId,next.node.contentId)
     assertNull(SimpleSaveProtocol.node(store,previous.hashId))
     val writes=store.writes
     assertFalse(publish().uploaded)
     assertEquals(writes,store.writes)
     previous=next.node
    }
    assertNull(SimpleSaveProtocol.node(store,original.hashId))
    assertEquals("IDENTICAL",SimpleSaveProtocol.kind(snapshot.files,null,previous.hashId,latestContentId=previous.contentId))
   }
  }
  @Test fun republishingMiddleContentDoesNotReviveOldHistoryEdge() {
   val store=Store();val sync=SimpleSaveSync(store,workspace.resolve("middle"))
   fun publish(value:Byte)=(sync.upload({},{SaveUpload(mapOf("slot" to hash(byteArrayOf(value))),byteArrayOf(value),"")}) as SaveUploadResult.Complete).node
   val a=publish(1);val b=publish(2);val c=publish(3)
   SimpleSaveProtocol.delete(store,b.hashId)
   val replacement=publish(2)
   assertEquals(c.hashId,replacement.parentId)
   assertEquals(b.hashId,store.nodes[c.hashId]?.parentId)
   assertEquals(listOf(replacement.hashId,c.hashId,a.hashId),SimpleSaveProtocol.history(store,replacement.hashId).map {it.hashId})
   assertNull(SimpleSaveProtocol.node(store,b.hashId))
  }
  @Test fun nodeContentIdentityIsSerializedAndValidated() {
   val id="a".repeat(64);val content="b".repeat(64)
   val derived=hash("pdsync:republished-save:v1:$content:1".encodeToByteArray())
   val node=SaveNode(derived,null,"",contentHash=content,generation=1)
   val encoded=SimpleSaveSync.encode(node)
   assertFalse(encoded.decodeToString().contains("\"contentId\""))
   assertEquals(node,SimpleSaveSync.decode(encoded))
   val normal=SimpleSaveSync.encode(SaveNode(id,null,""))
   assertFalse(normal.decodeToString().contains("\"contentHash\""))
   assertFalse(normal.decodeToString().contains("\"generation\""))
   assertEquals(id,SimpleSaveSync.decode(normal).contentId)
   for(invalid in listOf(
    node.copy(hashId="invalid"),node.copy(hashId=id),node.copy(contentHash="invalid"),
    node.copy(contentHash=id),node.copy(contentHash=null),node.copy(generation=0),
    node.copy(generation=-1),node.copy(generation=MAX_COMMITS+1),
    SaveNode(id,null,"",contentHash=content)
   )) {
    assertFailsWith<IllegalArgumentException> {SimpleSaveSync.decode(SimpleSaveSync.encode(invalid))}
   }
  }
}
