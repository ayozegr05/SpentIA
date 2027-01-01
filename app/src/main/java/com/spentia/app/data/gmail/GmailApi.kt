package com.spentia.app.data.gmail

import java.io.IOException
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * GMAIL-01b: injectable boundary over the Gmail REST API
 * (`gmail.googleapis.com/gmail/v1/users/me`).
 *
 * Everything the sync engine needs is behind [GmailApi] so the whole
 * pipeline is unit-testable with a synthetic fake — no real mailbox is
 * ever required. The caller owns the access token: it arrives fresh
 * from Play Services per call and is never stored (GMAIL-01 §5.2).
 *
 * Error contract: transport failures surface as [GmailApiException]
 * with the HTTP status (or `null` for network-level IOException), so
 * the sync layer can apply the §5.2 taxonomy:
 *  - 401 → TOKEN_EXPIRED (invalidate cached token, renew, retry once;
 *    persistent → REVOKED)
 *  - 404 → expired history cursor on `history.list` → bounded
 *    bootstrap; deleted message on `messages.get` → skipped
 *  - 429 / 5xx / IOException → TRANSIENT → WorkManager backoff retry
 */

// ---------- DTOs (Gson field names match the REST schema) ----------

data class GmailProfile(
    val historyId: String,
    val messagesTotal: Int? = null,
    val threadsTotal: Int? = null
)

data class GmailMessageRef(val id: String, val threadId: String? = null)

data class GmailMessagePage(
    val messages: List<GmailMessageRef>? = null,
    val nextPageToken: String? = null
)

/** `history.added` / `history.labelsRemoved` record entries. */
data class GmailHistoryAdded(val message: GmailMessageRef)

data class GmailHistoryLabelsRemoved(
    val message: GmailMessageRef,
    val labelIds: List<String>? = null
)

data class GmailHistoryRecord(
    val id: String? = null,
    val messages: List<GmailMessageRef>? = null,
    val messagesAdded: List<GmailHistoryAdded>? = null,
    val labelsRemoved: List<GmailHistoryLabelsRemoved>? = null
)

data class GmailHistoryPage(
    val history: List<GmailHistoryRecord>? = null,
    val nextPageToken: String? = null,
    val historyId: String
)

data class GmailHeader(val name: String, val value: String)

data class GmailPartBody(
    val data: String? = null,
    val size: Int? = null
)

data class GmailPayload(
    val headers: List<GmailHeader>? = null,
    val mimeType: String? = null,
    val body: GmailPartBody? = null,
    val parts: List<GmailPayload>? = null
)

/** METADATA-format message: identifiers, labels and headers only —
 *  no body, no snippet is ever requested in observation mode. */
data class GmailMessage(
    val id: String,
    val threadId: String? = null,
    val labelIds: List<String>? = null,
    val internalDate: String? = null,
    val payload: GmailPayload? = null
) {
    fun header(name: String): List<String> =
        payload?.headers.orEmpty()
            .filter { it.name.equals(name, ignoreCase = true) }
            .map { it.value }
}

/** API failure with the HTTP status preserved (null = transport). */
class GmailApiException(
    val httpCode: Int?,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

// ---------- Injectable boundary ----------

interface GmailApi {

    /** `users.getProfile` — supplies the H0 `historyId` watermark that
     *  bootstrap must capture BEFORE listing (GMAIL-01 §5.1.1). */
    suspend fun getProfile(accessToken: String): GmailProfile

    /** `messages.list?q=…` — bounded bootstrap listing. */
    suspend fun listMessages(
        accessToken: String,
        query: String,
        pageToken: String?
    ): GmailMessagePage

    /** `history.list?startHistoryId=…&historyTypes=messageAdded
     *  &historyTypes=labelRemoved` (repeated param per value, §5.1.3;
     *  no `labelId` — archived mail stays in scope). 404 = cursor
     *  expired. */
    suspend fun listHistory(
        accessToken: String,
        startHistoryId: String,
        pageToken: String?
    ): GmailHistoryPage

    /** `messages.get` in METADATA format restricted to the headers the
     *  sender policy needs — never FULL (bodies are a GMAIL-01c concern
     *  and are neither fetched nor stored in observation mode). */
    suspend fun getMessage(accessToken: String, messageId: String): GmailMessage

    /** GMAIL-01c: `messages.get` in FULL format — headers AND MIME
     *  bodies. Restricted to candidate messages that already passed
     *  the §4.5 sender-consistency heuristic; the parsed body is
     *  never persisted raw (only the minimal snapshotJson evidence
     *  of §4.1). */
    suspend fun getMessageFull(accessToken: String, messageId: String): GmailMessage

    companion object {
        /** Headers fetched for sender validation (§4.5) — nothing else. */
        val METADATA_HEADERS = listOf("From", "Authentication-Results")
    }
}

// ---------- Retrofit implementation ----------

private interface GmailRestService {

    @GET("v1/users/me/profile")
    suspend fun getProfile(
        @Header("Authorization") auth: String
    ): GmailProfile

    @GET("v1/users/me/messages")
    suspend fun listMessages(
        @Header("Authorization") auth: String,
        @Query("q") query: String,
        @Query("pageToken") pageToken: String?,
        @Query("maxResults") maxResults: Int
    ): GmailMessagePage

    @GET("v1/users/me/history")
    suspend fun listHistory(
        @Header("Authorization") auth: String,
        @Query("startHistoryId") startHistoryId: String,
        @Query("historyTypes") historyTypes: List<String>,
        @Query("pageToken") pageToken: String?
    ): GmailHistoryPage

    @GET("v1/users/me/messages/{id}")
    suspend fun getMessage(
        @Header("Authorization") auth: String,
        @Path("id") id: String,
        @Query("format") format: String,
        @Query("metadataHeaders") metadataHeaders: List<String>
    ): GmailMessage

    @GET("v1/users/me/messages/{id}")
    suspend fun getMessageFull(
        @Header("Authorization") auth: String,
        @Path("id") id: String,
        @Query("format") format: String
    ): GmailMessage
}

class RetrofitGmailApi private constructor(
    private val service: GmailRestService
) : GmailApi {

    override suspend fun getProfile(accessToken: String): GmailProfile =
        wrap { service.getProfile(bearer(accessToken)) }

    override suspend fun listMessages(
        accessToken: String,
        query: String,
        pageToken: String?
    ): GmailMessagePage = wrap {
        service.listMessages(bearer(accessToken), query, pageToken, PAGE_SIZE)
    }

    override suspend fun listHistory(
        accessToken: String,
        startHistoryId: String,
        pageToken: String?
    ): GmailHistoryPage = wrap {
        service.listHistory(
            bearer(accessToken), startHistoryId, HISTORY_TYPES, pageToken
        )
    }

    override suspend fun getMessage(
        accessToken: String,
        messageId: String
    ): GmailMessage = wrap {
        service.getMessage(
            bearer(accessToken), messageId, "METADATA",
            GmailApi.METADATA_HEADERS
        )
    }

    override suspend fun getMessageFull(
        accessToken: String,
        messageId: String
    ): GmailMessage = wrap {
        service.getMessageFull(bearer(accessToken), messageId, "FULL")
    }

    private fun bearer(token: String) = "Bearer $token"

    private suspend fun <T> wrap(call: suspend () -> T): T = try {
        call()
    } catch (e: HttpException) {
        throw GmailApiException(e.code(), "http_${e.code()}", e)
    } catch (e: IOException) {
        throw GmailApiException(null, "network", e)
    }

    companion object {
        const val PAGE_SIZE = 100
        val HISTORY_TYPES = listOf("messageAdded", "labelRemoved")

        fun create(): GmailApi = RetrofitGmailApi(
            Retrofit.Builder()
                .baseUrl("https://gmail.googleapis.com/gmail/")
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(GmailRestService::class.java)
        )
    }
}
