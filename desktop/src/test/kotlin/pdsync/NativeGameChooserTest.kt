package pdsync

import java.awt.FileDialog
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.io.File
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlin.test.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.io.TempDir
import pdsync.i18n.DesktopMessages

class NativeGameChooserTest {
 @Test fun onlyLinuxUsesTheSwingChooser() {
  assertTrue(NativeGameChooser.usesSwingChooser("Linux"))
  assertFalse(NativeGameChooser.usesSwingChooser("Windows 11"))
  assertFalse(NativeGameChooser.usesSwingChooser("Mac OS X"))
 }
 @Test fun jarFilterIsCaseInsensitiveAndRejectsOtherFiles() {
  assertTrue(NativeGameChooser.accepts("game.jar"))
  assertTrue(NativeGameChooser.accepts("GAME.JAR"))
  for (name in listOf("game.exe", "game.jar.txt", "game", "*.zip")) assertFalse(NativeGameChooser.accepts(name))
 }
 @Test fun cancelNeverReturnsTheInitialDirectoryOrPreviousSelection() {
  assertNull(NativeGameChooser.selection("previous-directory", null))
  assertNull(NativeGameChooser.selection(null, null))
 }
 @Test fun manuallyEnteredNonJarIsRejectedAndValidPathPreservesSpaces() {
  assertFailsWith<IllegalArgumentException> { NativeGameChooser.selection("directory", "game.exe") }
  assertFailsWith<IllegalArgumentException> { NativeGameChooser.selection(null, "game.jar") }
  assertEquals(File("folder with spaces", "game.JAR").absolutePath, NativeGameChooser.selection("folder with spaces", "game.JAR"))
 }
 @Test fun linuxChooserStartsInPreviousDirectoryWithOneJarFilter(@TempDir directory: File) {
  val previous = File(directory, "previous game.jar")
  SwingUtilities.invokeAndWait {
   val chooser = NativeGameChooser.swingChooser(previous.path)
   assertEquals(DesktopMessages.CHOOSE_TARGET_GAME_JAR_READ_ONLY_NOT_RUN.text(), chooser.dialogTitle)
   assertEquals(directory, chooser.currentDirectory)
   assertNull(chooser.selectedFile)
   assertEquals(JFileChooser.FILES_ONLY, chooser.fileSelectionMode)
   assertFalse(chooser.isMultiSelectionEnabled)
   assertFalse(chooser.isAcceptAllFileFilterUsed)
   assertContentEquals(listOf(chooser.fileFilter), chooser.choosableFileFilters.toList())
   assertTrue(chooser.fileFilter.accept(directory)) // Directories are still browsable.
   assertTrue(chooser.fileFilter.accept(File(directory, "game.JAR")))
   assertFalse(chooser.fileFilter.accept(File(directory, "other.txt")))
  }
 }
 @Test fun nativeBackendKeepsItsOwnedModalDialogAndJarPattern() {
  assumeFalse(GraphicsEnvironment.isHeadless(), "A real native dialog requires a graphical display")
  SwingUtilities.invokeAndWait {
   val parent = Frame()
   try {
    repeat(2) {
     val chooser = NativeGameChooser.nativeDialog(parent, File("folder with spaces", "previous.jar").absolutePath)
     try {
      assertSame(parent, chooser.owner)
      assertTrue(chooser.isModal)
      assertEquals(FileDialog.LOAD, chooser.mode)
      assertFalse(chooser.isMultipleMode)
      assertEquals("*.jar", chooser.file)
      assertEquals(File("folder with spaces").absolutePath, chooser.directory)
      assertTrue(chooser.filenameFilter.accept(null, "game.JAR"))
      assertFalse(chooser.filenameFilter.accept(null, "game.exe"))
     } finally { chooser.dispose() }
     assertFalse(chooser.isDisplayable)
    }
   } finally { parent.dispose() }
  }
 }
}
