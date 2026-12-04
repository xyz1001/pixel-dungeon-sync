package pdsync

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

/** Full-tree nodes use a distinct digest domain; an absent flag identifies a legacy archive. */
@Serializable data class SaveNode(val hashId:String,val parentId:String?,val name:String,val operation:CommitOperationMetadata?=null,val fullTree:Boolean=false,
 val automaticBackup:Boolean=false)

/** Retain only the published node and its already-known, acyclic ancestors. */
internal fun knownAncestorChain(published:SaveNode,knownNodes:List<SaveNode>):List<SaveNode> {
 val known=knownNodes.associateBy {it.hashId}
 val chain=mutableListOf(published);val seen=mutableSetOf(published.hashId)
 var parent=published.parentId
 while(parent!=null && seen.add(parent)) {
  val ancestor=known[parent] ?: break
  chain+=ancestor;parent=ancestor.parentId
 }
 return chain
}

interface SimpleSaveStore {
 fun latest():String?
 fun node(hashId:String):SaveNode?
 /** False means the content-addressed file already exists; never overwrite it. */
 fun createObject(hashId:String,bytes:ByteArray):Boolean
 fun createNode(node:SaveNode):Boolean
 fun setLatest(hashId:String)
 fun objectBytes(hashId:String):ByteArray
 fun rename(node:SaveNode) {error("Rename is unsupported")}
}

data class SaveUpload(val files:Map<String,String>,val zip:ByteArray,val name:String,val fullTree:Boolean=false)
sealed interface SaveUploadResult {
 data class Complete(val node:SaveNode,val uploaded:Boolean):SaveUploadResult
 data class Conflict(val localHash:String,val latest:String):SaveUploadResult
}

/** One snapshot, one latest read, three ordered writes. No local save archive or verification markers. */
class SimpleSaveSync(private val store:SimpleSaveStore,private val baselineFile:Path,
                     private val operation:()->CommitOperationMetadata? = {null}) {
 fun baseline():String? = if(Files.exists(baselineFile))
  Files.readAllBytes(baselineFile).decodeToString().also {require(validContentHashId(it))} else null

 fun upload(checkAccess:()->Unit,capture:()->SaveUpload,confirmedLatest:String?=null,
             checkCanceled:()->Unit={},automaticBackup:Boolean=false):SaveUploadResult {
  checkAccess();checkCanceled()
  val snapshot=capture()
   val id=if(snapshot.fullTree) WholeSaveTree.contentId(snapshot.files) else contentSha256(snapshot.files)
  val parent=baseline()
  val latest=store.latest()?.also {require(validContentHashId(it))}
  if(id==latest) {
    val node=requireNotNull(store.node(id)) {"Current save metadata is missing"}
    require(node.hashId==id && node.fullTree==snapshot.fullTree)
   saveBaseline(id)
   return SaveUploadResult.Complete(node,false)
  }
  if(parent!=latest && latest!=null && confirmedLatest!=latest)
   return SaveUploadResult.Conflict(id,latest)
  checkCanceled()
    val proposed=SaveNode(id,if(snapshot.fullTree && parent==null && confirmedLatest==latest) latest else parent,snapshot.name,operation()?.validated(),snapshot.fullTree,automaticBackup)
  store.createObject(id,snapshot.zip)
  checkCanceled()
   val node=if(store.createNode(proposed))proposed else
   requireNotNull(store.node(id)) {"Existing save metadata is missing"}
  // Reusing an older content node preserves its original parent, preventing a cycle.
   require(node.hashId==id && node.fullTree==snapshot.fullTree)
  checkCanceled();store.setLatest(id)
  saveBaseline(id)
  return SaveUploadResult.Complete(node,true)
 }
 fun acceptBaseline(id:String) {require(validContentHashId(id));saveBaseline(id)}
 private fun saveBaseline(id:String) {
  Files.createDirectories(baselineFile.parent)
  Files.write(baselineFile,id.encodeToByteArray())
 }
 companion object {
  fun encode(node:SaveNode):ByteArray = json.encodeToString(node).encodeToByteArray()
  fun decode(bytes:ByteArray):SaveNode = json.decodeFromString<SaveNode>(bytes.decodeToString()).also {
   require(validContentHashId(it.hashId) && (it.parentId==null || validContentHashId(it.parentId)))
    require(it.hashId!=it.parentId)
    it.operation?.validated()
  }
 }
}

/** Common protocol operations. Platform adapters own file access, not cloud semantics. */
object SimpleSaveProtocol {
 fun history(store:SimpleSaveStore,latest:String?,known:List<SaveNode> = emptyList()):List<SaveNode> {
  val result=mutableListOf<SaveNode>();val seen=hashSetOf<String>();var next=latest
  val available=known.associateBy {it.hashId}
  while(next!=null) {
   require(seen.add(next) && seen.size<=MAX_COMMITS)
   val node=available[next] ?: requireNotNull(store.node(next)){"Save metadata is missing"}
   require(node.hashId==next)
   result+=node;next=node.parentId
  }
  return result
 }

 fun kind(files:Map<String,String>,baseline:String?,latest:String?,fullTree:Boolean=false):String {
   val id=if(fullTree) {
    WholeSaveTree.contentId(files).takeIf { files.isNotEmpty() || it==latest || it==baseline }
   } else files.takeIf {it.isNotEmpty()}?.let(::contentSha256)
  return when {id==null && latest==null->"BOTH_EMPTY";id==null->"REMOTE_ONLY";latest==null->"LOCAL_ONLY";id==latest->"IDENTICAL";baseline==latest->"DIFFERENT";else->"BRANCHED"}
 }

 /** Decode once, retaining the input/path/size boundary for both desktop and Root restore. */
 fun restoreEntries(zip:ByteArray,adapter:GameAdapter):Map<String,ByteArray> {
  require(zip.size<=MAX_SNAPSHOT_BYTES)
  val entries=linkedMapOf<String,ByteArray>();var total=0L
  ZipInputStream(zip.inputStream()).use {input->while(true) {
   val entry=input.nextEntry ?: break
   if(entry.isDirectory)continue
   require(safePath(entry.name) && adapter.includes(entry.name) && !isDirectoryMetadata(entry.name) && entry.name !in entries)
   val output=ByteArrayOutputStream();val buffer=ByteArray(8192)
   while(true) {val count=input.read(buffer);if(count<0)break;total+=count;require(total<=MAX_SNAPSHOT_BYTES);output.write(buffer,0,count)}
   entries[entry.name]=output.toByteArray();require(entries.size<=MAX_SNAPSHOT_FILES)
  }}
  return entries
 }
}
