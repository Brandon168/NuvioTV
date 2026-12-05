package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import com.nuvio.tv.domain.model.CatalogRow
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/** AI-1089: an empty search must never be reused, and an empty search gets one fresh try before "No Results". */
class CatalogRepositorySearchCacheTest {
    private val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val emptyPage = page("")
    private val fullPage = page((1..19).joinToString(",") { """{"id":"tt$it","type":"movie","name":"Powder $it"}""" })

    private fun page(metas: String): CatalogResponseDto =
        moshi.adapter(CatalogResponseDto::class.java).fromJson("""{"metas":[$metas]}""")!!

    private fun repository(api: AddonApi): CatalogRepositoryImpl {
        val layoutPrefs = mockk<LayoutPreferenceDataStore> {
            every { customPosterUrlPattern } returns flowOf("")
            every { customPosterEnabledScreens } returns flowOf(com.nuvio.tv.core.poster.CustomPosterScreen.ALL)
        }
        return CatalogRepositoryImpl(
            context = mockk<Context>(relaxed = true),
            api = api,
            layoutPreferenceDataStore = layoutPrefs,
            serverCatalog = mockk(relaxed = true)
        )
    }

    private suspend fun catalog(repo: CatalogRepositoryImpl, extraArgs: Map<String, String>): NetworkResult<CatalogRow> =
        repo.getCatalog(
            addonBaseUrl = "https://addon.example",
            addonId = "addon",
            addonName = "Addon",
            catalogId = "top",
            catalogName = "Top",
            type = "movie",
            skip = 0,
            skipStep = 100,
            extraArgs = extraArgs,
            supportsSkip = false
        ).last()

    @Test
    fun `search goes through the no-cache call and never the home catalog call`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getSearchCatalog(any()) } returns Response.success(fullPage)

        val result = catalog(repository(api), mapOf("search" to "powder")) as NetworkResult.Success

        assertEquals(19, result.data.items.size)
        coVerify(exactly = 1) { api.getSearchCatalog(match { it.endsWith("/search=powder.json") }) }
        coVerify(exactly = 0) { api.getCatalog(any()) }
    }

    @Test
    fun `empty search is retried once from the network and the full answer wins`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getSearchCatalog(any()) } returnsMany
            listOf(Response.success(emptyPage), Response.success(fullPage))

        val result = catalog(repository(api), mapOf("search" to "powder")) as NetworkResult.Success

        assertEquals(19, result.data.items.size)
        coVerify(exactly = 2) { api.getSearchCatalog(any()) }
    }

    @Test
    fun `empty search stays empty when the retry fails`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getSearchCatalog(any()) } returnsMany
            listOf(Response.success(emptyPage), Response.error<CatalogResponseDto>(500, "".toResponseBody(null)))

        val result = catalog(repository(api), mapOf("search" to "powder")) as NetworkResult.Success

        assertTrue(result.data.items.isEmpty())
        coVerify(exactly = 2) { api.getSearchCatalog(any()) }
    }

    @Test
    fun `home catalog keeps the cached call and is not retried when empty`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(emptyPage)

        val result = catalog(repository(api), emptyMap()) as NetworkResult.Success

        assertTrue(result.data.items.isEmpty())
        coVerify(exactly = 1) { api.getCatalog(any()) }
        coVerify(exactly = 0) { api.getSearchCatalog(any()) }
    }
}
