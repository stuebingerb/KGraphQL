package de.stuebingerb.kgraphql.schema.structure

import de.stuebingerb.kgraphql.ValidationException
import de.stuebingerb.kgraphql.schema.SchemaException
import de.stuebingerb.kgraphql.schema.directive.Directive
import de.stuebingerb.kgraphql.schema.introspection.TypeKind
import de.stuebingerb.kgraphql.schema.introspection.__Type
import de.stuebingerb.kgraphql.schema.model.ast.DirectiveNode
import de.stuebingerb.kgraphql.schema.model.ast.SelectionNode.FieldNode
import de.stuebingerb.kgraphql.schema.model.ast.ValueNode
import kotlin.reflect.KClass
import kotlin.reflect.full.isSubclassOf

private val namePattern = Regex("[_a-zA-Z][_a-zA-Z0-9]*")

internal fun Field.validateArguments(requestNode: FieldNode, parentTypeName: String?) {
    val selectionArgsByName = requestNode.arguments.orEmpty().groupBy { it.name.value }
    if (args.isEmpty() && selectionArgsByName.isNotEmpty()) {
        throw ValidationException(
            message = "Property '$name' on type '$parentTypeName' has no arguments, found: ${selectionArgsByName.keys}",
            node = requestNode
        )
    }
    selectionArgsByName.entries.firstOrNull { it.value.size > 1 }?.let { entry ->
        throw ValidationException(
            message = "Argument '${entry.key}' must be unique on field '$name'",
            node = requestNode
        )
    }

    val parameterNames = args.mapTo(HashSet()) { it.name }
    val invalidArguments = selectionArgsByName.keys.filter { it !in parameterNames }

    if (invalidArguments.isNotEmpty()) {
        throw ValidationException(
            message = "'$name' does support arguments: $parameterNames, found: ${selectionArgsByName.keys}",
            node = requestNode
        )
    }

    args.forEach { arg ->
        val value = selectionArgsByName[arg.name]?.single()
        if (arg.type.kind == TypeKind.NON_NULL) {
            if (value == null && arg.defaultValue == null && (arg as? InputValue<*>)?.default == null) {
                throw ValidationException(
                    message = "Missing value for non-nullable argument '${arg.name}' on field '$name'",
                    node = requestNode
                )
            } else if (value?.value is ValueNode.NullValueNode) {
                throw ValidationException(
                    message = "Value for non-nullable argument '${arg.name}' on field '$name' must not be null",
                    node = requestNode
                )
            }
        }
        value?.value?.validate(arg.type.unwrapped())
    }
}

private fun ValueNode.validate(type: __Type) {
    // TODO: start from type and validate value against expected type (needs most likely previous variable resolution)
    when (this) {
        is ValueNode.ObjectValueNode -> validateInputObject(type)
        is ValueNode.ListValueNode -> values.forEach { it.validate(type) }
        else -> Unit // TODO: extend validation for other values
    }
}

private fun ValueNode.ObjectValueNode.validateInputObject(type: __Type) {
    // Validate oneOf input object rules:
    //  - must have exactly one field set, and
    //  - the value for that field must be non-null
    // cf. https://spec.graphql.org/September2025/#sec-OneOf-Input-Objects.Input-Coercion
    if (type.isOneOf == true) {
        if (fields.size != 1) {
            throw ValidationException(
                message = "OneOf input object '${type.name}' must have exactly one field set, but ${fields.size} were provided",
                node = this
            )
        } else {
            val singleField = fields.first()
            if (singleField.value is ValueNode.NullValueNode) {
                throw ValidationException(
                    message = "Value for member field '${singleField.name.value}' must be non-null",
                    node = this
                )
            }
        }
    }

    fields.forEach { field ->
        val fieldType = type.inputFields.orEmpty().firstOrNull { it.name == field.name.value }?.type
            ?: throw ValidationException(
                message = "Property '${field.name.value}' on '${type.name}' does not exist",
                node = this
            )
        field.value.validate(fieldType.unwrapped())
    }
}

fun validateName(name: String) {
    if (name.startsWith("__")) {
        throw SchemaException(
            "Illegal name '$name'. Names starting with '__' are reserved for introspection system"
        )
    }
    // https://spec.graphql.org/October2021/#sec-Names
    // "Names in GraphQL are limited to the Latin ASCII subset of SourceCharacter in order to support interoperation with as many other systems as possible."
    if (!name.matches(namePattern)) {
        throw SchemaException("Illegal name '$name'. Names must start with a letter or underscore, and may only contain [_a-zA-Z0-9]")
    }
}

internal fun assertValidObjectType(kClass: KClass<*>) = when {
    kClass.isSubclassOf(Function::class) -> throw SchemaException("Cannot handle function class '${kClass.qualifiedName}' as object type")
    kClass.isSubclassOf(Enum::class) -> throw SchemaException("Cannot handle enum class '${kClass.qualifiedName}' as object type")
    else -> Unit
}

internal fun assertValidInputObjectType(kClass: KClass<*>) = when {
    kClass.isSubclassOf(Function::class) -> throw SchemaException("Cannot handle function class '${kClass.qualifiedName}' as input type")
    kClass.isSubclassOf(Enum::class) -> throw SchemaException("Cannot handle enum class '${kClass.qualifiedName}' as input type")
    // Sealed interfaces are actually allowed, and will result in a oneOf input type
    kClass.java.isInterface && !kClass.isSealed -> throw SchemaException("Interface '${kClass.simpleName}' is not allowed as input type")
    kClass.isAbstract -> throw SchemaException("Abstract class '${kClass.simpleName}' is not allowed as input type")
    else -> Unit
}

internal fun Directive.validateArguments(invocation: DirectiveNode) {
    val invocationArgsByName = invocation.arguments.orEmpty().groupBy { it.name.value }
    invocationArgsByName.entries.firstOrNull { it.value.size > 1 }?.let { entry ->
        throw ValidationException(
            message = "Argument '${entry.key}' must be unique on directive '$name'",
            node = invocation
        )
    }
    val directiveArgNames = args.mapTo(HashSet()) { it.name }
    val invalidArguments = invocationArgsByName.keys.filter { it !in directiveArgNames }
    if (invalidArguments.isNotEmpty()) {
        throw ValidationException(
            message = "Directive '$name' does support arguments: $directiveArgNames, found: ${invocationArgsByName.keys}",
            node = invocation
        )
    }

    args.forEach { arg ->
        val value = invocationArgsByName[arg.name]?.single()
        if (arg.type.kind == TypeKind.NON_NULL) {
            if (value == null && arg.defaultValue == null && (arg as? InputValue<*>)?.default == null) {
                throw ValidationException(
                    message = "Missing value for non-nullable argument '${arg.name}' on directive '$name'",
                    node = invocation
                )
            } else if (value?.value is ValueNode.NullValueNode) {
                throw ValidationException(
                    message = "Value for non-nullable argument '${arg.name}' on directive '$name' must not be null",
                    node = invocation
                )
            }
        }
        value?.value?.validate(arg.type.unwrapped())
    }
}
