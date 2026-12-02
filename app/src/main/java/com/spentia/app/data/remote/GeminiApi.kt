package com.spentia.app.data.remote

import com.google.gson.annotations.SerializedName
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

data class InlineData(
    @SerializedName("mime_type") val mimeType: String,
    val data: String
)

data class Part(
    val text: String? = null,
    @SerializedName("inline_data") val inlineData: InlineData? = null
)

data class Content(
    val parts: List<Part>? = null,
    val role: String? = null
)

data class GenerateContentRequest(
    val contents: List<Content>,
    val systemInstruction: Content? = null
)

data class Candidate(val content: Content? = null)

data class GenerateContentResponse(val candidates: List<Candidate>? = null)

interface GeminiApi {

    @POST("v1beta/models/{model}:generateContent")
    suspend fun generateContent(
        @Query("key") apiKey: String,
        @Path("model") model: String,
        @Body request: GenerateContentRequest
    ): GenerateContentResponse
}

object GeminiClient {

    val api: GeminiApi by lazy {
        Retrofit.Builder()
            .baseUrl("https://generativelanguage.googleapis.com/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(GeminiApi::class.java)
    }
}
