package varro.server

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import com.google.gson.stream.MalformedJsonException
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Copies a message history without attachments and file bodies, so they are never held in memory. */
internal object HistoryProjection {
    private val attachmentKeys = setOf("uri", "url", "data")
    private val fileBodyKeys = setOf("patch", "before", "after")

    fun read(stream: InputStream, maxBytes: Long): String {
        val kept = ByteArrayOutputStream()
        val bounded = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (kept.size() + length > maxBytes) throw OpenCodeResponseTooLargeException(maxBytes)
                kept.write(bytes, offset, length)
            }
        }
        val reader = JsonReader(stream.reader())
        val writer = JsonWriter(bounded.writer())
        try { copy(reader, writer) } catch (failure: IOException) {
            if (failure !is MalformedJsonException && failure !is EOFException) throw failure
            throw OpenCodeRequestException("OpenCode returned an invalid message history", failure)
        }
        writer.flush()
        return kept.toString(Charsets.UTF_8)
    }

    private fun copy(reader: JsonReader, writer: JsonWriter) {
        // Outside file lists these names can hold tool input, such as the patch that names the changed files.
        val arrays = ArrayDeque<Boolean>()
        var name = ""
        while (true) {
            when (val token = reader.peek()) {
                JsonToken.BEGIN_ARRAY -> { reader.beginArray(); writer.beginArray(); arrays.addLast(name == "files" || name == "diffs") }
                JsonToken.END_ARRAY -> { reader.endArray(); writer.endArray(); arrays.removeLast() }
                JsonToken.BEGIN_OBJECT -> { reader.beginObject(); writer.beginObject() }
                JsonToken.END_OBJECT -> { reader.endObject(); writer.endObject() }
                JsonToken.NAME -> {
                    name = reader.nextName()
                    val value = reader.peek()
                    if (value == JsonToken.BEGIN_ARRAY && name == "attachments" || value == JsonToken.STRING &&
                        (name in attachmentKeys || name in fileBodyKeys && arrays.lastOrNull() == true)) reader.skipValue()
                    else writer.name(name)
                }
                JsonToken.STRING -> writer.value(reader.nextString())
                JsonToken.NUMBER -> writer.jsonValue(reader.nextString())
                JsonToken.BOOLEAN -> writer.value(reader.nextBoolean())
                JsonToken.NULL -> { reader.nextNull(); writer.nullValue() }
                JsonToken.END_DOCUMENT -> return
                else -> error("Unexpected JSON token $token")
            }
        }
    }
}
