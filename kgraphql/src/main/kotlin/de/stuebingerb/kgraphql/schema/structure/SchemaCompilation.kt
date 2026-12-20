@file:Suppress("LocalVariableName")

package de.stuebingerb.kgraphql.schema.structure

import de.stuebingerb.kgraphql.Context
import de.stuebingerb.kgraphql.configuration.SchemaConfiguration
import de.stuebingerb.kgraphql.defaultKQLTypeName
import de.stuebingerb.kgraphql.defaultOneOfPropertyName
import de.stuebingerb.kgraphql.getCollectionElementType
import de.stuebingerb.kgraphql.helpers.asCollection
import de.stuebingerb.kgraphql.helpers.toValueNode
import de.stuebingerb.kgraphql.isCollectionType
import de.stuebingerb.kgraphql.request.isIntrospectionType
import de.stuebingerb.kgraphql.schema.DefaultSchema
import de.stuebingerb.kgraphql.schema.SchemaException
import de.stuebingerb.kgraphql.schema.builtin.BuiltInScalars
import de.stuebingerb.kgraphql.schema.directive.Directive
import de.stuebingerb.kgraphql.schema.execution.Execution
import de.stuebingerb.kgraphql.schema.introspection.SchemaProxy
import de.stuebingerb.kgraphql.schema.introspection.TypeKind
import de.stuebingerb.kgraphql.schema.introspection.__Schema
import de.stuebingerb.kgraphql.schema.model.BaseOperationDef
import de.stuebingerb.kgraphql.schema.model.EnumValueDef
import de.stuebingerb.kgraphql.schema.model.FunctionWrapper
import de.stuebingerb.kgraphql.schema.model.InputValueDef
import de.stuebingerb.kgraphql.schema.model.PropertyDef
import de.stuebingerb.kgraphql.schema.model.QueryDef
import de.stuebingerb.kgraphql.schema.model.SchemaDefinition
import de.stuebingerb.kgraphql.schema.model.Transformation
import de.stuebingerb.kgraphql.schema.model.TypeDef
import de.stuebingerb.kgraphql.schema.model.ast.NameNode
import de.stuebingerb.kgraphql.schema.model.ast.ValueNode
import de.stuebingerb.kgraphql.schema.scalar.serializeScalar
import kotlinx.coroutines.CancellationException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.KProperty1
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.createType
import kotlin.reflect.full.isSubclassOf
import kotlin.reflect.full.isSuperclassOf
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.jvmErasure

@Suppress("UNCHECKED_CAST")
open class SchemaCompilation(
    open val configuration: SchemaConfiguration,
    open val definition: SchemaDefinition,
    val schemaDescription: String?
) {
    protected val queryTypeProxies = mutableMapOf<KClass<*>, TypeProxy>()

    protected val inputTypeProxies = mutableMapOf<KClass<*>, TypeProxy>()

    protected val unions = mutableMapOf<Pair<String, Set<KClass<*>>>, Type.Union>()

    protected val enums by lazy {
        definition.enums.associateTo(mutableMapOf()) { enum -> enum.kClass to enum.toEnumType() }
    }

    protected val scalars by lazy { definition.scalars.associate { scalar -> scalar.kClass to scalar.toScalarType() } }

    protected val schemaProxy = SchemaProxy()

    private val contextType = Type._Context()

    private val executionType = Type._ExecutionNode()

    private enum class TypeCategory {
        INPUT, QUERY
    }

    open suspend fun perform(): DefaultSchema {
        handleBaseTypes()

        val queryType = handleQueries(localQueryFields())
        val mutationType = handleMutations(localMutationFields())
        val subscriptionType = handleSubscriptions(localSubscriptionFields())

        introspectTypes()

        val model = SchemaModel(
            query = queryType,
            mutation = mutationType,
            subscription = subscriptionType,
            allTypes = buildList {
                addAll(queryTypeProxies.values)
                addAll(inputTypeProxies.values)
                addAll(enums.values)
                addAll(scalars.values)
                addAll(unions.values)
                add(queryType)
                mutationType?.let { add(it) }
                subscriptionType?.let { add(it) }
            },
            directives = definition.directives.map { handlePartialDirective(it) },
            remoteTypesBySchema = emptyMap(),
            description = schemaDescription
        )
        val schema = DefaultSchema(configuration, model)
        schemaProxy.proxiedSchema = schema
        return schema
    }

    protected suspend fun handleBaseTypes() {
        definition.unions.forEach {
            wrapExceptions("Unable to handle union type '${it.name}'") { handleUnionType(it) }
        }
        definition.objects.forEach {
            wrapExceptions("Unable to handle object type '${it.name}'") { handleObjectType(it.kClass) }
        }
        definition.inputObjects.forEach {
            wrapExceptions("Unable to handle input type '${it.name}'") { handleInputType(it.kClass) }
        }
    }

    private fun introspectPossibleTypes(kClass: KClass<*>, typeProxy: TypeProxy) {
        val proxied = typeProxy.proxied
        if (proxied is Type.Interface<*>) {
            // https://spec.graphql.org/September2026/#sel-IAJXTTHLBBnCBtC2pf
            // "possibleTypes returns the list of types that implement this interface. They must be object types."
            val possibleTypes = queryTypeProxies.filter { (otherKClass, otherTypeProxy) ->
                otherTypeProxy.kind == TypeKind.OBJECT && otherKClass != kClass && otherKClass.isSubclassOf(kClass)
            }.values.toList()

            typeProxy.proxied = proxied.withPossibleTypes(possibleTypes)
        }
    }

    private fun introspectInterfaces(kClass: KClass<*>, typeProxy: TypeProxy) {
        val proxied = typeProxy.proxied
        if (proxied is Type.Object<*>) {
            val interfaces = queryTypeProxies.filter { (otherKClass, otherTypeProxy) ->
                otherTypeProxy.kind == TypeKind.INTERFACE && otherKClass != kClass && kClass.isSubclassOf(otherKClass)
            }.values.toList()

            typeProxy.proxied = proxied.withInterfaces(interfaces)
        } else if (proxied is Type.Interface<*>) {
            val interfaces = queryTypeProxies.filter { (otherKClass, otherTypeProxy) ->
                otherTypeProxy.kind == TypeKind.INTERFACE && otherKClass != kClass && kClass.isSubclassOf(otherKClass)
            }.values.toList()

            typeProxy.proxied = proxied.withInterfaces(interfaces)
        }
    }

    protected suspend fun handlePartialDirective(directive: Directive.Partial): Directive {
        val inputValues = handleInputValues(directive.execution, emptyList())
        return directive.toDirective(inputValues)
    }

    protected suspend fun localSubscriptionFields() = definition.subscriptions.map {
        wrapExceptions("Unable to handle 'subscription(\"${it.name}\")'") {
            handleOperation(it)
        }
    }

    protected suspend fun localMutationFields() = definition.mutations.map {
        wrapExceptions("Unable to handle 'mutation(\"${it.name}\")'") {
            handleOperation(it)
        }
    }

    protected suspend fun localQueryFields() = definition.queries.map {
        wrapExceptions("Unable to handle 'query(\"${it.name}\")'") {
            handleOperation(it)
        }
    }

    protected suspend fun handleQueries(declaredFields: List<Field>): Type {
        val __typenameField = typenameField(FunctionWrapper.on { -> "Query" })
        if (declaredFields.isEmpty()) {
            throw SchemaException("Schema must define at least one query")
        }
        return Type.OperationObject(
            name = "Query",
            description = "Query object",
            fields = buildList {
                addAll(declaredFields)
                add(__typenameField)
                add(introspectionSchemaQuery())
                add(introspectionTypeQuery())
            }
        )
    }

    protected fun handleMutations(declaredFields: List<Field>): Type? {
        val __typenameField = typenameField(FunctionWrapper.on { -> "Mutation" })
        return if (declaredFields.isNotEmpty()) {
            Type.OperationObject(
                name = "Mutation",
                description = "Mutation object",
                fields = declaredFields + __typenameField
            )
        } else {
            null
        }
    }

    protected fun introspectTypes() = queryTypeProxies.forEach { (kClass, typeProxy) ->
        introspectPossibleTypes(kClass, typeProxy)
        introspectInterfaces(kClass, typeProxy)
    }

    protected fun handleSubscriptions(declaredFields: List<Field>): Type? {
        return if (declaredFields.isNotEmpty()) {
            Type.OperationObject(
                name = "Subscription",
                description = "Subscription object",
                // https://spec.graphql.org/October2021/#sec-Type-Name-Introspection
                //      "__typename may not be included as a root field in a subscription operation."
                fields = declaredFields
            )
        } else {
            null
        }
    }

    private suspend fun introspectionSchemaQuery() = handleOperation(
        QueryDef("__schema", FunctionWrapper.on<__Schema> { schemaProxy })
    )

    private suspend fun introspectionTypeQuery() = handleOperation(
        QueryDef("__type", FunctionWrapper.on { name: String ->
            schemaProxy.types.firstOrNull { it.name == name }
        })
    )

    protected suspend fun <T : Any> wrapExceptions(prefix: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw SchemaException("$prefix: ${e.message}", e)
    }

    private suspend fun handleOperation(operation: BaseOperationDef<*, *>): Field {
        val returnType = handlePossiblyWrappedType(operation.returnType, TypeCategory.QUERY)
        val inputValues = handleInputValues(operation, operation.inputValues)
        return Field.Function(operation, returnType, inputValues)
    }

    private suspend fun handleUnionProperty(unionProperty: PropertyDef.Union<*>): Field {
        val inputValues = handleInputValues(unionProperty, unionProperty.inputValues)
        val type = applyNullability(unionProperty.nullable, handleUnionType(unionProperty.union))
        return Field.Function(unionProperty, type, inputValues)
    }

    private suspend fun handlePossiblyWrappedType(kType: KType, typeCategory: TypeCategory): Type = when {
        kType.isCollectionType() -> handleCollectionType(kType, typeCategory)
        kType.jvmErasure == Context::class && typeCategory == TypeCategory.INPUT -> contextType
        kType.jvmErasure == Execution.Node::class && typeCategory == TypeCategory.INPUT -> executionType
        kType.jvmErasure == Context::class && typeCategory == TypeCategory.QUERY -> throw SchemaException("Context type cannot be part of schema")
        kType.arguments.isNotEmpty() -> configuration.genericTypeResolver.resolveMonad(kType)
            .let { handlePossiblyWrappedType(it, typeCategory) }

        kType.jvmErasure.isSealed && typeCategory == TypeCategory.QUERY -> TypeDef.Union(
            name = kType.jvmErasure.defaultKQLTypeName(),
            members = kType.jvmErasure.sealedSubclasses.toSet(),
            description = null
        ).let { applyNullability(kType.isMarkedNullable, handleUnionType(it)) }

        kType.jvmErasure == Any::class -> throw SchemaException("If you construct a query/mutation generically, you must specify the return type T explicitly with resolver { ... }.returns<T>()")

        kType.jvmErasure.isSubclassOf(Enum::class) -> handleEnumType(kType, kType.jvmErasure.java as Class<Enum<*>>)

        else -> handleSimpleType(kType, typeCategory)
    }

    private fun <T : Enum<T>> handleEnumType(kType: KType, enumClass: Class<Enum<T>>): Type {
        val simpleType = enums[kType.jvmErasure] ?: TypeDef.Enumeration(
            name = enumClass.simpleName,
            kClass = kType.jvmErasure as KClass<T>,
            values = enumClass.enumConstants.map { value ->
                EnumValueDef(value as T)
            },
            description = null
        ).toEnumType().also {
            enums[kType.jvmErasure as KClass<T>] = it
        }
        return applyNullability(kType.isMarkedNullable, simpleType)
    }

    private suspend fun handleCollectionType(kType: KType, typeCategory: TypeCategory): Type {
        val type = kType.getCollectionElementType()
        val nullableListType = Type.AList(handlePossiblyWrappedType(type, typeCategory), kType.jvmErasure)
        return applyNullability(kType.isMarkedNullable, nullableListType)
    }

    private suspend fun handleSimpleType(kType: KType, typeCategory: TypeCategory): Type {
        val simpleType = handleRawType(kType.jvmErasure, typeCategory)
        return applyNullability(kType.isMarkedNullable, simpleType)
    }

    private fun applyNullability(isNullable: Boolean, simpleType: Type): Type {
        return if (!isNullable) {
            Type.NonNull(simpleType)
        } else {
            simpleType
        }
    }

    private suspend fun handleRawType(kClass: KClass<*>, typeCategory: TypeCategory): Type {
        val cachedInstances = when (typeCategory) {
            TypeCategory.QUERY -> queryTypeProxies
            TypeCategory.INPUT -> inputTypeProxies
        }

        return cachedInstances[kClass]
            ?: enums[kClass]
            ?: scalars[kClass]
            ?: when (typeCategory) {
                TypeCategory.QUERY -> handleObjectType(kClass)
                TypeCategory.INPUT -> handleInputType(kClass)
            }
    }

    private suspend fun <T, K, R> handleDataloadOperation(
        operation: PropertyDef.DataLoadedFunction<T, K, R>
    ): Field {
        val returnType = handlePossiblyWrappedType(operation.returnType, TypeCategory.QUERY)
        val inputValues = handleInputValues(operation.prepare, operation.inputValues)

        return Field.DataLoader(
            kql = operation,
            loader = operation.loader,
            returnType = returnType,
            arguments = inputValues
        )
    }

    private fun String.checkForEqualName(vararg types: Collection<Type>): Boolean {
        return types.any { list -> list.any { it.name == this } }
    }

    private suspend fun handleObjectType(kClass: KClass<*>): Type {
        assertValidObjectType(kClass)
        val objectDefs = definition.objects.filter { it.kClass.isSuperclassOf(kClass) }
        val objectDef = objectDefs.find { it.kClass == kClass } ?: TypeDef.Object(kClass.defaultKQLTypeName(), kClass)

        if (!objectDef.isIntrospectionType()) {
            validateName(objectDef.name)
            if (objectDef.name.checkForEqualName(
                    enums.values,
                    scalars.values,
                    inputTypeProxies.values,
                    unions.values
                )
            ) {
                throw SchemaException("Cannot add object type with duplicated name '${objectDef.name}'")
            }
            if (queryTypeProxies.any { it.key != kClass && it.value.name == objectDef.name }) {
                throw SchemaException("Cannot add object type with duplicated name '${objectDef.name}'")
            }
        }

        // treat introspection types as objects -> adhere to reference implementation behaviour
        val kind = if (kClass.isFinal || objectDef.isIntrospectionType()) {
            TypeKind.OBJECT
        } else {
            TypeKind.INTERFACE
        }

        val objectType = if (kind == TypeKind.OBJECT) {
            Type.Object(objectDef)
        } else {
            Type.Interface(objectDef)
        }

        val typeProxy = TypeProxy(objectType)
        queryTypeProxies[kClass] = typeProxy

        val allKotlinProperties = objectDefs.fold(emptyMap<String, PropertyDef.Kotlin<*, *>>()) { acc, def ->
            acc + def.kotlinProperties.mapKeys { (property) -> property.name }
        }
        val allTransformations = objectDefs.fold(emptyMap<String, Transformation<*, *>>()) { acc, def ->
            acc + def.transformations.mapKeys { (property) -> property.name }
        }

        val declaredFields = mutableListOf<Field>()
        kClass.memberProperties
            .filter { field -> field.visibility == KVisibility.PUBLIC }
            .filterNot { field -> objectDefs.any { it.isIgnored(field.name) } }
            .map { property ->
                handleKotlinProperty(
                    kProperty = property,
                    kqlProperty = allKotlinProperties[property.name],
                    transformation = allTransformations[property.name]
                )
            }.forEach {
                declaredFields.addField(it)
            }

        val extensionFields = objectDefs
            .flatMap(TypeDef.Object<*>::extensionProperties)
            .map { property -> handleOperation(property) }

        val dataloadExtensionFields = objectDefs
            .flatMap(TypeDef.Object<*>::dataloadExtensionProperties)
            .map { property -> handleDataloadOperation(property) }

        val unionFields = objectDefs
            .flatMap(TypeDef.Object<*>::unionProperties)
            .map { property -> handleUnionProperty(property) }

        val typenameResolver: suspend (Any) -> String = { value: Any ->
            queryTypeProxies[value.javaClass.kotlin]?.name ?: error("No query type proxy found for '$value'")
        }

        val __typenameField = typenameField(FunctionWrapper.on(typenameResolver, true))

        // https://spec.graphql.org/October2021/#sec-Objects.Type-Validation
        extensionFields.forEach {
            declaredFields.addField(it, "extension")
        }
        unionFields.forEach {
            declaredFields.addField(it, "union")
        }
        dataloadExtensionFields.forEach {
            declaredFields.addField(it, "dataloaded")
        }

        if (declaredFields.isEmpty()) {
            throw SchemaException("An object type must define one or more fields. Found none on type '${objectDef.name}'")
        }

        val allFields = declaredFields + __typenameField
        typeProxy.proxied = if (kind == TypeKind.OBJECT) {
            Type.Object(objectDef, allFields)
        } else {
            Type.Interface(objectDef, allFields)
        }
        return typeProxy
    }

    private fun MutableList<Field>.addField(field: Field, fieldType: String? = null) {
        validateName(field.name)
        if (any { it.name == field.name }) {
            val fieldTypeString = fieldType?.let { "$it " } ?: ""
            throw SchemaException("Cannot add ${fieldTypeString}field with duplicated name '${field.name}'")
        }
        add(field)
    }

    private fun MutableList<InputValue<*>>.addInputValue(value: InputValue<*>) {
        validateName(value.name)
        if (any { it.name == value.name }) {
            throw SchemaException("Cannot add field with duplicated name '${value.name}'")
        }
        add(value)
    }

    private suspend fun handleInputType(kClass: KClass<*>): Type {
        assertValidInputObjectType(kClass)

        val inputObjectDef =
            definition.inputObjects.find { it.kClass == kClass } ?: TypeDef.Input(kClass.defaultKQLTypeName().let {
                if (it.endsWith("Input")) {
                    it
                } else {
                    "${it}Input"
                }
            }, kClass, isOneOf = kClass.isSealed)

        validateName(inputObjectDef.name)
        if (inputObjectDef.name.checkForEqualName(
                enums.values,
                scalars.values,
                queryTypeProxies.values,
                unions.values
            )
        ) {
            throw SchemaException("Cannot add input type with duplicated name '${inputObjectDef.name}'")
        }
        if (inputTypeProxies.any { it.key != kClass && it.value.name == inputObjectDef.name }) {
            throw SchemaException("Cannot add input type with duplicated name '${inputObjectDef.name}'")
        }

        val objectType = Type.Input(inputObjectDef)
        val typeProxy = TypeProxy(objectType)
        inputTypeProxies[kClass] = typeProxy

        val fields = mutableListOf<InputValue<*>>()
        if (kClass.isSealed) {
            // OneOf input types have one field per allowed sub type
            val sealedSubclasses = kClass.sealedSubclasses.toSet()
            if (sealedSubclasses.isEmpty()) {
                val type = if (kClass.java.isInterface) {
                    "interface"
                } else {
                    "class"
                }
                throw SchemaException("The sealed $type '${kClass.simpleName}' does not have known subclasses")
            }
            sealedSubclasses.sortedBy { it.simpleName }.mapNotNull { clazz ->
                val kProperty = inputObjectDef.oneOfProperties[clazz]

                if (kProperty?.isIgnored == true) {
                    return@mapNotNull null
                }

                // All properties must be nullable
                val type = handlePossiblyWrappedType(clazz.createType(nullable = true), TypeCategory.INPUT)
                val parameterName = kProperty?.name ?: clazz.defaultOneOfPropertyName()
                val inputValue = InputValue(
                    valueDef = InputValueDef(
                        kClass = clazz,
                        name = parameterName,
                        description = kProperty?.description,
                        isDeprecated = kProperty?.isDeprecated ?: false,
                        deprecationReason = kProperty?.deprecationReason,
                        parameterName = parameterName
                    ),
                    type = type,
                    defaultValue = null
                )
                fields.addInputValue(inputValue)
            }
        } else {
            val primaryConstructor = kClass.primaryConstructor
                ?: throw SchemaException("Java class '${kClass.simpleName}' as input type is not supported")
            val memberPropertiesByName = kClass.memberProperties.associateBy { it.name }
            // Input types are created using their primary constructor. Therefore, it makes sense to (only) use the
            // parameters of this constructor for the fields (cf. https://github.com/stuebingerb/KGraphQL/issues/235).
            // Member properties are sorted by name (https://youtrack.jetbrains.com/issue/KT-41042), and SDL is
            // sorting by name, so we'll also sort constructor parameters to be consistent.
            primaryConstructor.parameters.sortedBy { it.name }.forEach { parameter ->
                // kProperty is used to configure deprecation and description in the DSL, so we use it
                // if available
                val kProperty = memberPropertiesByName[parameter.name]
                val inputValue = handleKotlinInputProperty(
                    parameter = parameter,
                    kProperty = kProperty,
                    kqlProperty = kProperty?.let { inputObjectDef.kotlinProperties[it] }
                )
                fields.addInputValue(inputValue)
            }
        }

        if (fields.isEmpty()) {
            throw SchemaException("An input type must define one or more fields. Found none on type '${inputObjectDef.name}'")
        }
        val notNullableFields = fields.filter { it.type.isNotNullable() }
        if (inputObjectDef.isOneOf && notNullableFields.isNotEmpty()) {
            // OneOf input types require that exactly one field is set, which means that all others must be nullable
            throw SchemaException("OneOf input types must only have nullable fields. Fields ${notNullableFields.map { it.name }} are non-nullable on type '${inputObjectDef.name}'")
        }
        typeProxy.proxied = Type.Input(inputObjectDef, fields)
        return typeProxy
    }

    private suspend fun handleInputValues(
        operation: FunctionWrapper<*>,
        inputValues: List<InputValueDef<*>>
    ): List<InputValue<*>> {
        val invalidInputValues = inputValues
            .map { it.name }
            .filterNot { it in operation.argumentsDescriptor.keys }

        if (invalidInputValues.isNotEmpty()) {
            throw SchemaException("Invalid input values: $invalidInputValues, available: ${operation.argumentsDescriptor.keys}")
        }

        return operation.argumentsDescriptor.map { (name, kType) ->
            val inputValue = inputValues.find { it.name == name }
            val kqlInput = inputValue ?: InputValueDef(kType.jvmErasure, name)
            val inputType = handlePossiblyWrappedType(inputValue?.kType ?: kType, TypeCategory.INPUT)
            if (kqlInput.isDeprecated && !inputType.isNullable()) {
                throw SchemaException("Required argument '${kqlInput.name}' cannot be marked as deprecated")
            }
            InputValue(kqlInput, inputType, kqlInput.defaultValue.asDefaultValue(inputType)?.valueNodeName)
        }
    }

    private suspend fun collectPossibleSubTypes(kClass: KClass<*>): List<Type> =
        if (kClass.isSealed) {
            kClass.sealedSubclasses.flatMap { collectPossibleSubTypes(it) }.takeIf { it.isNotEmpty() }
                ?: throw SchemaException("The union type '${kClass.simpleName}' has no possible types defined, requires at least one")
        } else {
            listOf(handleRawType(kClass, TypeCategory.QUERY))
        }

    private suspend fun handleUnionType(union: TypeDef.Union): Type.Union {
        unions[union.name to union.members]?.let { return it }

        validateName(union.name)

        if (union.name.checkForEqualName(enums.values, scalars.values, inputTypeProxies.values, unions.values)) {
            throw SchemaException("Cannot add union type with duplicated name '${union.name}'")
        }

        val possibleTypes = union.members.flatMap {
            collectPossibleSubTypes(it)
        }.distinctBy { it.name }

        val invalidPossibleTypes = possibleTypes.filterNot { it.kind == TypeKind.OBJECT }
        if (invalidPossibleTypes.isNotEmpty()) {
            throw SchemaException("Invalid union type members: ${invalidPossibleTypes.map { it.name }}")
        }

        val __typenameField = typenameField(FunctionWrapper.on({ value: Any ->
            queryTypeProxies[value.javaClass.kotlin]?.name ?: error("No query type proxy found for '$value'")
        }, true))

        val unionType = Type.Union(union, __typenameField, possibleTypes)
        unions[union.name to union.members] = unionType
        return unionType
    }

    private suspend fun <T : Any, R> handleKotlinInputProperty(
        parameter: KParameter,
        kProperty: KProperty1<T, R>?,
        kqlProperty: PropertyDef.Kotlin<*, *>?
    ): InputValue<*> {
        val type = handlePossiblyWrappedType(parameter.type, TypeCategory.INPUT)
        val actualKqlProperty = kqlProperty ?: kProperty?.let { PropertyDef.Kotlin(it) }
        if (actualKqlProperty?.isDeprecated == true && !type.isNullable()) {
            throw SchemaException("Required field '${actualKqlProperty.name}' cannot be marked as deprecated")
        }
        val parameterName = parameter.name ?: throw SchemaException("No name available for parameter '$parameter'")
        return InputValue(
            valueDef = InputValueDef(
                kClass = parameter.type.jvmErasure,
                // actualKqlProperty can have a custom name configured via DSL
                name = actualKqlProperty?.name ?: parameterName,
                description = actualKqlProperty?.description,
                isDeprecated = actualKqlProperty?.isDeprecated ?: false,
                deprecationReason = actualKqlProperty?.deprecationReason,
                parameterName = parameterName
            ),
            type = type,
            defaultValue = null
        )
    }

    private suspend fun <T : Any, R> handleKotlinProperty(
        kProperty: KProperty1<T, R>,
        kqlProperty: PropertyDef.Kotlin<*, *>?,
        transformation: Transformation<*, *>?
    ): Field.Kotlin<*, *> {
        val returnType =
            handlePossiblyWrappedType(transformation?.kFunction?.returnType ?: kProperty.returnType, TypeCategory.QUERY)
        val inputValues = if (transformation != null) {
            handleInputValues(transformation.transformation, emptyList())
        } else {
            emptyList()
        }

        val actualKqlProperty = kqlProperty ?: PropertyDef.Kotlin(kProperty)

        return Field.Kotlin(
            kql = actualKqlProperty as PropertyDef.Kotlin<T, R>,
            returnType = returnType,
            arguments = inputValues,
            transformation = transformation as Transformation<T, R>?
        )
    }

    private fun typenameField(functionWrapper: FunctionWrapper<String>) = Field.Function(
        PropertyDef.Function<Nothing, String>("__typename", functionWrapper),
        Type.NonNull(BuiltInScalars.STRING.typeDef.toScalarType()),
        emptyList()
    )

    // Helper function to keep track of active objects in order to avoid infinite recursion when a default value
    // references itself (directly or indirectly)
    private inline fun withActiveDefault(value: Any, active: MutableSet<Any>, block: () -> ValueNode?): ValueNode? {
        if (!active.add(value)) {
            return null
        }

        return try {
            block()
        } finally {
            active.remove(value)
        }
    }

    private fun Any?.asDefaultValue(
        type: Type,
        active: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
    ): ValueNode? = this?.let { value ->
        val unboxed = configuration.genericTypeResolver.unbox(value)
        if (unboxed !== value) {
            if (unboxed == null) {
                return ValueNode.NullValueNode(loc = null)
            }
            return unboxed.asDefaultValue(type, active)
        }
        when (type.kind) {
            TypeKind.NON_NULL -> asDefaultValue(type.ofType!!, active)
            TypeKind.LIST -> withActiveDefault(value, active) {
                ValueNode.ListValueNode(
                    values = value.asCollection().map {
                        if (it == null) {
                            ValueNode.NullValueNode(loc = null)
                        } else {
                            it.asDefaultValue(type.ofType!!, active) ?: return null
                        }
                    },
                    loc = null
                )
            }

            TypeKind.INPUT_OBJECT -> {
                // If we have a OneOf input type that was automatically generated from a sealed class, we need to wrap
                // the value in an object with the name of the property that matches the type of the value
                if (type.isOneOf == true && type.kClass?.isSealed == true) {
                    // Find matching field
                    val inputFields = type.inputFields.orEmpty().filterIsInstance<InputValue<*>>()
                    val exactMatches = inputFields.filter { it.type.kClass == value::class }
                    val matches = exactMatches.ifEmpty {
                        inputFields.filter { it.type.kClass?.isInstance(value) == true }
                    }

                    val matchingField = when (matches.size) {
                        1 -> matches.single()
                        0 -> throw SchemaException(
                            "Unable to find matching input field for value of type '${value::class.simpleName}' in OneOf input object '${type.name}'"
                        )

                        else -> throw SchemaException(
                            "Ambiguous matching input fields for value of type '${value::class.simpleName}' in OneOf input object '${type.name}'"
                        )
                    }

                    ValueNode.ObjectValueNode(
                        fields = listOf(
                            ValueNode.ObjectValueNode.ObjectFieldNode(
                                name = NameNode(value = matchingField.name, loc = null),
                                value = value.asDefaultValue(matchingField.type, active) ?: return null,
                                loc = null
                            )
                        ),
                        loc = null
                    )
                } else {
                    withActiveDefault(value, active) {
                        ValueNode.ObjectValueNode(
                            fields = type.inputFields!!.mapNotNull { inputField ->
                                val parameterName = (inputField as InputValue<*>).parameterName
                                val property = value::class.memberProperties.firstOrNull { prop ->
                                    prop.name == parameterName
                                }?.apply { isAccessible = true }
                                if (property == null) {
                                    // This is a valid case for non-property constructor parameters, e.g. for
                                    // non-data classes, see [InputObjectsSpecificationTest.NonDataClass]
                                    // In this case, skip the whole value instead of providing an incomplete default value.
                                    return null
                                }
                                val parameterValue = property.getter.call(value)
                                parameterValue?.let { value ->
                                    ValueNode.ObjectValueNode.ObjectFieldNode(
                                        name = NameNode(value = inputField.name, loc = null),
                                        value = value.asDefaultValue(inputField.type, active) ?: return null,
                                        loc = null
                                    )
                                }
                            },
                            loc = null
                        )
                    }
                }
            }

            TypeKind.ENUM -> ValueNode.EnumValueNode(value = (value as Enum<*>).name, loc = null)
            TypeKind.SCALAR -> {
                when (value) {
                    is String -> ValueNode.StringValueNode(value = value, loc = null, block = false)
                    is Int -> ValueNode.NumberValueNode(value = value.toLong(), loc = null)
                    is Float -> ValueNode.DoubleValueNode(value = value.toDouble(), loc = null)
                    is Double -> ValueNode.DoubleValueNode(value = value, loc = null)
                    is Boolean -> ValueNode.BooleanValueNode(value = value, loc = null)
                    is Long -> ValueNode.NumberValueNode(value = value, loc = null)
                    is Short -> ValueNode.NumberValueNode(value = value.toLong(), loc = null)
                    else -> {
                        // Resolve the scalar registered for this type and apply its configured coercion.
                        // For non-scalars, keep the original value.
                        scalars[type.kClass]?.let {
                            serializeScalar(configuration.objectMapper.nodeFactory, it, value).toValueNode(type)
                        } ?: throw SchemaException("No scalar registered for type '${type.kClass?.simpleName}'")
                    }
                }
            }

            else -> throw SchemaException("Unexpected type kind '${type.kind}' for input default value")
        }
    }
}
