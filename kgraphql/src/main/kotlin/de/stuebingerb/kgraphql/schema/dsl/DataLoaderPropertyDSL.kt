package de.stuebingerb.kgraphql.schema.dsl

import de.stuebingerb.kgraphql.Context
import de.stuebingerb.kgraphql.schema.model.FunctionWrapper
import de.stuebingerb.kgraphql.schema.model.InputValueDef
import de.stuebingerb.kgraphql.schema.model.PropertyDef
import nidomiro.kdataloader.BatchLoader
import nidomiro.kdataloader.TimedAutoDispatcherDataLoaderOptions
import nidomiro.kdataloader.factories.TimedAutoDispatcherDataLoaderFactory
import kotlin.reflect.KType

class DataLoaderPropertyDSL<T, K, R>(
    val name: String,
    val returnType: KType,
    private val block: DataLoaderPropertyDSL<T, K, R>.() -> Unit
) : LimitedAccessItemDSL<T>(), ResolverDSL.Target {

    private var dataLoader: BatchLoader<K, R>? = null
    private var prepareWrapper: FunctionWrapper<K>? = null
    private val inputValues = mutableListOf<InputValueDef<*>>()

    var explicitReturnType: KType? = null

    fun loader(block: BatchLoader<K, R>) {
        dataLoader = block
    }

    fun prepare(block: suspend (T) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun <E> prepare(block: suspend (T, E) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun <E, W> prepare(block: suspend (T, E, W) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun <E, W, Q> prepare(block: suspend (T, E, W, Q) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun <E, W, Q, A> prepare(block: suspend (T, E, W, Q, A) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun <E, W, Q, A, S> prepare(block: suspend (T, E, W, Q, A, S) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun <E, W, Q, A, S, B> prepare(block: suspend (T, E, W, Q, A, S, B) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun <E, W, Q, A, S, B, U> prepare(block: suspend (T, E, W, Q, A, S, B, U) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun <E, W, Q, A, S, B, U, C> prepare(block: suspend (T, E, W, Q, A, S, B, U, C) -> K) {
        prepareWrapper = FunctionWrapper.on(block, true)
    }

    fun accessRule(rule: (T, Context) -> Exception?) {
        val accessRuleAdapter: (T?, Context) -> Exception? = { parent, ctx ->
            if (parent != null) {
                rule(parent, ctx)
            } else {
                IllegalArgumentException("Unexpected null parent of kotlin property")
            }
        }
        this.accessRuleBlock = accessRuleAdapter
    }

    fun toKQLProperty(): PropertyDef.DataLoadedFunction<T, K, R> {
        block()
        requireNotNull(prepareWrapper)
        requireNotNull(dataLoader)

        return PropertyDef.DataLoadedFunction(
            name = name,
            description = description,
            accessRule = accessRuleBlock,
            deprecationReason = deprecationReason,
            isDeprecated = isDeprecated,
            inputValues = inputValues,
            returnType = explicitReturnType ?: returnType,
            prepare = prepareWrapper!!,
            loader = TimedAutoDispatcherDataLoaderFactory(
                // No upper bound for the wait: a level that takes longer than maxWaitInterval to resolve would be
                // split into several batches
                { TimedAutoDispatcherDataLoaderOptions(maxWaitInterval = null) },
                mapOf(),
                dataLoader!!,
            )
        )
    }

    override fun addInputValues(inputValues: Collection<InputValueDef<*>>) {
        this.inputValues.addAll(inputValues)
    }

    override fun setReturnType(type: KType) {
        explicitReturnType = type
    }
}
