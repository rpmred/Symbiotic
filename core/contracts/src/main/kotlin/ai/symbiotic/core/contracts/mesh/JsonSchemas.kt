package ai.symbiotic.core.contracts.mesh

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The JSON Schema subset that structured generation supports: type, properties, required,
 * additionalProperties, items, enum, const, minLength, maxLength, minItems, maxItems, minimum and maximum.
 */
object JsonSchemas {
  private val supported = setOf(
    "type", "properties", "required", "additionalProperties", "items", "enum", "const", "minLength",
    "maxLength", "minItems", "maxItems", "minimum", "maximum", "description", "title",
  )

  /** Returns the first keyword outside the subset, so that a caller never relies on an ignored rule. */
  fun unsupportedKeyword(schema: JsonObject): String? {
    schema.keys.firstOrNull { it !in supported }?.let { return it }
    (schema["properties"] as? JsonObject)?.values?.forEach { child ->
      (child as? JsonObject)?.let(::unsupportedKeyword)?.let { return it }
    }
    return (schema["items"] as? JsonObject)?.let(::unsupportedKeyword)
  }

  fun problem(schema: JsonObject, value: JsonElement, path: String = "$"): String? {
    unsupportedKeyword(schema)?.let { return "The schema uses unsupported keyword '$it'" }
    return check(schema, value, path)
  }

  /** Reads the JSON value from model text, allowing a reasoning block or a code fence around it. */
  fun parseModelOutput(text: String): JsonElement? {
    val body = stripReasoning(text).trim()
      .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    if (body.isEmpty() || body.first() !in "{[") return null
    return runCatching { Json.parseToJsonElement(body) }.getOrNull()
  }

  fun stripReasoning(text: String): String {
    val end = text.indexOf("</think>")
    return when {
      end >= 0 -> text.substring(end + "</think>".length).trimStart()
      text.trimStart().startsWith("<think>") -> ""
      else -> text
    }
  }

  private fun check(schema: JsonObject, value: JsonElement, path: String): String? {
    val type = (schema["type"] as? JsonPrimitive)?.contentOrNull
    if (type != null && !matches(type, value)) return "$path is not of type $type"
    (schema["enum"] as? JsonArray)?.let { if (value !in it) return "$path is not an allowed value" }
    schema["const"]?.let { if (value != it) return "$path is not the required value" }
    return when (value) {
      is JsonObject -> checkObject(schema, value, path)
      is JsonArray -> checkArray(schema, value, path)
      is JsonPrimitive -> checkPrimitive(schema, value, path)
    }
  }

  private fun checkObject(schema: JsonObject, value: JsonObject, path: String): String? {
    val properties = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
    (schema["required"] as? JsonArray)?.forEach { name ->
      val key = (name as JsonPrimitive).content
      if (key !in value) return "$path.$key is missing"
    }
    val open = (schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull != false
    for ((key, child) in value) {
      val childSchema = properties[key] as? JsonObject
      if (childSchema == null) {
        if (!open) return "$path.$key is not allowed"
      } else {
        check(childSchema, child, "$path.$key")?.let { return it }
      }
    }
    return null
  }

  private fun checkArray(schema: JsonObject, value: JsonArray, path: String): String? {
    schema.int("minItems")?.let { if (value.size < it) return "$path has fewer than $it items" }
    schema.int("maxItems")?.let { if (value.size > it) return "$path has more than $it items" }
    val items = schema["items"] as? JsonObject ?: return null
    value.forEachIndexed { i, child -> check(items, child, "$path[$i]")?.let { return it } }
    return null
  }

  private fun checkPrimitive(schema: JsonObject, value: JsonPrimitive, path: String): String? {
    if (value.isString) {
      val length = value.content.codePointCount(0, value.content.length)
      schema.int("minLength")?.let { if (length < it) return "$path is shorter than $it" }
      schema.int("maxLength")?.let { if (length > it) return "$path is longer than $it" }
    } else {
      val number = value.doubleOrNull ?: return null
      schema.double("minimum")?.let { if (number < it) return "$path is below $it" }
      schema.double("maximum")?.let { if (number > it) return "$path is above $it" }
    }
    return null
  }

  private fun matches(type: String, value: JsonElement): Boolean = when (type) {
    "object" -> value is JsonObject
    "array" -> value is JsonArray
    "string" -> value is JsonPrimitive && value.isString
    "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
    "null" -> value is JsonNull
    "integer" -> value is JsonPrimitive && !value.isString && value.longOrNull != null
    "number" -> value is JsonPrimitive && !value.isString && value.doubleOrNull != null
    else -> false
  }

  private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

  private fun JsonObject.double(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull
}
