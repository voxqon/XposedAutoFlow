package com.github.voxqon.xposed.autoflow.app

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WebhookTransportTest {
    @Test
    fun rendersJsonAndOnlyReportsStatusWithoutExposingHeadersUrlOrResponse() = MockWebServer().use { server ->
        val transport = transportTo(server)
        server.enqueue(MockResponse().setResponseCode(200).setBody("server secret"))
        val outcomes = LinkedBlockingQueue<Pair<Boolean, String>>()
        transport.start(WebhookRequest("https://example.invalid/webhook/private-key", "POST",
            JSONObject().put("Authorization", "Bearer local-secret"), """{"rule":"{{ruleName}}"}"""), "\"中文\\") { ok, detail ->
            outcomes.offer(ok to detail)
        }
        assertEquals(true to "HTTP 200", outcomes.poll(5, TimeUnit.SECONDS))
        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", recorded.method)
        assertEquals("Bearer local-secret", recorded.getHeader("Authorization"))
        assertEquals("\"中文\\", JSONObject(recorded.body.readUtf8()).getString("rule"))
        assertNull(outcomes.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun onlyTransientFailuresRetryAndRedirectsAreNotFollowed() = MockWebServer().use { server ->
        val transport = transportTo(server)
        val results = LinkedBlockingQueue<Pair<Boolean, String>>()
        val spec = WebhookRequest("https://example.invalid/endpoint", "GET", retries = 1)
        fun start() = transport.start(spec, "rule") { ok, detail -> results.offer(ok to detail) }
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200))
        start()
        assertEquals(true to "HTTP 200", results.poll(5, TimeUnit.SECONDS))
        assertEquals(2, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(404))
        start()
        assertEquals(false to "HTTP 404", results.poll(5, TimeUnit.SECONDS))
        server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", "/secret"))
        start()
        assertEquals(false to "HTTP 307", results.poll(5, TimeUnit.SECONDS))
        assertEquals(4, server.requestCount)
    }

    @Test
    fun timeoutAndDisconnectEachReportOneFailure() {
        assertFailure(SocketPolicy.NO_RESPONSE, 2, "HTTP 请求超时")
        assertFailure(SocketPolicy.DISCONNECT_AFTER_REQUEST, 15, "网络不可用")
    }

    private fun assertFailure(policy: SocketPolicy, timeoutSeconds: Int, expectedMessage: String) =
        MockWebServer().use { server ->
            val dispatcher = Dispatcher()
            val finished = CountDownLatch(1)
            dispatcher.idleCallback = Runnable { finished.countDown() }
            val results = LinkedBlockingQueue<Pair<Boolean, String>>()
            val spec = WebhookRequest("https://example.invalid/endpoint", "GET", timeoutSeconds = timeoutSeconds)
            server.enqueue(MockResponse().setSocketPolicy(policy))
            transportTo(server, dispatcher).start(spec, "rule") { ok, detail -> results.offer(ok to detail) }
            assertNotNull("Server did not receive the request", server.takeRequest(10, TimeUnit.SECONDS))
            assertTrue("Request did not finish", finished.await(20, TimeUnit.SECONDS))
            assertEquals(listOf(false to expectedMessage), results.toList())
        }

    @Test
    fun cancellingAnInFlightRequestDoesNotReportAResult() = MockWebServer().use { server ->
        val dispatcher = Dispatcher()
        val finished = CountDownLatch(1)
        dispatcher.idleCallback = Runnable { finished.countDown() }
        val results = LinkedBlockingQueue<Pair<Boolean, String>>()
        val spec = WebhookRequest("https://example.invalid/endpoint", "GET", timeoutSeconds = 15)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val cancel = transportTo(server, dispatcher).start(spec, "rule") { ok, detail -> results.offer(ok to detail) }
        assertNotNull("Server did not receive the request", server.takeRequest(10, TimeUnit.SECONDS))
        cancel()
        assertTrue("Cancelled request did not finish", finished.await(10, TimeUnit.SECONDS))
        assertTrue("Cancelled request reported a result", results.isEmpty())
    }

    @Test
    fun rejectsPlainHttpAndAutomaticPostRetry() {
        assertThrows(IllegalArgumentException::class.java) {
            WebhookRequest("http://example.invalid", "GET").request("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            WebhookRequest("https://example.invalid", "POST", retries = 1).request("")
        }
    }

    // Route only the test client's already validated HTTPS requests to the local MockWebServer.
    private fun transportTo(server: MockWebServer, dispatcher: Dispatcher = Dispatcher()) =
        WebhookTransport(OkHttpClient.Builder().dispatcher(dispatcher).addInterceptor { chain ->
            val request = chain.request()
            check(request.url.isHttps && request.url.host == "example.invalid")
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build())
}
