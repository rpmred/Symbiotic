package ai.symbiotic.runtime.llamacpp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Turns the supported JSON Schema subset into a GBNF grammar, so the model can only write JSON of the
 * right shape. Numeric ranges cannot be expressed and are left to the host's validation.
 */
internal object JsonGrammar {
  fun of(schema: JsonObject): String {
    val rules = StringBuilder()
    var count = 0

    fun rule(body: String): String {
      val name = "r${count++}"
      rules.append(name).append(" ::= ").append(body).append('\n')
      return name
    }

    fun visit(node: JsonObject): String {
      node["const"]?.let { return literal(it) }
      (node["enum"] as? JsonArray)?.let { values -> return rule(values.joinToString(" | ") { literal(it) }) }
      return when ((node["type"] as? JsonPrimitive)?.contentOrNull) {
        "object" -> rule(objectBody(node, ::visit))
        "array" -> {
          val item = (node["items"] as? JsonObject)?.let(::visit) ?: "value"
          rule(arrayBody(item, node.int("minItems") ?: 0, node.int("maxItems")))
        }
        "string" -> stringRule(node.int("minLength") ?: 0, node.int("maxLength"))
        "integer" -> "integer"
        "number" -> "number"
        "boolean" -> "boolean"
        "null" -> "\"null\""
        else -> "value"
      }
    }

    val root = visit(schema)
    return "root ::= $root\n$rules$PRIMITIVES"
  }

  private fun objectBody(node: JsonObject, visit: (JsonObject) -> String): String {
    val properties = node["properties"] as? JsonObject ?: return if (node["additionalProperties"] == JsonPrimitive(false)) "\"{}\"" else "object"
    val required = (node["required"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }.toSet()
    fun pair(name: String): String {
      val value = visit(properties[name] as? JsonObject ?: JsonObject(emptyMap()))
      return "${literal(JsonPrimitive(name))} \":\" sp $value"
    }
    val first = properties.keys.filter { it in required }.map(::pair)
    val optional = properties.keys.filter { it !in required }.map(::pair)
    val tail = optional.joinToString("") { " (\",\" sp $it)?" }
    if (first.isNotEmpty()) return "\"{\" ${first.joinToString(" \",\" sp ")}$tail \"}\""
    // Without a required property, any optional one may come first and only the later ones may follow.
    val starts = optional.indices.joinToString(" | ") { i ->
      optional[i] + optional.drop(i + 1).joinToString("") { " (\",\" sp $it)?" }
    }
    return if (starts.isEmpty()) "\"{}\"" else "\"{\" ($starts)? \"}\""
  }

  private fun arrayBody(item: String, min: Int, max: Int?): String {
    if (max == 0) return "\"[]\""
    val more = "(\",\" sp $item)" + repeat(maxOf(min - 1, 0), max?.minus(1))
    return if (min == 0) "\"[\" ($item $more)? \"]\"" else "\"[\" $item $more \"]\""
  }

  private fun stringRule(min: Int, max: Int?): String =
    if (min == 0 && max == null) "string" else "\"\\\"\" char${repeat(min, max)} \"\\\"\""

  /** llama.cpp rejects very large counts, so those are left to validation. */
  private fun repeat(min: Int, max: Int?): String {
    val low = min.coerceAtMost(MAX_REPEAT)
    return if (max == null || max > MAX_REPEAT) "{$low,}" else "{$low,$max}"
  }

  private fun literal(value: JsonElement): String =
    "\"" + value.toString().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

  private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

  private const val MAX_REPEAT = 500

  private val PRIMITIVES = """
    sp ::= " "?
    char ::= [^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4})
    string ::= "\"" char* "\""
    integer ::= "-"? ("0" | [1-9] [0-9]{0,15})
    number ::= integer ("." [0-9]{1,15})? ([eE] [-+]? [0-9]{1,2})?
    boolean ::= "true" | "false"
    object ::= "{" (string ":" sp value ("," sp string ":" sp value)*)? "}"
    array ::= "[" (value ("," sp value)*)? "]"
    value ::= object | array | string | number | boolean | "null"
  """.trimIndent() + "\n"
}
