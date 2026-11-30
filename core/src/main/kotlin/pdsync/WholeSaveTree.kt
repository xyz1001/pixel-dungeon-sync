package pdsync

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.text.Normalizer
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Complete, portable directory trees. Directory entries are explicit and end in '/'. */
object WholeSaveTree {
 private const val MAX_ENTRIES = 16384
 private const val MAX_DEPTH = 16
 private val digestPattern = Regex("[0-9a-f]{64}")
 private val reserved = Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?")
 private val emptyHash = hash(byteArrayOf())

 fun validPath(name:String):Boolean {
  val path=if(name.endsWith('/')) name.dropLast(1) else name
  if(path.isEmpty() || name.length>1024) return false
  val parts=path.split('/')
  return parts.size<=MAX_DEPTH && parts.all { part ->
   part.isNotEmpty() && part!="." && part!=".." && !part.endsWith('.') && !part.endsWith(' ') &&
    part.encodeToByteArray().size<=255 && !reserved.matches(part) &&
    part.none { it in "\\:<>\"|?*" || Character.isISOControl(it) }
  }
 }

 fun validateHashes(hashes:Map<String,String>) {
  require(hashes.size<=MAX_ENTRIES && hashes.keys.count { !it.endsWith('/') }<=MAX_SNAPSHOT_FILES)
  val aliases=hashSetOf<String>()
  hashes.forEach { (name,digest) ->
   require(validPath(name) && digestPattern.matches(digest))
   require(!name.endsWith('/') || digest==emptyHash)
    val alias = Normalizer.normalize(name.removeSuffix("/").lowercase(Locale.ROOT), Normalizer.Form.NFC)
    require(aliases.add(alias)) { "Conflicting tree paths" }
  }
  hashes.keys.forEach { name ->
   val parts=name.removeSuffix("/").split('/')
   for(i in 1 until parts.size) require(parts.take(i).joinToString("/")+"/" in hashes) { "Missing directory entry" }
  }
 }

 fun hashes(entries:Map<String,ByteArray>):Map<String,String> {
  require(entries.values.sumOf { it.size.toLong() }<=MAX_SNAPSHOT_BYTES)
  val result=entries.mapValues { (name,bytes) ->
   require(!name.endsWith('/') || bytes.isEmpty())
   hash(bytes)
  }
  validateHashes(result)
  return result
 }

 fun contentId(hashes:Map<String,String>):String {
  validateHashes(hashes)
  val sorted=hashes.keys.map { it to it.encodeToByteArray() }.sortedWith { a,b ->
   val x=a.second; val y=b.second
   var result=0
   for(i in 0 until minOf(x.size,y.size)) { result=(x[i].toInt() and 255)-(y[i].toInt() and 255); if(result!=0) break }
   if(result==0) x.size-y.size else result
  }
  val bytes=ByteArrayOutputStream()
  DataOutputStream(bytes).use { out ->
   out.write("PDSYNC-FULL-TREE-V1".encodeToByteArray());out.writeInt(sorted.size)
   sorted.forEach { (name,path) ->
    out.writeInt(path.size);out.write(path)
    val digest=hashes.getValue(name)
    for(i in digest.indices step 2) out.writeByte((digest[i].digitToInt(16) shl 4) or digest[i+1].digitToInt(16))
   }
  }
  return hash(bytes.toByteArray())
 }

 fun read(root:Path):Map<String,ByteArray> {
  require(Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(root))
  val result=linkedMapOf<String,ByteArray>();var total=0L
  Files.walk(root).use { paths -> paths.forEach { path ->
   if(path!=root) {
    val attrs=Files.readAttributes(path,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
     require(!attrs.isOther && (attrs.isDirectory || attrs.isRegularFile)) { "Unsupported tree entry" }
    val name=root.relativize(path).joinToString("/") { it.toString() } + if(attrs.isDirectory) "/" else ""
    require(validPath(name) && result.size<MAX_ENTRIES)
    val data=if(attrs.isDirectory) byteArrayOf() else {
     require(attrs.size()<=MAX_SNAPSHOT_BYTES-total)
     Files.newInputStream(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS).use { input ->
      val out=ByteArrayOutputStream();val buffer=ByteArray(8192)
      while(true) { val n=input.read(buffer);if(n<0)break;total+=n;require(total<=MAX_SNAPSHOT_BYTES);out.write(buffer,0,n) }
      out.toByteArray()
     }
    }
    result[name]=data
   }
  } }
  hashes(result)
  return result
 }

 fun encode(entries:Map<String,ByteArray>):ByteArray {
  hashes(entries)
  if(entries.isEmpty()) return ByteArray(22).also { it[0]=0x50;it[1]=0x4b;it[2]=0x05;it[3]=0x06 }
  val out=ByteArrayOutputStream()
  ZipOutputStream(out).use { zip ->
   entries.toSortedMap().forEach { (name,data) ->
    zip.putNextEntry(ZipEntry(name));zip.write(data);zip.closeEntry()
   }
  }
  return out.toByteArray().also { require(it.size<=MAX_SNAPSHOT_BYTES) }
 }

 fun decode(zip:ByteArray):Map<String,ByteArray> {
  require(zip.size<=MAX_SNAPSHOT_BYTES && zip.size>=22 && zip[0]==0x50.toByte() && zip[1]==0x4b.toByte() &&
   ((zip[2]==3.toByte() && zip[3]==4.toByte()) || (zip[2]==5.toByte() && zip[3]==6.toByte())))
  val result=linkedMapOf<String,ByteArray>();var total=0L
  ZipInputStream(zip.inputStream()).use { input -> while(true) {
   val entry=input.nextEntry ?: break
   require(validPath(entry.name) && entry.name !in result && result.size<MAX_ENTRIES)
   val out=ByteArrayOutputStream();val buffer=ByteArray(8192)
   while(true) { val n=input.read(buffer);if(n<0)break;total+=n;require(total<=MAX_SNAPSHOT_BYTES);out.write(buffer,0,n) }
   result[entry.name]=out.toByteArray()
  } }
  hashes(result)
  return result
 }
}
