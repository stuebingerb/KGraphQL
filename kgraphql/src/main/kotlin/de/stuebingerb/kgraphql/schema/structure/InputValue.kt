package de.stuebingerb.kgraphql.schema.structure

import de.stuebingerb.kgraphql.schema.introspection.__InputValue
import de.stuebingerb.kgraphql.schema.model.InputValueDef

class InputValue<T : Any>(
    valueDef: InputValueDef<T>,
    override val type: Type,
    override val defaultValue: String?
) : __InputValue {

    override val name: String = valueDef.name

    override val description: String? = valueDef.description

    override val isDeprecated: Boolean = valueDef.isDeprecated

    override val deprecationReason: String? = valueDef.deprecationReason

    val default: T? = valueDef.defaultValue

    val parameterName: String = valueDef.parameterName
}
