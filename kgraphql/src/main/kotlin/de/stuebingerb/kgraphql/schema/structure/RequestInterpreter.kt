package de.stuebingerb.kgraphql.schema.structure

import de.stuebingerb.kgraphql.ValidationException
import de.stuebingerb.kgraphql.schema.directive.Directive
import de.stuebingerb.kgraphql.schema.execution.Execution
import de.stuebingerb.kgraphql.schema.execution.ExecutionMode
import de.stuebingerb.kgraphql.schema.execution.ExecutionPlan
import de.stuebingerb.kgraphql.schema.execution.TypeCondition
import de.stuebingerb.kgraphql.schema.introspection.TypeKind
import de.stuebingerb.kgraphql.schema.model.ast.ASTNode
import de.stuebingerb.kgraphql.schema.model.ast.ArgumentNodes
import de.stuebingerb.kgraphql.schema.model.ast.DefinitionNode.ExecutableDefinitionNode
import de.stuebingerb.kgraphql.schema.model.ast.DefinitionNode.ExecutableDefinitionNode.FragmentDefinitionNode
import de.stuebingerb.kgraphql.schema.model.ast.DefinitionNode.ExecutableDefinitionNode.OperationDefinitionNode
import de.stuebingerb.kgraphql.schema.model.ast.DirectiveNode
import de.stuebingerb.kgraphql.schema.model.ast.DocumentNode
import de.stuebingerb.kgraphql.schema.model.ast.OperationTypeNode
import de.stuebingerb.kgraphql.schema.model.ast.SelectionNode
import de.stuebingerb.kgraphql.schema.model.ast.SelectionNode.FieldNode
import de.stuebingerb.kgraphql.schema.model.ast.SelectionNode.FragmentNode
import de.stuebingerb.kgraphql.schema.model.ast.SelectionNode.FragmentNode.FragmentSpreadNode
import de.stuebingerb.kgraphql.schema.model.ast.SelectionNode.FragmentNode.InlineFragmentNode
import de.stuebingerb.kgraphql.schema.model.ast.SelectionSetNode
import de.stuebingerb.kgraphql.schema.model.ast.ValueNode
import de.stuebingerb.kgraphql.schema.model.ast.VariableDefinitionNode
import de.stuebingerb.kgraphql.schema.model.ast.toArguments
import java.util.Stack

internal class RequestInterpreter(private val schemaModel: SchemaModel) {
    private inner class InterpreterContext(
        // Fragments defined for the request document
        val fragments: Map<String, Pair<Type, SelectionSetNode>>,
        // Variables declared for the current operation
        val declaredVariables: List<VariableDefinitionNode>?,
        val directivesByName: Map<String, Directive> = schemaModel.directives.associateBy { it.name }
    ) {
        // Keep track of visited fragments to prevent circular references
        private val fragmentsStack = Stack<String>()

        // Cached resolved elements per fragment name; its keys are also the fragment names used in this context
        private val fragmentElements = mutableMapOf<String, List<Execution>>()

        fun get(node: FragmentSpreadNode): Execution.Fragment? {
            val fragmentName = node.name.value
            if (fragmentsStack.contains(fragmentName)) {
                throw ValidationException("Fragment spread circular references are not allowed", node)
            }

            val (conditionType, selectionSet) = fragments[fragmentName] ?: return null
            fragmentsStack.push(fragmentName)
            val elements = fragmentElements[fragmentName] ?: run {
                conditionType.handleSelectionSet(selectionSet.selections, this)
                    .also { fragmentElements[fragmentName] = it }
            }
            fragmentsStack.pop()

            return Execution.Fragment(node, TypeCondition(conditionType), elements, node.directives?.lookup(this), null)
        }

        fun findDirective(invocation: DirectiveNode): Directive {
            val directive = directivesByName[invocation.name.value.removePrefix("@")]
                ?: throw ValidationException("Directive '${invocation.name.value}' does not exist", invocation)
            directive.validateArguments(invocation)
            return directive
        }

        fun usedFragments(): Set<String> = fragmentElements.keys
    }

    fun createExecutionPlans(document: DocumentNode): Map<OperationDefinitionNode, ExecutionPlan> {
        // Spec 5.1.1 Executable Definitions
        document.definitions.firstOrNull { it !is ExecutableDefinitionNode }?.let {
            throw ValidationException("Document must only contain executable definitions", it)
        }
        val executables = document.definitions.filterIsInstance<ExecutableDefinitionNode>()
        val operations = executables.filterIsInstance<OperationDefinitionNode>()

        // Spec 5.2.2.1 Operation Name Uniqueness
        val operationsByName = operations.groupBy { it.name?.value }
        operationsByName.entries.firstOrNull { (name, operations) -> name != null && operations.size > 1 }
            ?.let { (name, operations) ->
                throw ValidationException("Operation '$name' is not unique in document", operations.first())
            }
        // Spec 5.2.3.1 Lone Anonymous Operation
        if (operationsByName.containsKey(null) && operations.size > 1) {
            throw ValidationException(
                "Anonymous operation must be the only defined operation",
                operationsByName.getValue(null).first()
            )
        }

        val fragmentDefinitionNodes = executables.filterIsInstance<FragmentDefinitionNode>()
        val fragmentDefinitions = fragmentDefinitionNodes.associate { fragmentDef ->
            val type = schemaModel.allTypesByName[fragmentDef.typeCondition.name.value].validateForFragment(fragmentDef)
            val name = fragmentDef.name.value

            if (fragmentDefinitionNodes.count { it.name.value == name } > 1) {
                throw ValidationException("There can be only one fragment named '$name'", fragmentDef)
            }

            name to (type to fragmentDef.selectionSet)
        }

        val usedFragments: MutableSet<String> = mutableSetOf()
        return operations.associateWith { operation ->
            // Spec 5.2.1.1 Operation Type Existence
            val (root, executionMode) = when (operation.operation) {
                OperationTypeNode.QUERY -> schemaModel.queryType to ExecutionMode.Normal
                OperationTypeNode.MUTATION -> (schemaModel.mutationType
                    ?: throw ValidationException("Mutations are not supported on this schema")) to ExecutionMode.Serial

                OperationTypeNode.SUBSCRIPTION -> (schemaModel.subscriptionType
                    ?: throw ValidationException("Subscriptions are not supported on this schema")) to ExecutionMode.Normal
            }
            val ctx = InterpreterContext(fragmentDefinitions, operation.variableDefinitions)
            ExecutionPlan(
                executionMode = executionMode,
                operations = root.handleSelectionSet(operation.selectionSet.selections, ctx),
                root = root,
                declaredVariables = operation.variableDefinitions
            ).also { usedFragments.addAll(ctx.usedFragments()) }
        }.also {
            val unusedFragments = fragmentDefinitions.keys.filter { it !in usedFragments }
            if (unusedFragments.isNotEmpty()) {
                throw ValidationException("Found unused fragments: $unusedFragments")
            }
        }
    }

    private fun handleReturnType(ctx: InterpreterContext, type: Type, requestNode: FieldNode): List<Execution> =
        when (type.unwrapped().kind) {
            TypeKind.ENUM, TypeKind.SCALAR -> {
                if (requestNode.selectionSet != null) {
                    throw ValidationException(
                        "Selection set is not allowed on property '${requestNode.name.value}' of kind '${type.unwrapped().kind}'",
                        requestNode
                    )
                }
                emptyList()
            }

            TypeKind.OBJECT, TypeKind.INTERFACE, TypeKind.UNION -> {
                if (requestNode.selectionSet == null) {
                    throw ValidationException(
                        "Missing selection set on property '${requestNode.name.value}' of type '${type.unwrapped().name}'",
                        requestNode
                    )
                }
                type.unwrapped().handleSelectionSet(requestNode.selectionSet!!.selections, ctx)
            }

            else -> emptyList()
        }

    private fun findFragmentType(
        fragment: FragmentNode,
        ctx: InterpreterContext,
        enclosingType: Type?
    ): Execution.Fragment = when (fragment) {
        is FragmentSpreadNode -> {
            ctx.get(fragment)?.also { it.condition.onType.validateForFragment(it.selectionNode, enclosingType) }
                ?: throw ValidationException(
                    message = "Fragment '${fragment.name.value}' not found",
                    node = fragment
                )
        }

        is InlineFragmentNode -> {
            val type = if (fragment.typeCondition != null) {
                schemaModel.allTypesByName[fragment.typeCondition.name.value]
            } else {
                enclosingType
            }.validateForFragment(fragment, enclosingType)
            Execution.Fragment(
                selectionNode = fragment,
                condition = TypeCondition(type),
                directives = fragment.directives?.lookup(ctx),
                elements = type.handleSelectionSet(fragment.selectionSet.selections, ctx),
                parent = null
            )
        }
    }

    private fun Type.handleSelectionSet(nodes: List<SelectionNode>, ctx: InterpreterContext): List<Execution> =
        nodes.map { handleSelectionFieldOrFragment(it, ctx) }.validateSelectionSet(this)

    private fun Type.handleSelectionFieldOrFragment(node: SelectionNode, ctx: InterpreterContext): Execution =
        when (node) {
            is FragmentNode -> findFragmentType(node, ctx, this)
            is FieldNode if (node.name.value == "__typename" || kind != TypeKind.UNION) -> handleSelection(node, ctx)
            is FieldNode -> throw ValidationException(
                "Field '${node.name.value}' cannot be selected on union type '$name'",
                node
            )
        }

    private fun Type.handleSelection(node: FieldNode, ctx: InterpreterContext): Execution.Node {
        return when (val field = this[node.name.value]) {
            null -> throw ValidationException(
                "Property '${node.name.value}' on '$name' does not exist",
                node
            )

            is Field.RemoteOperation<*, *> -> handleRemoteOperation(field, node, ctx)

            else -> {
                field.validateArguments(node, name)

                Execution.Node(
                    selectionNode = node,
                    field = field,
                    children = handleReturnType(ctx, field.returnType, node),
                    arguments = node.arguments?.toArguments(),
                    directives = node.directives?.lookup(ctx),
                    // TODO: can we remove variables from Execution.Node? variables are only used with Execution.Remote
                    variables = null,
                    arrayIndex = null,
                    parent = null
                )
            }
        }
    }

    private fun Type.handleRemoteOperation(
        field: Field.RemoteOperation<*, *>,
        node: FieldNode,
        ctx: InterpreterContext
    ): Execution.Remote {
        // If we don't have an entry in remoteTypesBySchema we are querying a local type (can happen with stitched fields)
        // TODO: should be more obvious and maybe we need a "typesBySchema", not only for remotes
        val typesFromSameSchema =
            (schemaModel.remoteTypesBySchema[field.remoteUrl]
                ?: schemaModel.allTypes).mapNotNullTo(HashSet()) { it.name }

        // Returns the type of field [fieldName] on [this] type, or the type itself
        fun Type.fieldType(fieldName: String): Type = unwrapped()[fieldName]?.returnType ?: this

        // Returns the type of [this] inline fragment's type condition
        fun InlineFragmentNode.conditionTypeOrNull(): Type? = schemaModel.allTypesByName[typeCondition?.name?.value]

        // Filters [this] list of selection nodes for fields that belong to the given [type] itself, i.e. are not
        // stitched from a different schema.
        fun List<SelectionNode>.filterForType(type: Type): List<SelectionNode> {
            // The non-stitched (schema-local) field names of this [type]
            val nonStitchedFieldNames: Set<String> =
                type.unwrapped().fields?.filterNot { it is Field.RemoteOperation<*, *> }
                    ?.mapTo(mutableSetOf()) { it.name }
                    .orEmpty() + "__typename"
            return mapNotNull { node ->
                when (node) {
                    is FieldNode if (node.name.value in nonStitchedFieldNames) -> FieldNode(
                        parent = node.parent,
                        alias = node.alias,
                        name = node.name,
                        arguments = node.arguments,
                        directives = node.directives
                    ).finalize(
                        node.selectionSet?.let { selectionSetNode ->
                            SelectionSetNode(
                                selectionSetNode.loc,
                                selectionSetNode.selections.filterForType(type.fieldType(node.name.value))
                            )
                        },
                        node.loc
                    )

                    is InlineFragmentNode -> InlineFragmentNode(
                        parent = node.parent,
                        directives = node.directives,
                        typeCondition = node.typeCondition
                    ).finalize(
                        SelectionSetNode(
                            node.selectionSet.loc,
                            node.selectionSet.selections.filterForType(node.conditionTypeOrNull() ?: type)
                        ),
                        node.loc
                    ).takeIf { it.selectionSet.selections.isNotEmpty() }

                    is FragmentSpreadNode -> {
                        val fragment = findFragmentType(node, ctx, null)
                        val currentType = fragment.condition.onType
                        node.takeIf { currentType.name in typesFromSameSchema }
                    }

                    else -> null
                }
            }
        }

        // Find reachable named fragments used on this [SelectionNode] based on types from the same schema in
        // order to include them in remote queries
        fun SelectionNode.reachableNamedFragments(type: Type): List<Execution.Fragment> = when (this) {
            is FieldNode -> {
                val currentType = type.fieldType(name.value)
                selectionSet?.selections?.filterForType(currentType)
                    ?.flatMap { it.reachableNamedFragments(currentType) }.orEmpty()
            }

            is InlineFragmentNode -> {
                val currentType = conditionTypeOrNull() ?: type
                if (currentType.name in typesFromSameSchema) {
                    selectionSet.selections.filterForType(currentType)
                        .flatMap { it.reachableNamedFragments(currentType) }
                } else {
                    emptyList()
                }
            }

            is FragmentSpreadNode -> {
                val fragment = findFragmentType(this, ctx, null)
                val currentType = fragment.condition.onType
                if (currentType.name in typesFromSameSchema) {
                    val filteredSelections =
                        fragment.elements.map { it.selectionNode }.filterForType(fragment.condition.onType)
                    val filteredFragment = Execution.Fragment(
                        selectionNode = fragment.selectionNode,
                        condition = fragment.condition,
                        elements = fragment.condition.onType.handleSelectionSet(filteredSelections, ctx),
                        directives = fragment.directives,
                        parent = fragment.parent
                    )
                    listOf(filteredFragment) + filteredSelections.flatMap { it.reachableNamedFragments(currentType) }
                } else {
                    emptyList()
                }
            }
        }

        field.validateArguments(node, name)

        val nodeArgs = node.arguments?.toArguments()
        val usedVariableNames = nodeArgs.orEmpty().values
            .filterIsInstance<ValueNode.VariableNode>()
            .mapTo(HashSet()) { it.name.value }
        val filteredSelectionNode = FieldNode(
            parent = node.parent,
            alias = node.alias,
            name = node.name,
            arguments = node.arguments,
            directives = node.directives
        ).finalize(
            node.selectionSet?.selections?.filterForType(field.returnType)
                ?.let { SelectionSetNode(node.selectionSet?.loc, it) },
            node.loc
        )
        return Execution.Remote(
            selectionNode = node,
            field = field,
            children = handleReturnType(ctx, field.returnType, node),
            arguments = nodeArgs,
            directives = node.directives?.lookup(ctx),
            variables = ctx.declaredVariables?.filter { it.variable.name.value in usedVariableNames },
            namedFragments = filteredSelectionNode.selectionSet?.selections.orEmpty()
                .flatMap { it.reachableNamedFragments(field.returnType) }
                .distinctBy { (it.selectionNode as FragmentSpreadNode).name.value },
            filteredSelectionNode = filteredSelectionNode,
            remoteUrl = field.remoteUrl,
            remoteOperation = field.remoteQuery,
            operationType = when {
                this == schemaModel.mutationType -> OperationTypeNode.MUTATION
                this == schemaModel.subscriptionType -> OperationTypeNode.SUBSCRIPTION
                else -> OperationTypeNode.QUERY
            },
            parent = null
        )
    }

    private fun Type?.validateForFragment(fragment: ASTNode, enclosingType: Type? = null): Type {
        val (typeName, fragmentName) = when (fragment) {
            is InlineFragmentNode -> fragment.typeCondition?.name?.value to "inline fragment"
            is FragmentSpreadNode -> this?.name to "fragment '${fragment.name.value}'"
            is FragmentDefinitionNode -> fragment.typeCondition.name.value to "fragment '${fragment.name.value}'"
            else -> error("Unsupported fragment type: $fragment")
        }
        if (this == null) {
            throw ValidationException(
                message = "Unknown type '$typeName' in type condition on $fragmentName",
                node = fragment
            )
        } else if (isInputType()) {
            throw ValidationException(
                message = "Fragments can only be specified on object types, interfaces, and unions but '$name' is $kind on $fragmentName",
                node = fragment
            )
        } else if (enclosingType != null) {
            // https://spec.graphql.org/September2025/#GetPossibleTypes()
            fun getPossibleTypes(type: Type): List<Type> {
                return when (type.kind) {
                    TypeKind.OBJECT -> listOf(type)
                    TypeKind.INTERFACE -> checkNotNull(type.possibleTypes)
                    TypeKind.UNION -> checkNotNull(type.possibleTypes)
                    else -> emptyList()
                }
            }

            // If enclosingType came from a list, it's possibleTypes may not be set correctly. So refetch it from the schemaModel.
            val refetchedEnclosingType = schemaModel.allTypesByName[enclosingType.name] ?: enclosingType

            // https://spec.graphql.org/September2025/#sec-Fragment-Spread-Is-Possible
            val possibleTypeNamesFromEnclosingType = getPossibleTypes(refetchedEnclosingType).map { it.name }
            val possibleTypeNamesFromThisType = getPossibleTypes(this).map { it.name }
            val applicableTypeNames =
                possibleTypeNamesFromEnclosingType.intersect(possibleTypeNamesFromThisType.toSet())
            if (applicableTypeNames.isEmpty()) {
                throw ValidationException(
                    message = "Invalid type '$typeName' in type condition on $fragmentName of type '${enclosingType.name}'; must be one of '$possibleTypeNamesFromEnclosingType'",
                    node = fragment
                )
            }
        }
        return this
    }

    private fun List<DirectiveNode>.lookup(ctx: InterpreterContext) =
        associate { ctx.findDirective(it) to it.arguments?.toArguments() }

    private fun List<Execution>.validateSelectionSet(parentType: Type): List<Execution> = apply {
        fieldsInSetCanMerge(flatMap { it.selectionSet(parentType) }, mutableMapOf())
    }

    // https://spec.graphql.org/September2026/#FieldsInSetCanMerge()
    private fun fieldsInSetCanMerge(fields: List<FieldWithType>, visited: MutableMap<KeyPair, Boolean>) {
        fields.groupBy { it.responseName }.values.forEach { matchingFields ->
            val distinctFields = matchingFields.distinctBy { it.validationKey }

            if (distinctFields.size < 2) {
                return@forEach
            }

            for (firstIndex in 0 until distinctFields.size - 1) {
                val first = distinctFields[firstIndex]
                for (secondIndex in firstIndex + 1 until distinctFields.size) {
                    val second = distinctFields[secondIndex]

                    if (!sameResponseShape(first, second, visited)) {
                        throw ValidationException(
                            "Fields '${first.responseName}' must have the same response shape",
                            first.node.selectionNode
                        )
                    }

                    val firstParent = first.parentType.unwrapped()
                    val secondParent = second.parentType.unwrapped()
                    if (firstParent.name == secondParent.name || firstParent.kind != TypeKind.OBJECT || secondParent.kind != TypeKind.OBJECT) {
                        if (first.fieldName != second.fieldName) {
                            throw ValidationException(
                                "Fields '${first.responseName}' refer to different properties: [${first.fieldName},${second.fieldName}]",
                                first.node.selectionNode
                            )
                        }

                        if (!first.node.arguments.hasSameArgumentsAs(second.node.arguments)) {
                            throw ValidationException(
                                "Fields '${first.responseName}' must have the same arguments",
                                first.node.selectionNode
                            )
                        }

                        val mergedChildren = first.node.children.flatMap { it.selectionSet(first.type.unwrapped()) } +
                            second.node.children.flatMap { it.selectionSet(second.type.unwrapped()) }

                        fieldsInSetCanMerge(mergedChildren, visited)
                    }
                }
            }
        }
    }

    private fun ArgumentNodes?.hasSameArgumentsAs(other: ArgumentNodes?): Boolean {
        if (this == null && other == null) {
            return true
        }
        if (this == null || other == null) {
            return false
        }
        if (size != other.size) {
            return false
        }
        return all { (name, value) -> other[name].isSameValueAs(value) }
    }

    private fun ValueNode?.isSameValueAs(other: ValueNode?): Boolean {
        if (this == null && other == null) {
            return true
        }
        if (this == null || other == null) {
            return false
        }
        return when (this) {
            is ValueNode.VariableNode -> other is ValueNode.VariableNode && name.value == other.name.value
            is ValueNode.NumberValueNode -> other is ValueNode.NumberValueNode && value == other.value
            is ValueNode.DoubleValueNode -> other is ValueNode.DoubleValueNode && value == other.value
            is ValueNode.StringValueNode -> other is ValueNode.StringValueNode && value == other.value
            is ValueNode.BooleanValueNode -> other is ValueNode.BooleanValueNode && value == other.value
            is ValueNode.NullValueNode -> other is ValueNode.NullValueNode
            is ValueNode.EnumValueNode -> other is ValueNode.EnumValueNode && value == other.value
            is ValueNode.ListValueNode -> other is ValueNode.ListValueNode && values.size == other.values.size &&
                values.zip(other.values).all { (a, b) -> a.isSameValueAs(b) }

            is ValueNode.ObjectValueNode -> other is ValueNode.ObjectValueNode && fields.size == other.fields.size &&
                fields.sortedBy { it.name.value }.zip(other.fields.sortedBy { it.name.value }).all { (a, b) ->
                    a.name.value == b.name.value && a.value.isSameValueAs(b.value)
                }

            is ValueNode.ObjectValueNode.ObjectFieldNode -> other is ValueNode.ObjectValueNode.ObjectFieldNode &&
                name.value == other.name.value && value.isSameValueAs(other.value)
        }
    }

    data class FieldWithType(val node: Execution.Node, val parentType: Type) {
        val responseName = node.selectionNode.aliasOrName.value
        val fieldName = node.selectionNode.name.value
        val type: Type = node.field.returnType

        // Validation key used to de-duplicate fields in the same selection set
        val validationKey = FieldValidationKey(
            selection = node.selectionNode,
            parentType = parentType
        )
    }

    data class FieldValidationKey(
        val selection: FieldNode,
        val parentType: Type
    )

    data class KeyPair(
        val first: FieldValidationKey,
        val second: FieldValidationKey
    )

    // https://spec.graphql.org/September2026/#SameResponseShape()
    private fun sameResponseShape(
        first: FieldWithType,
        second: FieldWithType,
        visited: MutableMap<KeyPair, Boolean>
    ): Boolean {
        val key = KeyPair(first.validationKey, second.validationKey)
        val reverseKey = KeyPair(second.validationKey, first.validationKey)

        visited[key]?.let { return it }
        visited[reverseKey]?.let {
            visited[key] = it
            return it
        }

        fun Boolean.andCache(): Boolean {
            visited[key] = this
            visited[reverseKey] = this
            return this
        }

        var typeA = first.type
        var typeB = second.type

        while (typeA.kind == TypeKind.NON_NULL || typeB.kind == TypeKind.NON_NULL || typeA.kind == TypeKind.LIST || typeB.kind == TypeKind.LIST) {
            if (typeA.kind == TypeKind.NON_NULL || typeB.kind == TypeKind.NON_NULL) {
                if (typeA.kind != TypeKind.NON_NULL || typeB.kind != TypeKind.NON_NULL) {
                    return false.andCache()
                }
                // Get the nullable types. Both are non-nullable types, so ofType!! is safe to call.
                typeA = typeA.ofType!!
                typeB = typeB.ofType!!
            }

            if (typeA.kind == TypeKind.LIST || typeB.kind == TypeKind.LIST) {
                if (typeA.kind != TypeKind.LIST || typeB.kind != TypeKind.LIST) {
                    return false.andCache()
                }
                // Get the element types. Both are list types, so ofType!! is safe to call.
                typeA = typeA.ofType!!
                typeB = typeB.ofType!!
            }
        }

        if (typeA.kind == TypeKind.SCALAR || typeA.kind == TypeKind.ENUM || typeB.kind == TypeKind.SCALAR || typeB.kind == TypeKind.ENUM) {
            return (typeA.kind == typeB.kind && typeA.name == typeB.name).andCache()
        }

        val mergedSet = first.node.children.flatMap { it.selectionSet(typeA) } +
            second.node.children.flatMap { it.selectionSet(typeB) }
        val mergedSelectionsByName = mergedSet.distinctBy { it.validationKey }.groupBy { it.responseName }

        for (subfields in mergedSelectionsByName.values) {
            for (firstIndex in subfields.indices) {
                for (secondIndex in firstIndex + 1 until subfields.size) {
                    if (!sameResponseShape(subfields[firstIndex], subfields[secondIndex], visited)) {
                        return false.andCache()
                    }
                }
            }
        }

        return true.andCache()
    }

    private fun Execution.selectionSet(parentType: Type): List<FieldWithType> = when (this) {
        is Execution.Fragment -> elements.flatMap { it.selectionSet(condition.onType) }
        is Execution.Node -> listOf(FieldWithType(this, parentType))
    }
}
