package pdsync

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pdsync.i18n.ManualUploadFailureMessage
import pdsync.i18n.UiLocale
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ManualUploadQuotaGuidanceTest {
 @TempDir lateinit var root: Path

 @Test fun rejectedSimpleUploadKeepsStatusAndDoesNotPublish() = MockWebServer().use { server ->
  server.enqueue(MockResponse().setResponseCode(404))
  server.enqueue(MockResponse().setResponseCode(404))
  server.enqueue(MockResponse().setResponseCode(405).setBody("Method Not Allowed"))
  server.start()
  val store = AppendOnlyWebDav(server.url("/").toString(), "shattered", "hero", "u", "p").simpleStore()
  val sync = SimpleSaveSync(store, root.resolve("baseline"))
  val snapshot = SaveUpload(mapOf("game.dat" to hash(byteArrayOf(1))), byteArrayOf(2), "name")
  val error = assertFailsWith<WebDavException> { sync.upload({}, { snapshot }) }
  assertEquals(405, error.statusCode)
  assertEquals("PUT", error.method)
  assertEquals("WebDAV HTTP 405", error.message)
  assertNull(sync.baseline())
  assertEquals(3, server.requestCount)
  val latest = requireNotNull(server.takeRequest(5,TimeUnit.SECONDS))
  val deletion = requireNotNull(server.takeRequest(5,TimeUnit.SECONDS))
  val objectPut = requireNotNull(server.takeRequest(5,TimeUnit.SECONDS))
  assertEquals("GET", latest.method)
  assertEquals("/shattered/hero/latest", latest.path)
  assertEquals("/shattered/hero/saves/${contentSha256(snapshot.files)}.deleted.json", deletion.path)
  assertEquals("PUT", objectPut.method)
  assertEquals("/shattered/hero/saves/${contentSha256(snapshot.files)}.zip", objectPut.path)
  assertEquals("*", objectPut.getHeader("If-None-Match"))
 }

 @Test fun classificationAndLocalizedCopy() {
  val find = ManualUploadFailureMessage::find
  val possible = find(DiagnosticAction.PUSH, true, WebDavException(405, "PUT"))!!
  val full = find(DiagnosticAction.PUSH, false, WebDavException(507, "PUT"))!!
  assertSame(full, find(DiagnosticAction.PUSH, true, WebDavException(507, "PUT")))
  assertSame(possible, find(DiagnosticAction.PUSH, true, RuntimeException(WebDavException(405, "PUT"))))
  assertNull(find(DiagnosticAction.PUSH, false, WebDavException(405, "PUT")))
  for (method in listOf("GET", "MKCOL", "DELETE", null)) {
   assertNull(find(DiagnosticAction.PUSH, true, WebDavException(405, method)))
   assertNull(find(DiagnosticAction.PUSH, true, WebDavException(507, method)))
  }
  for (action in DiagnosticAction.entries.filter { it != DiagnosticAction.PUSH }) {
   assertNull(find(action, true, WebDavException(405, "PUT")))
   assertNull(find(action, true, WebDavException(507, "PUT")))
  }
  assertNull(find(DiagnosticAction.PUSH, true, WebDavException(403, "PUT")))
  assertNull(find(DiagnosticAction.PUSH, true, RuntimeException("HTTP 507")))
  try {
   UiLocale.setLocale(Locale.SIMPLIFIED_CHINESE)
   assertEquals("上传失败（HTTP 405）。云端存储空间可能不足，请检查账号配额；如配额充足，请联系服务维护者。", possible.text())
   assertEquals("云端存储空间不足（HTTP 507）。请释放空间或提高配额后重试。", full.text())
   UiLocale.setLocale(Locale.ENGLISH)
   assertEquals("Upload failed (HTTP 405). Cloud storage may be full. Check your account quota or contact the service operator.", possible.text())
   assertEquals("Not enough cloud storage (HTTP 507). Free up space or increase the quota, then try again.", full.text())
  } finally { UiLocale.useSystemLocale() }
 }
}
