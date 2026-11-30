package pdsync

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale
import java.util.jar.Manifest
import java.util.zip.ZipFile

/** Resolve the launcher's own OS data location without executing or identifying game code. */
object DesktopJarSavePaths {
 data class Identity(val title:String,val packageName:String)
 class Binding internal constructor(val identity:Identity,val location:DefaultProfileLocation) {
  val adapter:GameAdapter = object:GameAdapter {
   override val packageName=identity.packageName
   override val id=GameCloudIdentity.namespace(packageName)
   override fun includes(name:String)=true
   override fun compatible(source:String,target:String)=true
   override fun launchCommand(executable:Path)=listOf(executable.toString())
  }
 }
 fun bind(jar:String,context:SavePathContext=SavePathContext.current()):Binding {
   val identity=identity(jar)
   val location=DefaultProfileLocation(context,GameSavePaths {
    require(identity(jar)==identity) { "Game JAR identity changed; select it again" }
    resolvePath(identity,it)
   })
  return Binding(identity,location)
 }
  fun location(jar:String,context:SavePathContext=SavePathContext.current()):DefaultProfileLocation =
   DefaultProfileLocation(context,GameSavePaths { resolvePath(jar,it) })

  fun resolve(jar:String,context:SavePathContext):Path = Path.of(resolvePath(jar,context)).toAbsolutePath()
  internal fun resolvePath(jar:String,context:SavePathContext):String = resolvePath(identity(jar),context)
 private fun identity(jar:String):Identity {
  require(jar.isNotBlank()) { "Select a game JAR to determine its save location" }
  val raw=Path.of(jar);require(raw.isAbsolute) { "Game JAR path must be absolute" }
  val path=SafePaths.checked(raw)
  require(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) { "Game JAR is unavailable" }
  val manifest=ZipFile(path.toFile()).use { zip ->
   val entry=requireNotNull(zip.getEntry("META-INF/MANIFEST.MF")) { "Game save location is unknown: JAR manifest missing" }
   require(!entry.isDirectory && entry.size in 0..65536) { "Game JAR manifest is too large" }
   val bytes=zip.getInputStream(entry).use { it.readUpTo(65537) }
   require(bytes.size<=65536)
   Manifest(bytes.inputStream())
  }
  val title=requireNotNull(manifest.mainAttributes.getValue("Specification-Title")) { "Game save location is unknown: title missing" }
  val identity=requireNotNull(manifest.mainAttributes.getValue("Implementation-Title")) { "Game save location is unknown: vendor missing" }
  requireGamePackage(identity)
  return Identity(title,identity)
 }
  private fun resolvePath(identity:Identity,context:SavePathContext):String {
  val title=identity.title
  val vendor=identity.packageName.split('.')[1]
  fun component(value:String):String {
   require(value.isNotBlank() && '/' !in value && WholeSaveTree.validPath(value) && !value.endsWith('/')) { "Unsafe game save location metadata" }
   return value
  }
  component(title);component(vendor)
   // Resolve the selected OS's lexical rules before invoking the host filesystem provider.
   val parent=ShatteredDefaultSavePaths.resolve(context).substringBeforeLast('/')
   return if(context.osName.contains("Mac") && !context.osName.contains("FreeBSD")) {
    "$parent/$title"
   } else if(context.osName.contains("Windows") && !context.osName.contains("FreeBSD")) {
    "${parent.substringBeforeLast('/')}/.$vendor/$title"
   } else {
    val slug=component(title.lowercase(Locale.ROOT).replace(" ","-"))
    "${parent.substringBeforeLast('/')}/.$vendor/$slug"
   }
 }
}
