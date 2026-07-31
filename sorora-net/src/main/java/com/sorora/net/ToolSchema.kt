package com.sorora.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Builds the JSON Schema string carried by [com.sorora.core.ToolSpec.paramsJsonSchema].
 *
 * Schemas are assembled through kotlinx.serialization rather than string templating so
 * that descriptions containing quotes or newlines cannot produce malformed schemas.
 */
internal fun jsonSchema(block: SchemaBuilder.() -> Unit): String =
    SchemaBuilder().apply(block).build()

internal class SchemaBuilder {

    private val properties = LinkedHashMap<String, JsonObject>()
    private val required = mutableListOf<String>()

    fun string(
        name: String,
        description: String,
        required: Boolean = false,
        enum: List<String>? = null,
        default: String? = null,
    ) = prop(name, "string", description, required) {
        if (enum != null) put("enum", JsonArray(enum.map { JsonPrimitive(it) }))
        if (default != null) put("default", default)
    }

    fun integer(
        name: String,
        description: String,
        required: Boolean = false,
        min: Int? = null,
        max: Int? = null,
        default: Int? = null,
    ) = prop(name, "integer", description, required) {
        if (min != null) put("minimum", min)
        if (max != null) put("maximum", max)
        if (default != null) put("default", default)
    }

    fun boolean(name: String, description: String, required: Boolean = false, default: Boolean? = null) =
        prop(name, "boolean", description, required) {
            if (default != null) put("default", default)
        }

    fun stringArray(name: String, description: String, required: Boolean = false) =
        prop(name, "array", description, required) {
            put("items", buildJsonObject { put("type", "string") })
        }

    /** An arbitrary nested object — used where the platform payload is passed through verbatim. */
    fun obj(name: String, description: String, required: Boolean = false) =
        prop(name, "object", description, required) {}

    /** An arbitrary array of objects, e.g. Discord application command option trees. */
    fun objArray(name: String, description: String, required: Boolean = false) =
        prop(name, "array", description, required) {
            put("items", buildJsonObject { put("type", "object") })
        }

    private fun prop(
        name: String,
        type: String,
        description: String,
        isRequired: Boolean,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ) {
        properties[name] = buildJsonObject {
            put("type", type)
            put("description", description)
            extra()
        }
        if (isRequired) required += name
    }

    fun build(): String = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(properties))
        put("required", JsonArray(required.map { JsonPrimitive(it) }))
        put("additionalProperties", false)
    }.toString()
}
