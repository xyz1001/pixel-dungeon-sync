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
 val automaticBackup:Boolean=false,val contentHash:String?=null,val generation:Int=0) {
 val contentId:String get()=contentHash ?: hashId
}

private fun saveRecordId(contentId:String,generation:Int):String {
 require(validContentHashId(contentId) && generation in 0..MAX_COMMITS)
 return if(generation==0) contentId else
  hash(("pdsync:republished-save:v1:$contentId:$generation").encodeToByteArray())
}

private fun validateSaveIdentity(node:SaveNode) {
 require(validContentHashId(node.hashId) && validContentHashId(node.contentId))
 require(node.generation in 0..MAX_COMMITS)
 require(if(node.generation==0) node.contentHash==null else node.contentHash!=null)
 require(node.hashId==saveRecordId(node.contentId,node.generation))
}

@Serializable data class SaveDeletion(val target:String,val parent:String?)
class SaveDeletionUnconfirmedException(cause:Throwable?=null):java.io.IOException("Save deletion could not be confirmed",cause)
class SaveKeepUnconfirmedException(cause:Throwable?=null):java.io.IOException("Save keep could not be confirmed",cause)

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
 fun deletion(id:String):SaveDeletion? = null
 fun markDeleted(deletion:SaveDeletion) { error("Deletion is unsupported") }
 /** False means the content-addressed file already exists; never overwrite it. */
 fun createObject(hashId:String,bytes:ByteArray):Boolean
 /** Reclaim a tombstoned archive; removing an already absent archive succeeds. */
 fun deleteObject(hashId:String) {}
 fun createNode(node:SaveNode):Boolean
 fun setLatest(hashId:String)
 fun objectBytes(hashId:String):ByteArray
 fun rename(node:SaveNode) {error("Rename is unsupported")}
}

data class SaveUpload(val files:Map<String,String>,val zip:ByteArray,val name:String,val fullTree:Boolean=false)
sealed interface SaveUploadResult {
 data class Complete(val node:SaveNode,val uploaded:Boolean,val redirects:Map<String,String?> = emptyMap()):SaveUploadResult {
  fun knownHistory(known:List<SaveNode>):List<SaveNode> {
   fun effective(node:SaveNode):SaveNode {
    var parent=node.parentId
    val seen=hashSetOf<String>()
    while(parent!=null && redirects.containsKey(parent)) {
     require(seen.add(parent) && seen.size<=MAX_COMMITS)
     parent=redirects[parent]
    }
    return node.copy(parentId=parent)
   }
   return knownAncestorChain(effective(node),known.filterNot { redirects.containsKey(it.hashId) }.map(::effective))
  }
 }
 data class Conflict(val localHash:String,val latest:String):SaveUploadResult
}

private const val MAX_AUTOMATIC_BACKUPS = 3

/** Publish a single snapshot with ordered writes, then apply retention to the active ancestry. */
class SimpleSaveSync(private val store:SimpleSaveStore,private val baselineFile:Path,
                     private val operation:()->CommitOperationMetadata? = {null}) {
 fun baseline():String? = if(Files.exists(baselineFile))
  Files.readAllBytes(baselineFile).decodeToString().also {require(validContentHashId(it))} else null

 fun upload(checkAccess:()->Unit,capture:()->SaveUpload,confirmedLatest:String?=null,
             checkCanceled:()->Unit={},automaticBackup:Boolean=false):SaveUploadResult {
  checkAccess();checkCanceled()
  val snapshot=capture()
    val contentId=if(snapshot.fullTree) WholeSaveTree.contentId(snapshot.files) else contentSha256(snapshot.files)
    val view=SimpleSaveProtocol.View(store)
    val parent=view.resolve(baseline())
    val latest=view.resolve(store.latest())
    var generation=0
    var id=saveRecordId(contentId,generation)
    while(view.deletion(id)!=null) {
     require(generation<MAX_COMMITS) { "Too many deleted save identities" }
     id=saveRecordId(contentId,++generation)
    }
   if(latest!=null && (id==latest || generation>0)) {
      val node=requireNotNull(view.node(latest)) {"Current save metadata is missing"}
     if(node.contentId==contentId && node.fullTree==snapshot.fullTree) {
    saveBaseline(latest)
     return if(automaticBackup) complete(view,node,false,true,checkCanceled)
      else SaveUploadResult.Complete(node,false)
     }
     require(id!=latest) { "Existing save metadata has different content" }
   }
   if(parent!=latest && latest!=null && confirmedLatest!=latest)
    return SaveUploadResult.Conflict(contentId,latest)
   checkCanceled()
     val proposedParent=if(snapshot.fullTree && parent==null && confirmedLatest==latest) latest else parent
     val node=if(proposedParent==id) {
      // The baseline already identifies this record: reuse its existing immutable ancestry.
      requireNotNull(view.node(id)) {"Existing save metadata is missing or deleted"}
     } else {
     val proposed=SaveNode(id,proposedParent,snapshot.name,operation()?.validated(),snapshot.fullTree,automaticBackup,
      if(generation==0) null else contentId,generation)
   store.createObject(id,snapshot.zip)
   checkCanceled()
    if(store.createNode(proposed))proposed else
     requireNotNull(view.node(id)) {"Existing save metadata is missing or deleted"}
     }
   // Reusing an older content node preserves its original parent, preventing a cycle.
    validateSaveIdentity(node)
    require(node.hashId==id && node.contentId==contentId && node.fullTree==snapshot.fullTree)
  checkCanceled();store.setLatest(id)
  saveBaseline(id)
   return complete(view,node,true,automaticBackup,checkCanceled)
  }
  private fun complete(view:SimpleSaveProtocol.View,node:SaveNode,uploaded:Boolean,automatic:Boolean,
                       checkCanceled:()->Unit):SaveUploadResult.Complete {
   // A reused automatic record is not a new manual anchor.
   if(!automatic && (!uploaded || node.automaticBackup)) return SaveUploadResult.Complete(node,uploaded)
   val chain=mutableListOf<SaveNode>()
   val seen=hashSetOf(node.hashId)
   var next=node.parentId
   while(next!=null) {
    checkCanceled()
    val id=view.resolve(next) ?: break
    require(seen.add(id) && seen.size<=MAX_COMMITS) { "Cyclic save ancestry" }
    val ancestor=requireNotNull(view.node(id)) { "Save metadata is missing" }
    chain+=ancestor
    if(!automatic && !ancestor.automaticBackup) break
    next=ancestor.parentId
   }
   var retainedAutomatic=if(node.automaticBackup) 1 else 0
   val victims=mutableSetOf<String>()
   for(ancestor in chain) {
    if(ancestor.automaticBackup) {
     retainedAutomatic++
     if(!automatic || retainedAutomatic>MAX_AUTOMATIC_BACKUPS) victims+=ancestor.hashId
    }
   }
   val redirects=linkedMapOf<String,String?>()
   for(ancestor in chain.asReversed()) {
    if(ancestor.hashId !in victims) continue
    checkCanceled()
    // The candidate list is only a planning snapshot; another client may have kept it.
    val fresh=SimpleSaveProtocol.View(store)
    if(fresh.deletion(ancestor.hashId)!=null || fresh.rawNode(ancestor.hashId)?.automaticBackup!=true) break
    val parent=ancestor.parentId?.let { if(redirects.containsKey(it)) redirects[it] else it }
    val deletion=SaveDeletion(ancestor.hashId,parent)
    SimpleSaveProtocol.confirmDeletion(store,deletion)
    redirects[ancestor.hashId]=parent
    checkCanceled()
    store.deleteObject(ancestor.hashId)
   }
   val parent=node.parentId?.let { if(redirects.containsKey(it)) redirects[it] else it }
   return SaveUploadResult.Complete(node.copy(parentId=parent),uploaded,redirects)
  }
 fun acceptBaseline(id:String) {require(validContentHashId(id));saveBaseline(id)}
 private fun saveBaseline(id:String) {
  Files.createDirectories(baselineFile.parent)
  Files.write(baselineFile,id.encodeToByteArray())
 }
 companion object {
  fun encode(node:SaveNode):ByteArray = json.encodeToString(node).encodeToByteArray()
  fun encodeDeletion(value:SaveDeletion):ByteArray = json.encodeToString(value).encodeToByteArray()
  fun decodeDeletion(bytes:ByteArray):SaveDeletion = json.decodeFromString(bytes.decodeToString())
  fun decode(bytes:ByteArray):SaveNode = json.decodeFromString<SaveNode>(bytes.decodeToString()).also {
   validateSaveIdentity(it)
   require(it.parentId==null || validContentHashId(it.parentId))
    require(it.hashId!=it.parentId)
    it.operation?.validated()
  }
 }
}

/** Common protocol operations. Platform adapters own file access, not cloud semantics. */
object SimpleSaveProtocol {
 internal class View(val store:SimpleSaveStore,known:List<SaveNode> = emptyList()) {
  private val deletions=mutableMapOf<String,SaveDeletion?>()
  private val nodes=known.associateByTo(mutableMapOf<String,SaveNode?>()) {it.hashId}
  fun deletion(id:String):SaveDeletion? {
   if(deletions.containsKey(id))return deletions[id]
   require(validContentHashId(id))
   val result=store.deletion(id)?.also {
    require(it.target==id && (it.parent==null || validContentHashId(it.parent)) && it.parent!=id)
   }
   deletions[id]=result
   return result
  }
  fun resolve(id:String?):String? {
   var current=id;val seen=hashSetOf<String>()
   while(current!=null) {
    require(seen.add(current) && seen.size<=MAX_COMMITS) { "Cyclic deletion redirect" }
    val deleted=deletion(current) ?: return current
    current=deleted.parent
   }
   return null
  }
  fun rawNode(id:String):SaveNode? {
   if(!nodes.containsKey(id))nodes[id]=store.node(id)
    return nodes[id]?.also {require(it.hashId==id);validateSaveIdentity(it)}
  }
  fun node(id:String):SaveNode? {
   if(deletion(id)!=null)return null
   val raw=rawNode(id) ?: return null
   return raw.copy(parentId=resolve(raw.parentId))
  }
 }
 fun resolve(store:SimpleSaveStore,id:String?):String? = View(store).resolve(id)
 fun latest(store:SimpleSaveStore):String? = View(store).resolve(store.latest())
 fun node(store:SimpleSaveStore,id:String):SaveNode? = View(store).node(id)
 fun keep(store:SimpleSaveStore,id:String):SaveNode {
  require(validContentHashId(id))
  val view=View(store)
  require(view.deletion(id)==null) { "Save is deleted" }
  var current=view.resolve(store.latest())
  val seen=hashSetOf<String>()
  var found=false
  while(current!=null) {
   require(seen.add(current) && seen.size<=MAX_COMMITS)
   val node=requireNotNull(view.node(current)) { "Save metadata is missing" }
   if(current==id) {found=true;break}
   current=node.parentId
  }
  require(found) { "Save is not in the current history" }
  val raw=requireNotNull(view.rawNode(id))
  if(!raw.automaticBackup)return raw
  var failure:java.io.IOException?=null
  try {
   store.rename(raw.copy(automaticBackup=false))
  } catch(e:java.io.IOException) {
   if(interrupted(e) || e is WebDavException && (e.statusCode in 400..499 || e.statusCode==507))throw e
   failure=e
  }
  val observed=try {
   val fresh=View(store)
   if(fresh.deletion(id)!=null)null else fresh.rawNode(id)
  } catch(e:Exception) {
   if(e is InterruptedException || e is java.util.concurrent.CancellationException ||
      e is java.io.IOException && interrupted(e))throw e
   throw SaveKeepUnconfirmedException(failure ?: e)
  }
  if(observed==null || observed.automaticBackup)throw SaveKeepUnconfirmedException(failure)
  return observed
 }
 fun delete(store:SimpleSaveStore,id:String) {
  require(validContentHashId(id))
  val view=View(store)
  if(view.deletion(id)!=null)return
  var current=view.resolve(store.latest())
  val seen=hashSetOf<String>()
  var target:SaveNode?=null
  while(current!=null) {
   require(seen.add(current) && seen.size<=MAX_COMMITS)
   val n=requireNotNull(view.node(current)) { "Save metadata is missing" }
   if(current==id) {target=n;break}
   current=n.parentId
  }
  require(target!=null) { "Save is not in the current history" }
  // Preserve the raw parent, so later deletions are resolved dynamically.
  val raw=requireNotNull(view.rawNode(id))
  val record=SaveDeletion(id,raw.parentId)
   confirmDeletion(store,record)
  }
  internal fun confirmDeletion(store:SimpleSaveStore,record:SaveDeletion) {
   try {
   store.markDeleted(record)
  } catch(e:java.io.IOException) {
   if(e is WebDavException && (e.statusCode in 400..499 || e.statusCode==507))throw e
   if(interrupted(e))throw e
    val observed=try {store.deletion(record.target)} catch(read:java.io.IOException) {
    if(interrupted(read))throw read
    throw SaveDeletionUnconfirmedException(e)
   }
   if(observed!=record)throw SaveDeletionUnconfirmedException(e)
  }
 }
 private fun interrupted(e:java.io.IOException):Boolean =
  Thread.currentThread().isInterrupted || (e is java.io.InterruptedIOException && e !is java.net.SocketTimeoutException)
 fun history(store:SimpleSaveStore,latest:String?,known:List<SaveNode> = emptyList()):List<SaveNode> {
  val view=View(store,known)
  val result=mutableListOf<SaveNode>();val seen=hashSetOf<String>();var next=view.resolve(latest)
  while(next!=null) {
   require(seen.add(next) && seen.size<=MAX_COMMITS)
   val node=requireNotNull(view.node(next)){"Save metadata is missing"}
   require(node.hashId==next)
   result+=node;next=node.parentId
  }
  return result
 }

  fun kind(files:Map<String,String>,baseline:String?,latest:String?,fullTree:Boolean=false,latestContentId:String?=latest):String {
   val id=if(fullTree) {
     WholeSaveTree.contentId(files).takeIf { files.isNotEmpty() || it==latestContentId || it==baseline }
   } else files.takeIf {it.isNotEmpty()}?.let(::contentSha256)
   return when {id==null && latest==null->"BOTH_EMPTY";id==null->"REMOTE_ONLY";latest==null->"LOCAL_ONLY";id==latestContentId->"IDENTICAL";baseline==latest->"DIFFERENT";else->"BRANCHED"}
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
