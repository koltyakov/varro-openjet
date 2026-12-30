package varro.server

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import com.google.gson.stream.MalformedJsonException
import varro.protocol.str
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Copies a message history without attachments and file bodies, so they are never held in memory. */
internal object HistoryProjection {
    private val attachmentKeys = setOf("uri", "url", "data")
    private val fileBodyKeys = setOf("patch", "before", "after")

    private val elements = Gson().getAdapter(JsonElement::class.java)

    /** V1 `parts` and V2 `content` hold the tools of a message. */
    private val toolArrays = setOf("parts", "content")
    private val toolFields = setOf("type", "tool", "name", "status", "start", "end", "created", "ran", "completed")
    private val bodies = setOf("text", "output")
    /** No ID, model or error type is longer. Page cursors are kept whole. */
    private const val USAGE_TEXT_LIMIT = 1024

    /** With [usageOnly], text and tool bodies are dropped too, and only the times of tools that ran beside a question stay. */
    fun read(stream: InputStream, maxBytes: Long, usageOnly: Boolean = false): String {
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
        try { copy(reader, writer, usageOnly) } catch (failure: IOException) {
            if (failure !is MalformedJsonException && failure !is EOFException) throw failure
            throw OpenCodeRequestException("OpenCode returned an invalid message history", failure)
        }
        writer.flush()
        return kept.toString(Charsets.UTF_8)
    }

    private fun copy(reader: JsonReader, writer: JsonWriter, usageOnly: Boolean) {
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
                    if (usageOnly && value == JsonToken.BEGIN_ARRAY && name in toolArrays) {
                        writer.name(name).beginArray()
                        questionTools(reader).forEach { elements.write(writer, it) }
                        writer.endArray()
                    } else if (usageOnly && (value == JsonToken.BEGIN_ARRAY && (name == "files" || name == "diffs") ||
                            value == JsonToken.STRING && name in bodies)) reader.skipValue()
                    else if (value == JsonToken.BEGIN_ARRAY && name == "attachments" || value == JsonToken.STRING &&
                        (name in attachmentKeys || name in fileBodyKeys && arrays.lastOrNull() == true)) reader.skipValue()
                    else writer.name(name)
                }
                JsonToken.STRING -> reader.nextString().let { writer.value(if (usageOnly && name != "next") it.take(USAGE_TEXT_LIMIT) else it) }
                JsonToken.NUMBER -> writer.jsonValue(reader.nextString())
                JsonToken.BOOLEAN -> writer.value(reader.nextBoolean())
                JsonToken.NULL -> { reader.nextNull(); writer.nullValue() }
                JsonToken.END_DOCUMENT -> return
                else -> error("Unexpected JSON token $token")
            }
        }
    }

    /** The tools of a message that asked a question. Other tools only matter for the time they share with one. */
    private fun questionTools(reader: JsonReader): List<JsonObject> {
        val tools = mutableListOf<JsonObject>()
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() == JsonToken.BEGIN_OBJECT) toolTimes(reader).takeIf { it.str("type") == "tool" }?.let(tools::add)
            else reader.skipValue()
        }
        reader.endArray()
        return if (tools.any { (it.str("tool") ?: it.str("name")) == "question" }) tools else emptyList()
    }

    private fun toolTimes(reader: JsonReader): JsonObject = JsonObject().also { kept ->
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            val value = reader.peek()
            if (value == JsonToken.BEGIN_OBJECT && (name == "state" || name == "time")) kept.add(name, toolTimes(reader))
            else if ((value == JsonToken.STRING || value == JsonToken.NUMBER) && name in toolFields) kept.add(name, JsonParser.parseReader(reader))
            else reader.skipValue()
        }
        reader.endObject()
    }
}
