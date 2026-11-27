package pdsync

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.util.Base64
import java.util.zip.ZipInputStream
import kotlin.io.path.writeText
import kotlin.test.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlinx.serialization.json.Json

class WebDavPersistentDiagnosticsTest {
 @TempDir lateinit var temp: Path
 private val id = "ab".repeat(32)
 private val username = "private-test-account"
 private val password = "private-test-password"
 private fun dav(base:String,client:OkHttpClient=OkHttpClient()) =
  AppendOnlyWebDav(base,"private_game","private_profile",username,password,client)
 private fun exported():String = ZipInputStream(ByteArrayInputStream(DiagnosticLog.snapshotExport())).use { zip ->
  buildString { while (zip.nextEntry != null) append(zip.readBytes().decodeToString()) }
 }
 private fun assertPrivate(text:String, vararg extra:String) {
  for (value in listOf(username,password,"private_game","private_profile",id,
    Base64.getEncoder().encodeToString("$username:$password".encodeToByteArray())) + extra)
   assertFalse(value in text,"Diagnostic export leaked a private marker")
 }

 private fun collectionResponse(href:String, type:String = "<d:collection/>", status:String = "HTTP/1.1 200 OK") =
  """<d:multistatus xmlns:d="DAV:"><d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype>$type</d:resourcetype></d:prop><d:status>$status</d:status></d:propstat></d:response></d:multistatus>"""

 @Test fun namespaceFailureEvidenceIsCorrelatedClosedAndDoesNotMutate() {
  val cases = listOf(
   Triple(collectionResponse("/private-base/private_game/private_profile/", status="private-secret-status"), "STATUS_SHAPE", NamespaceFailureReason.UNSAFE_RESPONSE),
   Triple(collectionResponse("https://private-secret.invalid/"), "HREF_UNSAFE", NamespaceFailureReason.UNSAFE_RESPONSE),
   Triple(collectionResponse("/private-secret-other/"), "HREF_MISMATCH", NamespaceFailureReason.UNSAFE_RESPONSE),
   Triple("<private-secret-invalid/>", "XML_MULTISTATUS", NamespaceFailureReason.UNSAFE_RESPONSE),
   Triple("""<d:multistatus xmlns:d="DAV:"><d:response/><d:response/></d:multistatus>""", "RESPONSE_COUNT", NamespaceFailureReason.UNSAFE_RESPONSE),
   Triple(collectionResponse("/private-base/private_game/private_profile/", type="<d:collection/><d:collection/>"), "RESOURCE_TYPE_SHAPE", NamespaceFailureReason.UNSAFE_RESPONSE),
   Triple(collectionResponse("/private-base/private_game/private_profile/", type=""), null, NamespaceFailureReason.NOT_COLLECTION)
  )
  cases.forEachIndexed { index, (body, rule, reason) -> MockWebServer().use { server ->
   DiagnosticLog.configure(temp.resolve("case$index"),"9.8.7-test","linux")
   server.enqueue(MockResponse().setResponseCode(207).setBody(collectionResponse("/private-base/")))
   server.enqueue(MockResponse().setResponseCode(207).setBody(collectionResponse("/private-base/private_game/")))
   server.enqueue(MockResponse().setResponseCode(207).setBody(body))
   server.start()
   val trace=DiagnosticLog.begin(DiagnosticAction.CONNECT,false)
   DiagnosticLog.bind(trace).use {
    val error=assertFailsWith<NamespaceProvisioningException> { dav(server.url("/private-base/").toString()).ensureSimpleNamespace() }
    assertEquals(reason,error.reason)
    assertNull(error.statusCode)
   }
   val text=exported()
   val namespaceLine=text.lines().single { it.contains("\"stage\":\"NAMESPACE\"") }
   assertContains(namespaceLine,"\"operationId\":\"${trace.id}\"")
   assertContains(namespaceLine,"\"result\":\"FAILED\"")
   assertContains(namespaceLine,"\"failure\":\"VALIDATION\"")
   val httpLines=text.lines().filter { it.contains("\"stage\":\"HTTP\"") && it.contains("\"httpStatus\":207") }
   assertEquals(3,httpLines.size)
   httpLines.forEach { assertContains(it,"\"operationId\":\"${trace.id}\"") }
   assertContains(namespaceLine,"\"networkTarget\":\"DAV\"")
   assertContains(namespaceLine,"\"namespaceRole\":\"PROFILE\"")
   assertContains(namespaceLine,"\"namespaceReason\":\"$reason\"")
   if (rule == null) assertFalse("namespaceRule" in namespaceLine)
   else assertContains(namespaceLine,"\"namespaceRule\":\"$rule\"")
   assertEquals(3,server.requestCount)
   repeat(3) { assertEquals("PROPFIND",server.takeRequest().method) }
   assertPrivate(text,"private-base","private-secret",server.url("/").toString())
  } }
 }

 @Test fun namespaceDiagnosticSchemaRejectsInvalidTokens() {
  for (field in listOf("namespaceRole","namespaceReason","namespaceRule")) {
   assertFails { Json.decodeFromString(DiagnosticDetails.Serializer, """{"$field":"private-secret"}""") }
  }
 }

 @Test fun actualHttpStatusesShareOperationAndNeverRecordRequestOrSaveBytes() = MockWebServer().use { server ->
  DiagnosticLog.configure(temp,"9.8.7-test","linux")
  server.enqueue(MockResponse().setResponseCode(201))
  server.enqueue(MockResponse().setResponseCode(200).setBody("private-save-content"))
  server.start()
  val trace=DiagnosticLog.begin(DiagnosticAction.PUSH,false)
  DiagnosticLog.bind(trace).use {
   dav(server.url("/private-base/").toString()).apply {
    writeObject(id,"private-save-content".encodeToByteArray())
    assertEquals("private-save-content",readObject(id)!!.decodeToString())
   }
   trace.record(DiagnosticStage.FINISHED,DiagnosticResult.SUCCEEDED)
  }
  val text=exported()
  for(value in listOf("PUT","GET","201","200","PUSH","SUCCEEDED")) assertTrue(value in text,value)
  assertContains(text, "\"networkTarget\":\"DAV\"")
  assertContains(text, "\"requestDurationMs\":")
  assertEquals(2,server.requestCount)
  assertPrivate(text,"private-base","private-save-content",server.url("/").toString())
 }

 @Test fun namespaceInterceptorStatusIsLoggedWithoutChangingTheThrownFailure() = MockWebServer().use { server ->
  DiagnosticLog.configure(temp,"9.8.7-test","linux")
  server.enqueue(MockResponse().setResponseCode(403));server.start()
  val error=assertFailsWith<NamespaceProvisioningException> { dav(server.url("/").toString()).ensureNamespace() }
  assertEquals(NamespaceFailureReason.FORBIDDEN,error.reason)
  assertEquals(403,error.statusCode)
  val text=exported();assertTrue("PROPFIND" in text);assertTrue("403" in text)
  assertPrivate(text);assertEquals(1,server.requestCount)
 }

 @Test fun transportCategoryDoesNotLeakCauseAndDoesNotRetry() {
  DiagnosticLog.configure(temp,"9.8.7-test","linux")
  var attempts=0
  val client=OkHttpClient.Builder().addInterceptor {
   attempts++;throw SocketTimeoutException("https://private.invalid/?token=secret $password")
  }.build()
  val error=assertFailsWith<IOException> { dav("https://example.invalid/",client).readCommit(id) }
  assertEquals("WebDAV network request failed [TIMEOUT]",error.message)
  assertEquals(IOException::class.java,error.javaClass)
  assertEquals(1,attempts)
  val text=exported();assertTrue("TIMEOUT" in text)
  assertContains(text, "NETWORK_TARGET=DAV")
  assertContains(text, "REQUEST_DURATION_MS=")
  assertPrivate(text,"private.invalid","secret","https://example.invalid")
 }

 @Test fun unavailableLoggingStorageCannotChangeSuccessfulHttpResult() = MockWebServer().use { server ->
  val notDirectory=temp.resolve("not-directory");notDirectory.writeText("private-existing-data")
  DiagnosticLog.configure(notDirectory,"9.8.7-test","linux")
  server.enqueue(MockResponse().setResponseCode(200).setBody("result"));server.start()
  assertEquals("result",dav(server.url("/").toString()).readObject(id)!!.decodeToString())
  assertEquals(1,server.requestCount)
 }

 @Test fun legacyHttpLoggingPreserves404BehaviorAndNoFilePath() = MockWebServer().use { server ->
  DiagnosticLog.configure(temp,"9.8.7-test","linux")
  server.enqueue(MockResponse().setResponseCode(404));server.start()
  assertNull(WebDav(server.url("/private-base/").toString(),"private_game","private_profile",username,password).head())
  val text=exported();assertTrue("GET" in text);assertTrue("404" in text)
  assertPrivate(text,"private-base","head.json");assertEquals(1,server.requestCount)
 }
}
