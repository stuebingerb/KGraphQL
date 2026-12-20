package de.stuebingerb.kgraphql.helpers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.DoubleNode
import com.fasterxml.jackson.databind.node.FloatNode
import com.fasterxml.jackson.databind.node.IntNode
import com.fasterxml.jackson.databind.node.LongNode
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.ShortNode
import com.fasterxml.jackson.databind.node.TextNode
import de.stuebingerb.kgraphql.ExecutionError
import de.stuebingerb.kgraphql.ValidationException
import de.stuebingerb.kgraphql.schema.execution.Execution
import de.stuebingerb.kgraphql.schema.introspection.TypeKind
import de.stuebingerb.kgraphql.schema.introspection.__Type
import de.stuebingerb.kgraphql.schema.model.ast.NameNode
import de.stuebingerb.kgraphql.schema.model.ast.ValueNode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * This returns a list of all scalar fields requested on this type.
 */
fun Execution.getFields(): List<String> = when (this) {
    is Execution.Fragment -> elements.flatMap(Execution::getFields)
    is Execution.Node -> {
        if (selectionNode.selectionSet == null) {
            listOf(key)
        } else {
            children
                .filterNot { it is Execution.Node && it.selectionNode.selectionSet != null }
                .flatMap(Execution::getFields)
        }
    }
}.distinct()

/**
 * Collection : Convert to JsonElement
 */
private fun Collection<*>.toJsonElement(): JsonElement {
    val list: MutableList<JsonElement> = mutableListOf()
    forEach {
        val value = it ?: return@forEach
        when (value) {
            is Number -> list.add(JsonPrimitive(value))
            is Boolean -> list.add(JsonPrimitive(value))
            is String -> list.add(JsonPrimitive(value))
            is Map<*, *> -> list.add(value.toJsonElement())
            is Collection<*> -> list.add(value.toJsonElement())
            is Array<*> -> list.add(value.toList().toJsonElement())
            else -> list.add(JsonPrimitive(value.toString())) // other type
        }
    }
    return JsonArray(list)
}

/**
 * Map : Convert to JsonElement
 */
fun Map<*, *>.toJsonElement(): JsonElement {
    val map: MutableMap<String, JsonElement> = mutableMapOf()
    forEach {
        val key = it.key as? String ?: return@forEach
        val value = it.value ?: return@forEach
        when (value) {
            is Number -> map[key] = JsonPrimitive(value)
            is Boolean -> map[key] = JsonPrimitive(value)
            is String -> map[key] = JsonPrimitive(value)
            is Map<*, *> -> map[key] = value.toJsonElement()
            is Collection<*> -> map[key] = value.toJsonElement()
            is Array<*> -> map[key] = value.toList().toJsonElement()
            else -> map[key] = JsonPrimitive(value.toString())  // other type
        }
    }
    return JsonObject(map)
}

/**
 * Converts this [JsonNode] to a [ValueNode], applying special treatment for doubles and floats, as specified by
 * https://spec.graphql.org/October2021/#sec-Scalars.Input-Coercion:
 *
 * "GraphQL has different constant literals to represent integer and floating-point input values, and coercion rules
 * may apply differently depending on which type of input value is encountered. GraphQL may be parameterized by
 * variables, the values of which are often serialized when sent over a transport like HTTP. Since some common
 * serializations (ex. JSON) do not discriminate between integer and floating-point values, they are interpreted as an
 * integer input value if they have an empty fractional part (ex. 1.0) and otherwise as floating-point input value."
 */
fun JsonNode?.toValueNode(expectedType: __Type): ValueNode = when (this) {
    is BooleanNode -> ValueNode.BooleanValueNode(booleanValue(), null)
    is IntNode, is LongNode, is ShortNode -> ValueNode.NumberValueNode(longValue(), null)
    // Whole numbers are treated as Long but only if they are within the Long range, otherwise we keep them as Double
    is DoubleNode, is FloatNode -> if (doubleValue().isWholeNumber() && doubleValue() in Long.MIN_VALUE.toDouble()..<Long.MAX_VALUE.toDouble()) {
        ValueNode.NumberValueNode(longValue(), null)
    } else {
        ValueNode.DoubleValueNode(doubleValue(), null)
    }

    is TextNode -> if (expectedType.unwrapped().kind == TypeKind.ENUM) {
        ValueNode.EnumValueNode(textValue(), null)
    } else {
        // TODO: what about multiline strings?
        ValueNode.StringValueNode(textValue(), false, null)
    }

    is ArrayNode -> ValueNode.ListValueNode(map { it.toValueNode(expectedType) }, null)
    is ObjectNode -> ValueNode.ObjectValueNode(
        properties().filterNot { it.key.startsWith("__") }.map { prop ->
            val inputFields = checkNotNull(expectedType.unwrapped().inputFields) {
                "Expected INPUT_OBJECT for ${expectedType.unwrapped().name} but got ${expectedType.kind}"
            }
            val expectedPropType = inputFields.firstOrNull { it.name == prop.key }?.type
                ?: throw ValidationException(
                    "Property '${prop.key}' on '${expectedType.unwrapped().name}' does not exist"
                )
            ValueNode.ObjectValueNode.ObjectFieldNode(
                null,
                NameNode(prop.key, null),
                prop.value.toValueNode(expectedPropType)
            )
        },
        null
    )

    is NullNode, null -> ValueNode.NullValueNode(null)
    else -> error("Unexpected value: $this")
}

internal fun Double.isWholeNumber() = this % 1.0 == 0.0

internal fun List<ExecutionError>.toJsonNode(objectMapper: ObjectMapper): ArrayNode =
    objectMapper.createArrayNode().apply {
        addAll(
            this@toJsonNode.map { error ->
                objectMapper.createObjectNode().apply {
                    put("message", error.message)
                    error.locations?.let {
                        set<JsonNode>("locations", objectMapper.valueToTree(it))
                    }
                    set<JsonNode>("path", objectMapper.valueToTree(error.path))
                    error.extensions?.let {
                        set<JsonNode>("extensions", objectMapper.valueToTree(it))
                    }
                }
            }
        )
    }

internal fun Any.asCollection() = when (this) {
    is Array<*> -> toList()
    is ArrayNode -> toList()
    is IntArray -> toList()
    is ShortArray -> toList()
    is LongArray -> toList()
    is FloatArray -> toList()
    is DoubleArray -> toList()
    is CharArray -> toList()
    is BooleanArray -> toList()
    else -> this as Collection<*>
}
