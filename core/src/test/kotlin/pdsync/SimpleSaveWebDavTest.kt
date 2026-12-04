package pdsync

import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.*

class SimpleSaveWebDavTest {
 @TempDir lateinit var root:Path
 private fun MockWebServer.next()=requireNotNull(takeRequest(5,TimeUnit.SECONDS)) {"Missing request"}
 @Test fun automaticUploadPersistsFlagWithoutExtraRequests() {
  MockWebServer().use {server->
   server.start()
   val store=AppendOnlyWebDav(server.url("/").toString(),"game","profile","user","test").simpleStore()
    server.enqueue(MockResponse().setResponseCode(404))
    server.enqueue(MockResponse().setResponseCode(404))
   repeat(3){server.enqueue(MockResponse().setResponseCode(201))}
   val snapshot=SaveUpload(mapOf("x" to hash(byteArrayOf(1))),byteArrayOf(1),"name")
   val result=SimpleSaveSync(store,root.resolve("baseline")).upload({},{snapshot},automaticBackup=true) as SaveUploadResult.Complete
    val requests=List(5){server.next()}
    assertEquals(listOf("GET","GET","PUT","PUT","PUT"),requests.map {it.method})
    val nodeBytes=requests[3].body.readByteArray()
   assertEquals("true",json.parseToJsonElement(nodeBytes.decodeToString()).let { it as kotlinx.serialization.json.JsonObject }["automaticBackup"].toString())
   assertEquals(result.node,SimpleSaveSync.decode(nodeBytes))
   server.enqueue(MockResponse().setResponseCode(200).setBody(nodeBytes.decodeToString()))
   assertTrue(store.node(result.node.hashId)!!.automaticBackup)
    assertEquals(6,server.requestCount)
  }
 }
 @Test fun renamePutAndFreshGetPreserveIdentityAndFailureThrows() {
  MockWebServer().use {server->
   server.start()
   val store=AppendOnlyWebDav(server.url("/").toString(),"game","profile","user","test").simpleStore()
   val ancestor=SaveNode("a".repeat(64),null,"Old")
   val latest=SaveNode("b".repeat(64),ancestor.hashId,"Old latest")
   for(node in listOf(ancestor,latest)) {
    val renamed=node.copy(name="New ${node.hashId.first()}")
    server.enqueue(MockResponse().setResponseCode(204))
    server.enqueue(MockResponse().setResponseCode(200).setBody(SimpleSaveSync.encode(renamed).decodeToString()))
    store.rename(renamed);assertEquals(renamed,store.node(node.hashId))
     val put=server.next();val get=server.next()
    assertEquals("PUT",put.method);assertEquals("GET",get.method)
    assertEquals("/game/profile/saves/${node.hashId}.json",put.path);assertEquals(put.path,get.path)
    assertEquals(renamed,SimpleSaveSync.decode(put.body.readByteArray()))
   }
   server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After","0"))
   assertFailsWith<WebDavException> {store.rename(latest.copy(name="Failure"))}
    assertEquals("PUT",server.next().method);assertEquals(5,server.requestCount)
  }
 }
  @Test fun keepWritesOnlyMetadataAndReadsItBack() {
   MockWebServer().use {server->
    server.start()
    val node=SaveNode("a".repeat(64),null,"kept",automaticBackup=true)
    val store=AppendOnlyWebDav(server.url("/").toString(),"game","profile","user","test").simpleStore()
    server.enqueue(MockResponse().setResponseCode(404))
    server.enqueue(MockResponse().setBody(node.hashId))
    server.enqueue(MockResponse().setBody(SimpleSaveSync.encode(node).decodeToString()))
    server.enqueue(MockResponse().setResponseCode(204))
    server.enqueue(MockResponse().setResponseCode(404))
    server.enqueue(MockResponse().setBody(SimpleSaveSync.encode(node.copy(automaticBackup=false)).decodeToString()))
    assertEquals(node.copy(automaticBackup=false),SimpleSaveProtocol.keep(store,node.hashId))
    val requests=List(6){server.next()}
    assertEquals(listOf("GET","GET","GET","PUT","GET","GET"),requests.map {it.method})
    assertEquals("/game/profile/saves/${node.hashId}.json",requests[3].path)
    assertEquals(node.copy(automaticBackup=false),SimpleSaveSync.decode(requests[3].body.readByteArray()))
   }
  }
 @Test fun normalUploadUsesLatestGetAndThreePutsWithoutReadback() {
  MockWebServer().use {server->
    server.start();server.enqueue(MockResponse().setResponseCode(404))
    server.enqueue(MockResponse().setResponseCode(404))
   repeat(3){server.enqueue(MockResponse().setResponseCode(201))}
   val store=AppendOnlyWebDav(server.url("/").toString(),"game","profile","user","test").simpleStore()
   val snapshot=SaveUpload(mapOf("game1/game.dat" to hash(byteArrayOf(1))),byteArrayOf(4,5),"name")
   val result=SimpleSaveSync(store,root.resolve("baseline")).upload({},{snapshot}) as SaveUploadResult.Complete
     val requests=List(5){server.next()};val id=result.node.hashId
     assertEquals(listOf("GET","GET","PUT","PUT","PUT"),requests.map {it.method})
     assertEquals(listOf("/game/profile/latest","/game/profile/saves/$id.deleted.json","/game/profile/saves/$id.zip","/game/profile/saves/$id.json","/game/profile/latest"),requests.map {it.path})
     val nodeJson=requests[3].body.readUtf8()
     assertFalse(nodeJson.contains("\"contentHash\""));assertFalse(nodeJson.contains("\"generation\""))
    assertEquals("*",requests[2].getHeader("If-None-Match"));assertEquals("*",requests[3].getHeader("If-None-Match"))
    assertNull(requests[4].getHeader("If-None-Match"));assertEquals(id,requests[4].body.readUtf8())
    assertEquals(5,server.requestCount)
  }
 }
  @Test fun failedLatestIsNotAutomaticallyReplayed() {
  MockWebServer().use {server->
   server.start();server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After","0"))
   val store=AppendOnlyWebDav(server.url("/").toString(),"game","profile","user","test").simpleStore()
   assertFailsWith<WebDavException>{store.setLatest("a".repeat(64))}
   assertEquals(1,server.requestCount)
   }
  }
  @Test fun archiveRemovalUsesIdempotentDeleteOnZipOnly() {
   MockWebServer().use { server ->
    val store=AppendOnlyWebDav(server.url("/").toString(),"game","profile","user","test").simpleStore()
    val id="a".repeat(64)
    for(status in listOf(204,404)) {
     server.enqueue(MockResponse().setResponseCode(status))
     store.deleteObject(id)
     val request=server.next()
     assertEquals("DELETE",request.method)
     assertEquals("/game/profile/saves/$id.zip",request.path)
    }
    assertEquals(2,server.requestCount)
   }
  }
  @Test fun deletionSidecarPublishesEffectiveParent() {
  MockWebServer().use {server ->
   server.start()
   val a="a".repeat(64);val b="b".repeat(64);val c="c".repeat(64)
   val store=AppendOnlyWebDav(server.url("/").toString(),"game","profile","user","test").simpleStore()
   fun missing()=server.enqueue(MockResponse().setResponseCode(404))
   fun body(s:String)=server.enqueue(MockResponse().setBody(s))
   missing();body(c);missing();body(SimpleSaveSync.encode(SaveNode(c,b,"c")).decodeToString())
   body(SimpleSaveSync.encode(SaveNode(b,a,"b")).decodeToString());missing()
   server.enqueue(MockResponse().setResponseCode(201))
   SimpleSaveProtocol.delete(store,b)
   val requests=List(7){server.next()}
   val put=requests.last()
   assertEquals("PUT",put.method)
   assertEquals("/game/profile/saves/$b.deleted.json",put.path)
   assertEquals("*",put.getHeader("If-None-Match"))
   assertEquals(SaveDeletion(b,a),SimpleSaveSync.decodeDeletion(put.body.readByteArray()))
   missing();body(SimpleSaveSync.encode(SaveNode(c,b,"c")).decodeToString())
   body(SimpleSaveSync.encodeDeletion(SaveDeletion(b,a)).decodeToString());missing()
   assertEquals(a,SimpleSaveProtocol.node(store,c)?.parentId)
   repeat(4){server.next()}
  }
 }
}
