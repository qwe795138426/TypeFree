package com.typefree.ime.network

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader

/** Only fixed codes leave this parser on failure. Never substitute a private reasoning field. */
internal class FinalFailure(val finish: Finish, val problem: Problem) : IOException() {
    enum class Finish { NONE, STOP, LENGTH, OTHER }
    enum class Problem { MISSING, BLANK, INCOMPLETE, MALFORMED }
}

// Check decoded names before a JSON tree could overwrite them. Names in separate
// objects are independent, including provider extensions with their own "content".
private inline fun JsonReader.fields(consume: (String) -> Unit) {
    val seen = HashSet<String>()
    beginObject()
    while (hasNext()) {
        val name = nextName()
        require(seen.add(name))
        consume(name)
    }
    endObject()
}

// Gson 2.11 skipValue skips the strict unescaped-control check inside quoted strings.
// Consume extension tokens without retaining their values or interpreting their keys.
private fun JsonReader.discardExtension() {
    var depth = 0
    do {
        when (peek()) {
            JsonToken.BEGIN_OBJECT -> { beginObject(); depth++ }
            JsonToken.BEGIN_ARRAY -> { beginArray(); depth++ }
            JsonToken.END_OBJECT -> { endObject(); depth-- }
            JsonToken.END_ARRAY -> { endArray(); depth-- }
            JsonToken.NAME -> nextName()
            JsonToken.STRING -> nextString()
            JsonToken.NUMBER, JsonToken.BOOLEAN, JsonToken.NULL -> skipValue()
            else -> error("missing value")
        }
    } while (depth > 0)
}

// Independent of best-effort usage statistics: a bad cache/detail field must
// never erase or coerce the provider's top-level completion count.
internal sealed interface ReportedCompletion {
    data object NoUsage : ReportedCompletion
    data object NoCount : ReportedCompletion
    data object Invalid : ReportedCompletion
    data class Count(val tokens: java.math.BigInteger) : ReportedCompletion
}

private fun JsonReader.completionReport(): ReportedCompletion {
    if (peek() != JsonToken.BEGIN_OBJECT) {
        discardExtension()
        return ReportedCompletion.Invalid
    }
    var count: ReportedCompletion = ReportedCompletion.NoCount
    fields { name ->
        when {
            name == "completion_tokens" -> {
                // Never use nextLong/asLong: they can accept strings or lose precision.
                if (peek() != JsonToken.NUMBER) {
                    discardExtension()
                    count = ReportedCompletion.Invalid
                } else {
                    val digits = nextString()
                    count = if (digits.all { it in '0'..'9' }) ReportedCompletion.Count(digits.toBigInteger())
                        else ReportedCompletion.Invalid
                }
            }
            name == "completion_tokens_details" && peek() == JsonToken.BEGIN_OBJECT -> fields { discardExtension() }
            else -> discardExtension()
        }
    }
    return count
}

internal class PublicFinal(val text: String, val reportedModel: String?, val completion: ReportedCompletion)

private fun JsonReader.stringValue(): String {
    require(peek() == JsonToken.STRING)
    return nextString()
}

private fun JsonReader.publicContent(): String? {
    var content: String? = null
    fields { key ->
        when (key) {
            "content" -> if (peek() == JsonToken.NULL) nextNull() else content = stringValue()
            "tool_calls", "function_call", "refusal" -> nextNull()
            else -> discardExtension()
        }
    }
    return content
}

internal fun strictPublicFinal(body: String): PublicFinal {
    var finish = FinalFailure.Finish.NONE
    try {
        var reason: String? = null
        var content: String? = null
        var reported: String? = null
        var completion: ReportedCompletion = ReportedCompletion.NoUsage
        JsonReader(StringReader(body)).use { reader ->
            reader.strictness = Strictness.STRICT
            reader.fields { key ->
                when (key) {
                    "choices" -> {
                        reader.beginArray()
                        reader.fields { field ->
                            when (field) {
                                "finish_reason" -> reason = reader.stringValue()
                                "message" -> content = reader.publicContent()
                                "delta" -> reader.nextNull()
                                else -> reader.discardExtension()
                            }
                        }
                        reader.endArray() // exactly one choice, not the first of several
                    }
                    "model" -> if (reader.peek() == JsonToken.NULL) reader.nextNull() else
                        reported = reader.stringValue().also { require(it.isNotBlank()) }
                    "usage" -> completion = reader.completionReport()
                    "error" -> reader.nextNull()
                    else -> reader.discardExtension()
                }
            }
            require(reader.peek() == JsonToken.END_DOCUMENT)
        }
        // A conflicting or malformed envelope must not report the last observed finish.
        finish = when (reason) {
            "stop" -> FinalFailure.Finish.STOP
            "length" -> FinalFailure.Finish.LENGTH
            null -> FinalFailure.Finish.NONE
            else -> FinalFailure.Finish.OTHER
        }
        if (finish != FinalFailure.Finish.STOP) throw FinalFailure(finish, FinalFailure.Problem.INCOMPLETE)
        val final = content ?: throw FinalFailure(finish, FinalFailure.Problem.MISSING)
        if (final.isBlank()) throw FinalFailure(finish, FinalFailure.Problem.BLANK)
        return PublicFinal(final, reported, completion)
    } catch (e: FinalFailure) { throw e }
    catch (_: Exception) { throw FinalFailure(finish, FinalFailure.Problem.MALFORMED) }
}
