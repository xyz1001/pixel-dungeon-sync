package pdsync

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class DesktopWholeTreeTest {
 @TempDir lateinit var temp:Path
 private class Memory:SimpleSaveStore {
  var tip:String?=null
  val nodes=mutableMapOf<String,SaveNode>()
  val objects=mutableMapOf<String,ByteArray>()
  var objectReads=0
  override fun latest()=tip
  override fun node(hashId:String)=nodes[hashId]
  override fun createObject(hashId:String,bytes:ByteArray)=objects.putIfAbsent(hashId,bytes)==null
  override fun createNode(node:SaveNode)=nodes.putIfAbsent(node.hashId,node)==null
  override fun setLatest(hashId:String) { tip=hashId }
  override fun objectBytes(hashId:String):ByteArray { objectReads++;return objects.getValue(hashId) }
 }
 private fun transport()=AppendOnlyWebDav("http://127.0.0.1:1","shattered","demo","","")
 @Test fun completeTreeRestoreAndInterruptedRestoreBlocksUpload() {
  val root=Files.createDirectory(temp.resolve("fixed"))
  val other=Files.createDirectory(temp.resolve("other"))
  val location=DefaultProfileLocation(SavePathContext("Linux",temp.toString()),GameSavePaths { root.toString() })
  val store=Memory()
  val session=DesktopSimpleSession(AppConfig(saveRoot=other.toString(),selectedSaveRoot=other.toString()),temp.resolve("state"),suppliedStore=store,location=location)
  assertEquals(root,session.root)
  Files.createDirectory(root.resolve("empty"))
  Files.writeString(root.resolve("unknown.bin"),"original")
  Files.writeString(root.resolve(".pdsync-meta.json"),"old metadata")
  val published=assertIs<AppendPushResult.Success>(assertIs<HomePushResult.Published>(session.pushFromHome(null,transport()){true}).result)
  assertTrue(store.nodes.getValue(published.commit.id).fullTree)
  assertFalse(store.nodes.getValue(published.commit.id).automaticBackup)
  session.readHomeHistory(transport(),true)
  Files.writeString(root.resolve("extra"),"remove")
  var calls=0
  assertFails { session.restoreRemote(published.commit.id,transport()) { ++calls<3 } }
  assertFails { session.automaticPush(transport()){true} }
  session.restoreRemote(published.commit.id,transport()){true}
  assertFalse(Files.exists(root.resolve("extra")))
  assertTrue(Files.isDirectory(root.resolve("empty")))
  assertEquals("old metadata",Files.readString(root.resolve(".pdsync-meta.json")))
  assertEquals("original",Files.readString(root.resolve("unknown.bin")))
  assertIs<AutomaticPushResult.Published>(session.automaticPush(transport()){true})
  assertFalse(store.nodes.getValue(published.commit.id).automaticBackup)
  Files.writeString(root.resolve("unknown.bin"),"changed")
  assertIs<AutomaticPushResult.Published>(session.automaticPush(transport()){true})
  assertTrue(store.nodes.getValue(store.tip!!).automaticBackup)
 }
 @Test fun legacyCannotRestore() {
  val root=Files.createDirectory(temp.resolve("fixed"))
  val location=DefaultProfileLocation(SavePathContext("Linux",temp.toString()),GameSavePaths { root.toString() })
  val store=Memory();val bytes=mapOf("anything" to "remote".encodeToByteArray())
  val id=contentSha256(bytes.mapValues { hash(it.value) })
  store.tip=id;store.nodes[id]=SaveNode(id,null,"");store.objects[id]=WholeSaveTree.encode(bytes)
  Files.writeString(root.resolve("keep"),"local")
  val session=DesktopSimpleSession(AppConfig(),temp.resolve("state"),suppliedStore=store,location=location)
  session.readHomeHistory(transport(),true)
  assertFails { session.restoreRemote(id,transport()){true} }
  assertEquals(0,store.objectReads)
  store.nodes[id]=SaveNode("f".repeat(64),null,"",fullTree=true)
  assertFails { session.restoreRemote(id,transport()){true} }
  assertEquals(0,store.objectReads)
  assertEquals("local",Files.readString(root.resolve("keep")))
 }
 @Test fun emptyTreeCanBeBackedUpAndRestored() {
  val root=Files.createDirectory(temp.resolve("fixed"))
  val location=DefaultProfileLocation(SavePathContext("Linux",temp.toString()),GameSavePaths { root.toString() })
  val store=Memory()
  val session=DesktopSimpleSession(AppConfig(),temp.resolve("state"),suppliedStore=store,location=location)
  assertNull(session.syncHistory().simple!!.currentId)
  val result=assertIs<AppendPushResult.Success>(assertIs<HomePushResult.Published>(session.pushFromHome(null,transport()){true}).result)
  assertEquals(WholeSaveTree.contentId(emptyMap()),result.commit.id)
  assertEquals(result.commit.id,session.syncHistory().simple!!.currentId)
  session.readHomeHistory(transport(),true)
  Files.writeString(root.resolve("extra"),"discard")
  session.restoreRemote(result.commit.id,transport()){true}
  assertTrue(WholeSaveTree.read(root).isEmpty())
 }
 @Test
 fun normalizedAliasFailsBeforeClearing() {
  val root=Files.createDirectory(temp.resolve("fixed"))
  val location=DefaultProfileLocation(SavePathContext("Linux",temp.toString()),GameSavePaths { root.toString() })
  val store=Memory()
  val id="f".repeat(64)
  val zip=java.io.ByteArrayOutputStream()
  java.util.zip.ZipOutputStream(zip).use { out -> listOf("\u00e9","e\u0301").forEach { name ->
   out.putNextEntry(java.util.zip.ZipEntry(name));out.write(1);out.closeEntry()
  } }
  store.tip=id;store.nodes[id]=SaveNode(id,null,"",fullTree=true);store.objects[id]=zip.toByteArray()
  Files.writeString(root.resolve("keep"),"local")
  val session=DesktopSimpleSession(AppConfig(),temp.resolve("state"),suppliedStore=store,location=location)
  session.readHomeHistory(transport(),true)
  assertFails { session.restoreRemote(id,transport()){true} }
  assertEquals("local",Files.readString(root.resolve("keep")))
  assertTrue(Files.list(temp).use { paths -> paths.noneMatch { it.fileName.toString().startsWith(".pdsync-stage-") } })
 }
}
