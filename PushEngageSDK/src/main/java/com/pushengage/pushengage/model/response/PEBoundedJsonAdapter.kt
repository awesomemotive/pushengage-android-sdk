package com.pushengage.pushengage.model.response

import com.google.gson.JsonParseException
import com.google.gson.TypeAdapter
import com.google.gson.internal.LinkedTreeMap
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter

/**
 * Reads an arbitrary JSON value without recursion and with a nesting limit.
 *
 * Fields typed `Object` would otherwise go through Gson's built-in ObjectTypeAdapter,
 * which in Gson 2.8.5 (what converter-gson 2.9.0 pulls in) recurses once per nesting
 * level. A response nested a few thousand levels deep then throws StackOverflowError on
 * the OkHttp thread; Retrofit and OkHttp rethrow it as fatal, so the host app crashes.
 * Gson does not let a registered factory override its built-in Object adapter, but it
 * does honour a field-level `@JsonAdapter`, which is how this is attached.
 *
 * Output matches Gson's own: objects become [LinkedTreeMap], arrays [ArrayList], numbers
 * [Double]. Deeper nesting than [MAX_DEPTH] fails with [JsonParseException], which Retrofit
 * reports through the normal failure path.
 */
internal class PEBoundedJsonAdapter : TypeAdapter<Any?>() {

    override fun read(reader: JsonReader): Any? {
        val open = ArrayDeque<Any>() // containers still being filled, innermost last
        var name: String? = null
        var root: Any? = null
        do {
            val parent = open.lastOrNull()
            if (parent is LinkedTreeMap<*, *>) {
                if (!reader.hasNext()) { reader.endObject(); open.removeLast(); continue }
                name = reader.nextName()
            } else if (parent is ArrayList<*>) {
                if (!reader.hasNext()) { reader.endArray(); open.removeLast(); continue }
            }
            val value: Any? = when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> { checkDepth(open.size); reader.beginObject(); LinkedTreeMap<String, Any?>() }
                JsonToken.BEGIN_ARRAY -> { checkDepth(open.size); reader.beginArray(); ArrayList<Any?>() }
                JsonToken.STRING -> reader.nextString()
                JsonToken.NUMBER -> reader.nextDouble()
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> { reader.nextNull(); null }
                else -> throw JsonParseException("Unexpected JSON token " + reader.peek())
            }
            @Suppress("UNCHECKED_CAST")
            when (parent) {
                null -> root = value
                is LinkedTreeMap<*, *> -> (parent as LinkedTreeMap<String, Any?>)[name!!] = value
                is ArrayList<*> -> (parent as ArrayList<Any?>).add(value)
            }
            if (value is LinkedTreeMap<*, *> || value is ArrayList<*>) open.addLast(value)
        } while (open.isNotEmpty())
        return root
    }

    override fun write(out: JsonWriter, value: Any?) = writeValue(out, value, 0)

    private fun writeValue(out: JsonWriter, value: Any?, depth: Int) {
        when (value) {
            null -> out.nullValue()
            is String -> out.value(value)
            is Boolean -> out.value(value)
            is Number -> out.value(value)
            is Map<*, *> -> {
                checkDepth(depth)
                out.beginObject()
                for ((k, v) in value) { out.name(k.toString()); writeValue(out, v, depth + 1) }
                out.endObject()
            }
            is Iterable<*> -> {
                checkDepth(depth)
                out.beginArray()
                for (v in value) writeValue(out, v, depth + 1)
                out.endArray()
            }
            else -> out.value(value.toString())
        }
    }

    private fun checkDepth(depth: Int) {
        if (depth >= MAX_DEPTH) throw JsonParseException("JSON nested deeper than $MAX_DEPTH levels")
    }

    companion object {
        /** Far beyond any real PushEngage payload; small enough that no stack can overflow. */
        const val MAX_DEPTH = 64
    }
}
