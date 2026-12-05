package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.safeApiCall
import com.nuvio.tv.core.poster.withCustomPosterUrls
import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.messageRes
import com.nuvio.tv.data.mediaserver.serverFailure
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.repository.CatalogRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CatalogRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: AddonApi,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val serverCatalog: ServerCatalog
) : CatalogRepository {
    companion object {
        private const val TAG = "CatalogRepository"

        /** A search puts `search=<query>` in the path (`/catalog/<type>/<id>/search=<q>.json`) or in the query. */
        private val SEARCH_URL = Regex("[/?&]search=")
    }

    override fun getCatalog(
        addonBaseUrl: String,
        addonId: String,
        addonName: String,
        catalogId: String,
        catalogName: String,
        type: String,
        skip: Int,
        skipStep: Int,
        extraArgs: Map<String, String>,
        supportsSkip: Boolean,
        posterScreen: com.nuvio.tv.core.poster.CustomPosterScreen
    ): Flow<NetworkResult<CatalogRow>> = flow {
        emit(NetworkResult.Loading)

        if (ServerCatalog.isServerAddon(addonBaseUrl)) {
            val row = try {
                serverCatalog.catalog(addonBaseUrl, addonId, addonName, catalogId, catalogName, type, skip, extraArgs)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                emit(NetworkResult.Error(context.getString(error.serverFailure().messageRes())))
                return@flow
            }
            emit(NetworkResult.Success(row))
            return@flow
        }

        val url = buildCatalogUrl(addonBaseUrl, type, catalogId, skip, extraArgs)
        Log.d(
            TAG,
            "Fetching catalog addonId=$addonId addonName=$addonName type=$type catalogId=$catalogId skip=$skip skipStep=$skipStep supportsSkip=$supportsSkip url=$url"
        )

        val isSearch = SEARCH_URL.containsMatchIn(url)
        when (val result = fetchCatalog(url, isSearch)) {
            is NetworkResult.Success -> {
                var response = result.data
                var items = mapMetas(response, type, addonBaseUrl, posterScreen)
                if (isSearch && items.isEmpty()) {
                    // "No Results" is shown for an empty search, so ask the origin once more before showing it.
                    Log.w(
                        TAG,
                        "Search came back empty addonId=$addonId catalogId=$catalogId rawItemCount=${response.metas.size}, retrying once"
                    )
                    when (val retry = fetchCatalog(url, isSearch = true)) {
                        is NetworkResult.Success -> {
                            response = retry.data
                            items = mapMetas(response, type, addonBaseUrl, posterScreen)
                        }
                        is NetworkResult.Error -> Log.w(
                            TAG,
                            "Search retry failed addonId=$addonId catalogId=$catalogId code=${retry.code} message=${retry.message}, keeping the empty result"
                        )
                        NetworkResult.Loading -> { /* Not produced by a network call */ }
                    }
                }
                val rawItemCount = response.metas.size
                Log.d(
                    TAG,
                    "Catalog fetch success addonId=$addonId type=$type catalogId=$catalogId rawItemCount=$rawItemCount items=${items.size}"
                )

                val catalogRow = CatalogRow(
                    addonId = addonId,
                    addonName = addonName,
                    addonBaseUrl = addonBaseUrl,
                    catalogId = catalogId,
                    catalogName = catalogName,
                    type = ContentType.fromString(type),
                    rawType = type,
                    items = items,
                    isLoading = false,
                    hasMore = supportsSkip && rawItemCount > 0,
                    currentPage = if (skipStep > 0) skip / skipStep else 0,
                    supportsSkip = supportsSkip,
                    skipStep = skipStep,
                    nextSkip = if (supportsSkip && rawItemCount > 0) skip + rawItemCount else skip,
                    extraArgs = extraArgs
                )
                emit(NetworkResult.Success(catalogRow))
            }
            is NetworkResult.Error -> {
                Log.w(
                    TAG,
                    "Catalog fetch failed addonId=$addonId type=$type catalogId=$catalogId code=${result.code} message=${result.message} url=$url"
                )
                emit(result)
            }
            NetworkResult.Loading -> { /* Already emitted */ }
        }
    }

    /** Search requests skip the OkHttp cache (see AddonApi.getSearchCatalog); home catalogs stay cached. */
    private suspend fun fetchCatalog(url: String, isSearch: Boolean): NetworkResult<CatalogResponseDto> =
        safeApiCall(context) { if (isSearch) api.getSearchCatalog(url) else api.getCatalog(url) }

    private suspend fun mapMetas(
        response: CatalogResponseDto,
        type: String,
        addonBaseUrl: String,
        posterScreen: com.nuvio.tv.core.poster.CustomPosterScreen
    ): List<MetaPreview> {
        val posterPattern = layoutPreferenceDataStore.customPosterUrlPattern
            .let { flow -> flow.first() }
        val enabledScreens = layoutPreferenceDataStore.customPosterEnabledScreens.first()

        return response.metas
            .mapNotNull { it?.toDomainOrNull(type, addonBaseUrl) }
            .distinctBy { it.id }
            .withCustomPosterUrls(
                com.nuvio.tv.core.poster.patternForScreen(posterPattern, posterScreen, enabledScreens)
            )
    }

    private fun buildCatalogUrl(
        baseUrl: String,
        type: String,
        catalogId: String,
        skip: Int,
        extraArgs: Map<String, String>
    ): String {
        val trimmedBase = baseUrl.trimEnd('/')
        val queryStart = trimmedBase.indexOf('?')
        val basePath = if (queryStart >= 0) trimmedBase.substring(0, queryStart).trimEnd('/') else trimmedBase
        val baseQuery = if (queryStart >= 0) trimmedBase.substring(queryStart) else ""

        val catalogPath = if (extraArgs.isEmpty()) {
            if (skip > 0) {
                "$basePath/catalog/$type/$catalogId/skip=$skip.json"
            } else {
                "$basePath/catalog/$type/$catalogId.json"
            }
        } else {
            val allArgs = LinkedHashMap<String, String>()
            allArgs.putAll(extraArgs)

            if (!allArgs.containsKey("skip") && skip > 0) {
                allArgs["skip"] = skip.toString()
            }

            val encodedArgs = allArgs.entries.joinToString("&") { (key, value) ->
                "${encodeArg(key)}=${encodeArg(value)}"
            }

            "$basePath/catalog/$type/$catalogId/$encodedArgs.json"
        }

        return catalogPath + baseQuery
    }

    private fun encodeArg(value: String): String {
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
