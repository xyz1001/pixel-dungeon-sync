package pdsync

import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException

/** Desktop file adapter for the same protocol used by Android.
 * The legacy result types below are UI adapters only; no legacy repository or wire format is used.
 */
class DesktopSimpleSession(config:AppConfig,stateRoot:Path,
 val adapter:GameAdapter=Shattered,private val versions:ProfileVersions=ShatteredProfileVersions,private val suppliedStore:SimpleSaveStore?=null,
 private val location:DefaultProfileLocation=DesktopJarSavePaths.location(config.targetGame)) {
 private val local=ProfileSession(config.copy(saveRoot=location.requireDirectory().toString()),desktopAccountStateRoot(stateRoot,config),adapter,versions,wholeTree=true)
 val config get()=local.config
 val root get()=local.root
 private val baselinePath=local.directory.resolve("simple/full-tree-baseline-hash")
 private val restoreMarker=SafePaths.checked(stateRoot).resolve("desktop-restore-guards/${hash(root.toString().encodeToByteArray())}")
 private fun <T> desktopLocked(action:()->T):T {
  val lock=restoreMarker.resolveSibling(restoreMarker.fileName.toString()+".lock")
  Files.createDirectories(SafePaths.checked(lock.parent))
  FileChannel.open(SafePaths.checked(lock),StandardOpenOption.CREATE,StandardOpenOption.WRITE).use { channel ->
   val acquired=try { channel.tryLock() } catch (_:OverlappingFileLockException) { null }
   check(acquired!=null) { "Another sync operation is using these saves" }
   acquired.use { return local.locked(action) }
  }
 }
 private fun guard(stopped:()->Boolean) { check(stopped()) { "Stop the game before synchronizing" }; if(Thread.currentThread().isInterrupted)throw InterruptedException() }
 private fun fixedRoot() { require(SafePaths.directory(location.requireDirectory())==root) { "The fixed save directory changed" } }
 private fun files()=WholeSaveTree.hashes(WholeSaveTree.read(root))
 private var remote:SimpleSaveStore?=null
 private var nodes=emptyList<SaveNode>()
 private var latest:String?=null
 private var currentName:String?=null
 private var currentNameHash:String?=null
 private var acceptedFiles:Map<String,String>?=null
 private fun protocol(store:SimpleSaveStore)=SimpleSaveSync(store,baselinePath,local::operationMetadata)
 private fun active()=requireNotNull(remote){"Read the current cloud profile first"}
 private fun bind(store:AppendOnlyWebDav):SimpleSaveStore=(suppliedStore ?: store.simpleStore()).also {remote=it}
 fun hasPending()=false
 fun retryablePendingSourceAvailable()=false
 fun history()=emptyList<HistoryEntry>() // No local ZIP archive or synthetic timestamps.
 fun observedAt(id:String):String?=null
 fun deviceIdentity()=local.deviceIdentity()
 fun targetInfo()=local.targetInfo()
 fun currentVersions():SaveVersions?=null
 fun observedFiles():Map<String,String> = desktopLocked {fixedRoot();files()}
 fun baselineFiles():Map<String,String>? {
  val files=observedFiles()
  val id=if(java.nio.file.Files.exists(baselinePath))java.nio.file.Files.readString(baselinePath) else null
   return if(WholeSaveTree.contentId(files)==id)files else acceptedFiles
 }
 private fun baseline():String?=if(java.nio.file.Files.exists(baselinePath))java.nio.file.Files.readString(baselinePath) else null
 fun syncHistory(previous:SyncHistory?=null):SyncHistory {
    fixedRoot();val files=files()
     val summary:SaveSummary?=null
     val baseline=baseline();val id=WholeSaveTree.contentId(files)
     val currentId=id.takeIf { files.isNotEmpty() || it==latest || it==baseline }
     val modified=runCatching { files.keys.filterNot { it.endsWith('/') }.maxOfOrNull {
      Files.getLastModifiedTime(SafePaths.checked(root.resolve(it)),LinkOption.NOFOLLOW_LINKS).toInstant()
     }?.toString() }.getOrNull()
     return SyncHistory(CommitGraph(emptyMap(),emptyMap()),baseline,files,currentName.takeIf {currentNameHash==id}.orEmpty(),
     summary,nodes.associate {it.hashId to it.name},
      simple=SimpleHistory(nodes,latest,currentId,
       modified,local.deviceIdentity()))
 }
 fun readHomeHistory(store:AppendOnlyWebDav,fullHistory:Boolean=false):SyncHistory {
  val cloud=bind(store);val previousLatest=latest;latest=cloud.latest()
  nodes=if(fullHistory)SimpleSaveProtocol.history(cloud,latest) else latest?.let {id->
   val current=requireNotNull(cloud.node(id))
   if(previousLatest==id && nodes.firstOrNull()?.hashId==id)listOf(current)+nodes.drop(1) else listOf(current)
  } ?: emptyList()
  return syncHistory()
 }
 private fun manifest(node:SaveNode,files:Map<String,String> = emptyMap(),zip:ByteArray=byteArrayOf()) =
  Manifest(game=adapter.id,profile=config.profile,version="",id=node.hashId,parent=node.parentId,sha256=hash(zip),files=files)
 private fun commit(node:SaveNode,files:Map<String,String> = emptyMap()) =
  AppendCommit(id=node.hashId,parents=listOfNotNull(node.parentId),snapshot=manifest(node,files),objectBytes=0)
 private fun conflict(files:Map<String,String>,tip:String):AppendConflict {
  val node=nodes.find {it.hashId==tip} ?: requireNotNull(active().node(tip))
  val remoteSnapshot=Snapshot(manifest(node),byteArrayOf())
  return AppendConflict(setOf(tip),listOf(AppendBranch(commit(node),remoteSnapshot)),files,overwriteTargetSnapshotId=tip)
 }
  private fun upload(store:AppendOnlyWebDav,stopped:()->Boolean,confirmed:String?=null,automaticBackup:Boolean=false):AppendPushResult = desktopLocked {
  val cloud=bind(store);var files=emptyMap<String,String>()
   check(!Files.exists(restoreMarker,LinkOption.NOFOLLOW_LINKS)) { "A restore was interrupted; retry the restore before uploading" }
   val result=protocol(cloud).upload({}, {
    guard(stopped);fixedRoot()
    val entries=WholeSaveTree.read(root)
    files=WholeSaveTree.hashes(entries)
    guard(stopped);fixedRoot()
    require(files==this.files()) { "Local content changed during capture" }
    SaveUpload(files,WholeSaveTree.encode(entries),currentName.takeIf {currentNameHash==WholeSaveTree.contentId(files)}.orEmpty(),fullTree=true)
   },confirmed,{if(Thread.currentThread().isInterrupted)throw InterruptedException()},automaticBackup)
  when(result) {
   is SaveUploadResult.Conflict -> {latest=result.latest;AppendPushResult.Diverged(conflict(files,result.latest))}
   is SaveUploadResult.Complete -> {
    latest=result.node.hashId;acceptedFiles=files
     nodes=knownAncestorChain(result.node,nodes)
    AppendPushResult.Success(commit(result.node,files),false,reused=!result.uploaded)
   }
  }
 }
 fun pushFromHome(history:SyncHistory?,store:AppendOnlyWebDav,stopped:()->Boolean):HomePushResult = HomePushResult.Published(upload(store,stopped))
  fun automaticPush(store:AppendOnlyWebDav,stopped:()->Boolean):AutomaticPushResult = AutomaticPushResult.Published(upload(store,stopped,automaticBackup=true))
 fun overwriteCloudConflict(conflict:AppendConflict,selected:String,store:AppendOnlyWebDav,stopped:()->Boolean):AppendPushResult {
  require(selected==conflict.overwriteTargetSnapshotId)
  return upload(store,stopped,selected)
 }
 fun inspectConflict(store:AppendOnlyWebDav,stopped:()->Boolean):AppendConflict? {
   val view=readHomeHistory(store);guard(stopped)
   return if(SimpleSaveProtocol.kind(view.currentFiles,view.baseline,latest,fullTree=true)=="BRANCHED")conflict(view.currentFiles,requireNotNull(latest)) else null
 }
 private fun restore(id:String,store:SimpleSaveStore,stopped:()->Boolean,expectedBefore:Map<String,String>?=null):RestoreResult = desktopLocked {
  require(nodes.any {it.hashId==id}){"Select a current history entry"}
   guard(stopped);fixedRoot()
    val node=requireNotNull(store.node(id));require(node.hashId==id) { "Snapshot metadata does not match the selected entry" }
    require(node.fullTree) { "Legacy partial snapshots cannot replace a complete save directory" }
    val zip=store.objectBytes(id)
   val entries=WholeSaveTree.decode(zip);val files=WholeSaveTree.hashes(entries)
   require(WholeSaveTree.contentId(files)==id) { "Snapshot content does not match its identity" }
    val before=this.files()
    require(expectedBefore==null || before==expectedBefore) { "Local content changed before restoring" }
    val staged=Files.createTempDirectory(SafePaths.checked(root.parent),".pdsync-stage-")
    try {
     require(Files.getFileStore(staged)==Files.getFileStore(root)) { "Staging must be on the save filesystem" }
     entries.keys.filter { it.endsWith('/') }.sortedBy { it.length }.forEach { Files.createDirectory(SafePaths.checked(staged.resolve(it.removeSuffix("/")))) }
     entries.filterKeys { !it.endsWith('/') }.forEach { (name,bytes) -> Files.write(SafePaths.checked(staged.resolve(name)),bytes,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE) }
     require(WholeSaveTree.hashes(WholeSaveTree.read(staged))==files) { "Staged restore verification failed" }
     guard(stopped);fixedRoot();require(this.files()==before) { "Local content changed before restoring" }
     val filesystem=Files.getFileStore(root)
     Files.walk(root).use { paths -> paths.forEach { require(Files.getFileStore(it)==filesystem) { "Save tree crosses a filesystem boundary" } } }
     SafePaths.atomicWrite(restoreMarker,id.encodeToByteArray())
     guard(stopped);fixedRoot();require(this.files()==before) { "Local content changed before restoring" }
     Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).filter { it!=root }.forEach { Files.delete(it) } }
     Files.list(staged).use { paths -> paths.forEach { Files.move(it,SafePaths.checked(root.resolve(it.fileName))) } }
     fixedRoot();require(this.files()==files) { "Restore verification failed" }
     protocol(store).acceptBaseline(id);acceptedFiles=files
     Files.delete(restoreMarker)
     RestoreResult(manifest(node,files,zip))
    } finally {
     if(Files.exists(staged,LinkOption.NOFOLLOW_LINKS))
      Files.walk(staged).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
 }
 fun restoreRemote(id:String,store:AppendOnlyWebDav,stopped:()->Boolean)=restore(id,bind(store),stopped)
 fun restoreCloudHistory(id:String,store:AppendOnlyWebDav,allowUniqueReplacement:Boolean,expectedBefore:Map<String,String>?,stopped:()->Boolean)=restore(id,bind(store),stopped,expectedBefore)
 fun restoreHistory(id:String,stopped:()->Boolean)=restore(id,active(),stopped)
 fun checkRestore(id:String) {require(nodes.any {it.hashId==id})}
 fun inspectDirectory(stopped:()->Boolean):DirectorySnapshotMetadata = desktopLocked {
    guard(stopped);fixedRoot();val files=files()
    val id=WholeSaveTree.contentId(files)
   DirectorySnapshotMetadata(displayName=currentName.takeIf {currentNameHash==id}.orEmpty(),contentSha256=id)
 }
 fun renameCurrent(name:String,stopped:()->Boolean):DirectorySnapshotMetadata {
   guard(stopped)
   val metadata=inspectDirectory(stopped)
   val renamed=sanitizeSnapshotName(name)
   nodes.find {it.hashId==metadata.contentSha256}?.let {old->
    val updated=old.copy(name=renamed);active().rename(updated)
    nodes=nodes.map {if(it.hashId==old.hashId)updated else it}
   }
   currentName=renamed;currentNameHash=metadata.contentSha256
   return metadata.copy(displayName=renamed)
 }
 fun renameHistory(id:String,name:String,observed:SyncHistory) {
  require(observed.simple?.nodes?.any {it.hashId==id}==true)
  val node=requireNotNull(nodes.find {it.hashId==id}).copy(name=sanitizeSnapshotName(name))
  active().rename(node);nodes=nodes.map {if(it.hashId==id)node else it}
 }
 fun confirmRunIdentity(slot:String,files:Map<String,String>,sameRun:Boolean,stopped:()->Boolean):DirectorySnapshotMetadata = error("Run identity editing is not part of the current protocol")
 fun createSnapshot(stopped:()->Boolean):Nothing = error("Local archives are not part of the current protocol")
 fun archivePending():Nothing = error("There is no pending upload in the current protocol")
}
