package me.rerere.ai.util

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer

private val JSON_MEDIA_TYPE = "application/json".toMediaType()

/**
 * Ported from rikkahub 7b028a40: stream JSON directly into an Okio segmented Buffer
 * to avoid full String + ByteArray allocations on large/image-heavy chat payloads.
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun JsonElement.toJsonRequestBody(): RequestBody {
    val buffer = Buffer()
    json.encodeToStream(JsonElement.serializer(), this, buffer.outputStream())
    return buffer.snapshot().toRequestBody(JSON_MEDIA_TYPE)
}
