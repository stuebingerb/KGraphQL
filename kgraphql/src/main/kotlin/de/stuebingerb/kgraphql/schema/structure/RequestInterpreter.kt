package de.stuebingerb.kgraphql.schema.structure

import de.stuebingerb.kgraphql.ValidationException
import de.stuebingerb.kgraphql.schema.directive.Directive
import de.stuebingerb.kgraphql.schema.execution.Execution
import de.stuebingerb.kgraphql.schema.execution.ExecutionMode
import de.stuebingerb.kgraphql.schema.execution.ExecutionPlan
import de.stuebingerb.kgraphql.schema.execution.TypeCondition
import de.stuebingerb.kgraphql.schema.introspection.TypeKind
import de.stuebingerb.kgraphql.schema.model.ast.ASTNode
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
        // prevent stack overflow
        private val fragmentsStack = Stack<String>()
        val usedFragments: MutableSet<String> = mutableSetOf()

        fun get(node: FragmentSpreadNode): Execution.Fragment? {
            if (fragmentsStack.contains(node.name.value)) {
                throw ValidationException("Fragment spread circular references are not allowed", node)
            }

            val (conditionType, selectionSet) = fragments[node.name.value] ?: return null
            val condition = TypeCondition(conditionType)

            fragmentsStack.push(node.name.value)
            val elements = selectionSet.selections.map { conditionType.handleSelectionFieldOrFragment(it, this) }
            fragmentsStack.pop()

            return Execution.Fragment(node, condition, elements, node.directives?.lookup(this), null)
                .also { usedFragments.add(node.name.value) }
        }

        fun findDirective(invocation: DirectiveNode): Directive =
            directivesByName[invocation.name.value.removePrefix("@")]
                ?: throw ValidationException("Directive '${invocation.name.value}' does not exist", invocation)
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
                operations = operation.selectionSet.selections.map {
                    root.handleSelectionFieldOrFragment(it, ctx)
                },
                root = root,
                declaredVariables = operation.variableDefinitions
            ).also { usedFragments.addAll(ctx.usedFragments) }
        }.also {
            val unusedFragments = fragmentDefinitions.keys.filter { it !in usedFragments }
            if (unusedFragments.isNotEmpty()) {
                throw ValidationException("Found unused fragments: $unusedFragments")
            }
        }
    }

    private fun handleReturnType(ctx: InterpreterContext, type: Type, requestNode: FieldNode) =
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
                requestNode.selectionSet!!.selections.map {
                    handleReturnTypeChildOrFragment(it, type, ctx)
                }
            }

            else -> emptyList()
        }

    private fun handleReturnTypeChildOrFragment(node: SelectionNode, returnType: Type, ctx: InterpreterContext) =
        returnType.unwrapped().handleSelectionFieldOrFragment(node, ctx)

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
                elements = fragment.selectionSet.selections.map { type.handleSelectionFieldOrFragment(it, ctx) },
                parent = null
            )
        }
    }

    private fun Type.handleSelectionFieldOrFragment(node: SelectionNode, ctx: InterpreterContext): Execution =
        when (node) {
            is FragmentNode -> findFragmentType(node, ctx, this)
            is FieldNode -> handleSelection(node, ctx)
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
                        elements = filteredSelections.map {
                            fragment.condition.onType.handleSelectionFieldOrFragment(it, ctx)
                        },
                        directives = fragment.directives,
                        parent = fragment.parent
                    )
                    listOf(filteredFragment) + filteredSelections.flatMap { it.reachableNamedFragments(currentType) }
                } else {
                    emptyList()
                }
            }
        }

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

            // https://spec.graphql.org/September2025/#sec-Fragment-Spread-Is-Possible
            val possibleTypeNamesFromEnclosingType = getPossibleTypes(enclosingType).map { it.name }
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
}
