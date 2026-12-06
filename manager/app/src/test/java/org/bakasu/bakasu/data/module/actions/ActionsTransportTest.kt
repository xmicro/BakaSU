package org.bakasu.bakasu.data.module.actions

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test

class ActionsTransportTest {
    @Test fun readsAndClosesResponse() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("payload").setHeader("ETag", "test"))
            val client = OkHttpClient()
            val result = client.executeCancellable(Request.Builder().url(server.url("/test")).build()) {
                Triple(it.code, it.header("ETag"), it.body!!.string())
            }
            check(result == Triple(200, "test", "payload"))
            check(server.takeRequest(2, TimeUnit.SECONDS)?.path == "/test")
        }
    }

    @Test fun cancellationCancelsCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("delayed").setBodyDelay(10, TimeUnit.SECONDS))
            val canceled = java.util.concurrent.CountDownLatch(1)
            val client = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun canceled(call: Call) { canceled.countDown() }
            }).build()
            val request = Request.Builder().url(server.url("/slow")).build()
            val task = async(kotlinx.coroutines.Dispatchers.IO) { client.executeCancellable(request) { it.body!!.string() } }
            check(server.takeRequest(2, TimeUnit.SECONDS) != null)
            task.cancel()
            check(runCatching { task.await() }.exceptionOrNull() is CancellationException)
            check(canceled.await(2, TimeUnit.SECONDS))
        }
    }
}
