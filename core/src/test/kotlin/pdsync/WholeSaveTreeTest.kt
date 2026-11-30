package pdsync

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class WholeSaveTreeTest {
 @TempDir lateinit var root:Path

 @Test fun completeTreeRoundTripAndDigest() {
  Files.createDirectories(root.resolve("空 dir/empty"))
  Files.write(root.resolve("空 dir/.pdsync-meta.json"), byteArrayOf(1,2,3))
  val entries=WholeSaveTree.read(root)
  assertEquals(setOf("空 dir/","空 dir/empty/","空 dir/.pdsync-meta.json"),entries.keys)
  val decoded=WholeSaveTree.decode(WholeSaveTree.encode(entries))
  assertEquals(WholeSaveTree.hashes(entries),WholeSaveTree.hashes(decoded))
  assertEquals(WholeSaveTree.contentId(WholeSaveTree.hashes(entries)),WholeSaveTree.contentId(WholeSaveTree.hashes(decoded)))
  assertNotEquals(WholeSaveTree.contentId(WholeSaveTree.hashes(entries)),WholeSaveTree.contentId(WholeSaveTree.hashes(entries-"空 dir/empty/")))
 }

 @Test fun portablePathsAndExplicitParentsAreRequired() {
  assertFalse(WholeSaveTree.validPath("../bad"))
  assertFalse(WholeSaveTree.validPath("CON.txt"))
  assertFalse(WholeSaveTree.validPath("trailing /file"))
  for(char in "<>\"|?*") assertFalse(WholeSaveTree.validPath("bad${char}name"))
  assertFalse(WholeSaveTree.validPath("é".repeat(128)))
  assertTrue(WholeSaveTree.validPath(".hidden/空 dir"))
  assertFailsWith<IllegalArgumentException> { WholeSaveTree.hashes(mapOf("x/file" to byteArrayOf())) }
   assertFailsWith<IllegalArgumentException> { WholeSaveTree.hashes(mapOf("x/" to byteArrayOf(),"X" to byteArrayOf())) }
   assertFailsWith<IllegalArgumentException> { WholeSaveTree.hashes(mapOf("é" to byteArrayOf(),"e\u0301" to byteArrayOf())) }
 }

 @Test fun protocolKeepsLegacyAndFullTreeDomainsSeparate() {
  val files=mapOf("file" to hash("data".encodeToByteArray()))
  val legacy=contentSha256(files);val full=WholeSaveTree.contentId(files)
  assertNotEquals(legacy,full)
  assertEquals("IDENTICAL",SimpleSaveProtocol.kind(files,null,legacy))
  assertEquals("IDENTICAL",SimpleSaveProtocol.kind(files,null,full,true))
  assertEquals("BRANCHED",SimpleSaveProtocol.kind(files,null,legacy,true))
   assertEquals("BOTH_EMPTY",SimpleSaveProtocol.kind(emptyMap(),null,null,true))
   assertEquals("IDENTICAL",SimpleSaveProtocol.kind(emptyMap(),null,WholeSaveTree.contentId(emptyMap()),true))
 }
}
