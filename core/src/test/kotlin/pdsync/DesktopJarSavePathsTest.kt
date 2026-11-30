package pdsync

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class DesktopJarSavePathsTest {
 @TempDir lateinit var temp:Path
 private fun jar(name:String,title:String?,identity:String?):Path {
  val manifest=Manifest().apply {
   mainAttributes[Attributes.Name.MANIFEST_VERSION]="1.0"
   title?.let { mainAttributes.putValue("Specification-Title",it) }
   identity?.let { mainAttributes.putValue("Implementation-Title",it) }
  }
  return temp.resolve(name).also { JarOutputStream(Files.newOutputStream(it),manifest).close() }
 }
 @Test fun titleAndVendorSelectDifferentGameDirectories() {
  val original=jar("original.jar","Shattered Pixel Dungeon","com.shatteredpixel.shatteredpixeldungeon")
  val mod=jar("mod.jar","Transformation Pixel Dungeon","com.otherteam.game")
  // Foreign-platform rules require Unix-shaped inputs even on the Windows Path provider.
  val linux=SavePathContext("Linux","/fixture",mapOf("XDG_DATA_HOME" to "/fixture/data"))
  assertEquals(Path.of("/fixture/data/.shatteredpixel/shattered-pixel-dungeon").toAbsolutePath(),DesktopJarSavePaths.resolve(original.toString(),linux))
  assertEquals(Path.of("/fixture/data/.otherteam/transformation-pixel-dungeon").toAbsolutePath(),DesktopJarSavePaths.resolve(mod.toString(),linux))
  assertEquals("shattered",DesktopJarSavePaths.bind(original.toString(),linux).adapter.id)
  assertEquals(GameCloudIdentity.namespace("com.otherteam.game"),DesktopJarSavePaths.bind(mod.toString(),linux).adapter.id)
  assertNotEquals(DesktopJarSavePaths.bind(original.toString(),linux).adapter.id,DesktopJarSavePaths.bind(mod.toString(),linux).adapter.id)
  val mac=SavePathContext("Mac OS X","/fixture")
  assertEquals(Path.of("/fixture/Library/Application Support/Transformation Pixel Dungeon").toAbsolutePath(),DesktopJarSavePaths.resolve(mod.toString(),mac))
  val windows=SavePathContext("Windows 10","C:/Users/Fixture")
  assertEquals(Path.of("C:/Users/Fixture/AppData/Roaming/.otherteam/Transformation Pixel Dungeon").toAbsolutePath(),DesktopJarSavePaths.resolve(mod.toString(),windows))
 }
 @Test fun missingAndUnsafeMetadataNeverFallBackToOriginalGame() {
  val linux=SavePathContext("Linux","/fixture")
  for(jar in listOf(jar("missing.jar",null,null),jar("unsafe.jar","../other","com.vendor.game"),jar("vendor.jar","Game","com../evil"))) {
   assertFails { DesktopJarSavePaths.resolve(jar.toString(),linux) }
  }
 }
 @Test fun changedJarIdentityInvalidatesExistingBinding() {
  val file=jar("game.jar","Game","com.vendor.game")
  val os=if(System.getProperty("os.name").contains("Windows")) "Windows 10" else "Linux"
  val binding=DesktopJarSavePaths.bind(file.toString(),SavePathContext(os,temp.toString()))
  binding.location.resolve()
  jar("game.jar","Game","com.other.game")
  assertFails { binding.location.resolve() }
 }
 @Test
 @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
 fun defaultDirectoryRejectsSymlinkedAncestorBeforeCreationOrCanonicalization() {
  val actual=Files.createDirectory(temp.resolve("actual"))
  val link=Files.createSymbolicLink(temp.resolve("linked"),actual)
  val location=DefaultProfileLocation(SavePathContext("Linux",temp.toString()),GameSavePaths { link.resolve("saves").toString() })
  assertFails { location.prepareDefaultDirectory() }
  assertFalse(Files.exists(actual.resolve("saves")))
  Files.createDirectory(actual.resolve("saves"))
  assertFails { location.requireDirectory() }
 }
}
