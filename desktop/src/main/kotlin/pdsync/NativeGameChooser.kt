package pdsync

import pdsync.i18n.DesktopMessages

import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileFilter
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal object NativeGameChooser {
 fun usesSwingChooser(osName: String): Boolean = osName.equals("Linux", ignoreCase = true)

 fun accepts(name: String): Boolean = name.endsWith(".jar", ignoreCase = true)

 fun selection(directory: String?, file: String?): String? {
  if (file == null) return null // Cancel must not reuse the previous selection.
  require(accepts(file)) { DesktopMessages.SELECT_A_JAR_FILE_THE_PREVIOUS_GAME_SELECTION_IS_UNCHANGED.text() }
  require(!directory.isNullOrBlank()) { DesktopMessages.CANNOT_DETERMINE_THE_SELECTED_FILE_S_LOCATION.text() }
  return File(directory, file).absolutePath
 }

 private fun initialDirectory(initial: String): File =
  initial.takeIf { it.isNotBlank() }?.let { File(it).absoluteFile.parentFile }
   ?: File(System.getProperty("user.home"))

 fun nativeDialog(parent: Frame, initial: String): FileDialog = FileDialog(parent, DesktopMessages.CHOOSE_TARGET_GAME_JAR_READ_ONLY_NOT_RUN.text(), FileDialog.LOAD).apply {
  isMultipleMode = false
  directory = initialDirectory(initial).path
  // Windows does not implement FilenameFilter; the native filename pattern plus
  // selection validation enforce the same extension rule there.
  file = "*.jar"
  filenameFilter = java.io.FilenameFilter { _, name -> accepts(name) }
 }

 fun swingChooser(initial: String): JFileChooser = JFileChooser(initialDirectory(initial)).apply {
  dialogTitle = DesktopMessages.CHOOSE_TARGET_GAME_JAR_READ_ONLY_NOT_RUN.text()
  fileSelectionMode = JFileChooser.FILES_ONLY
  isMultiSelectionEnabled = false
  isAcceptAllFileFilterUsed = false
  fileFilter = object : FileFilter() {
   override fun accept(file: File): Boolean = file.isDirectory || accepts(file.name)
   override fun getDescription(): String = "*.jar"
  }
 }

 suspend fun choose(parent: Frame, initial: String): String? = suspendCoroutine { continuation ->
  SwingUtilities.invokeLater {
   try {
    val selected = if (usesSwingChooser(System.getProperty("os.name"))) {
     // AWT's Linux FileDialog can render blank on KDE Wayland. Swing's default
     // portable look and feel avoids that native peer without changing global settings.
     val chooser = swingChooser(initial)
     if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) {
      chooser.selectedFile?.absoluteFile?.let { selection(it.parent, it.name) }
     } else null
    } else {
     val chooser = nativeDialog(parent, initial)
     try {
      chooser.isVisible = true
      selection(chooser.directory, chooser.file)
     } finally { chooser.dispose() }
    }
    continuation.resume(selected)
   } catch (e: Exception) { continuation.resumeWithException(e) }
  }
 }
}
