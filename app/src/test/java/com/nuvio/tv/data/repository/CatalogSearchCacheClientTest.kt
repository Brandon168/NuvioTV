package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.data.remote.api.AddonApi
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * AI-1089 on the real OkHttp stack (the app's own clients and cache): a search must neither read nor
 * write the addon cache, while a home catalog still does. The control test proves the cache is live here.
 */
class CatalogSearchCacheClientTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val answers = ConcurrentLinkedQueue<MockResponse>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            // A request nobody queued answers 599 instead of hanging the test.
            override fun dispatch(request: RecordedRequest): MockResponse =
                answers.poll() ?: MockResponse().setResponseCode(599)
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** `count` metas, served as JSON. Zero metas is the empty answer that stuck in the cache. */
    private fun metas(count: Int): String =
        (1..count).joinToString(",", prefix = "{\"metas\":[", postfix = "]}") {
            """{"id":"tt$it","type":"movie","name":"Powder $it"}"""
        }

    /** A cacheable 200: the addon's max-age on an empty search is what kept "No Results" on screen. */
    private fun answer(body: String): MockResponse = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setHeader("Cache-Control", "max-age=3600")
        .setBody(body)

    private fun addonApi(): AddonApi {
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns tmp.root
        }
        val client = NetworkModule.provideAddonPermissiveOkHttpClient(
            context,
            NetworkModule.provideOkHttpClient(context)
        )
        val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
        return Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(client)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(AddonApi::class.java)
    }

    private fun searchUrl(): String = server.url("/catalog/movie/top/search=powder.json").toString()

    private fun homeUrl(): String = server.url("/catalog/movie/top.json").toString()

    @Test
    fun `repeated search after an empty answer goes back to the network`() = runBlocking {
        answers.add(answer(metas(0)))
        answers.add(answer(metas(19)))
        val api = addonApi()

        val first = api.getSearchCatalog(searchUrl()).body()!!
        val second = api.getSearchCatalog(searchUrl()).body()!!

        assertEquals(0, first.metas.size)
        assertEquals(19, second.metas.size)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `repeated search never reads a cacheable answer back`() = runBlocking {
        answers.add(answer(metas(19)))
        answers.add(answer(metas(19)))
        val api = addonApi()

        api.getSearchCatalog(searchUrl())
        api.getSearchCatalog(searchUrl())

        assertEquals(2, server.requestCount)
    }

    @Test
    fun `home catalog is still served from the cache`() = runBlocking {
        answers.add(answer(metas(19)))
        val api = addonApi()

        val first = api.getCatalog(homeUrl()).body()!!
        val second = api.getCatalog(homeUrl()).body()!!

        assertEquals(19, first.metas.size)
        assertEquals(19, second.metas.size)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `control - the old call path reuses the cached empty search`() = runBlocking {
        answers.add(answer(metas(0)))
        answers.add(answer(metas(19)))
        val api = addonApi()

        val first = api.getCatalog(searchUrl()).body()!!
        val second = api.getCatalog(searchUrl()).body()!!

        assertEquals(0, first.metas.size)
        assertEquals(0, second.metas.size)
        assertEquals(1, server.requestCount)
    }
}
