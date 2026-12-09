package de.stuebingerb.kgraphql.specification.validation

import de.stuebingerb.kgraphql.KGraphQL.Companion.schema
import de.stuebingerb.kgraphql.Specification
import de.stuebingerb.kgraphql.ValidationException
import de.stuebingerb.kgraphql.expectRequestError
import de.stuebingerb.kgraphql.specification.validation.SpecSchemas.Companion.baseSchema
import de.stuebingerb.kgraphql.specification.validation.SpecSchemas.Companion.withArguments
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@Specification("5.4 Arguments")
class ArgumentsValidationTest {

    @Specification("5.4.1 Argument Names")
    @Test
    fun `argument names must exist`() {
        val testedSchema = schema {
            baseSchema()
            withArguments()
        }

        // Example 141 - https://spec.graphql.org/September2026/#example-dfd15
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...argOnRequiredArg
                ...argOnOptional
              }
            }
            
            fragment argOnRequiredArg on Dog {
              doesKnowCommand(dogCommand: SIT)
            }

            fragment argOnOptional on Dog {
              isHouseTrained(atOtherHomes: true) @include(if: true)
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Counter Example 142 - https://spec.graphql.org/September2026/#example-d5639
        expectRequestError<ValidationException>("'doesKnowCommand' does support arguments: [dogCommand], found: [command]") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...invalidArgName
                  }
                }
                
                fragment invalidArgName on Dog {
                  doesKnowCommand(command: CLEAN_UP_HOUSE)
                }
            """.trimIndent()
            )
        }

        // Counter Example 143 - https://spec.graphql.org/September2026/#example-df41e
        expectRequestError<ValidationException>("Directive 'include' does support arguments: [if], found: [unless]") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...invalidArgName
                  }
                }

                fragment invalidArgName on Dog {
                  isHouseTrained(atOtherHomes: true) @include(unless: false)
                }
            """.trimIndent()
            )
        }

        // Example 144 is only the updated schema

        // Example 145 - https://spec.graphql.org/September2026/#example-bda7e
        testedSchema.executeBlocking(
            """
            {
              args: arguments {
                ...multipleArgs
              }
              reverseArgs: arguments {
                ...multipleArgsReverseOrder
              }
            }
            
            fragment multipleArgs on Arguments {
              multipleRequirements(x: 1, y: 2)
            }
            
            fragment multipleArgsReverseOrder on Arguments {
              multipleRequirements(y: 2, x: 1)
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"args":{"multipleRequirements":3},"reverseArgs":{"multipleRequirements":3}}}
        """.trimIndent()
    }

    @Specification("5.4.2 Argument Uniqueness")
    @Test
    fun `argument names must be unique`() {
        // no examples provided in the spec, argument name uniqueness is validated as part of
        // `additional tests outside the spec`; this test is kept for documentation purposes
    }

    @Specification("5.4.3 Required Arguments")
    @Test
    fun `required arguments must be provided`() {
        val testedSchema = schema {
            baseSchema()
            withArguments()
        }

        // Example 146 - https://spec.graphql.org/September2026/#example-503bd
        testedSchema.executeBlocking(
            """
            {
              goodBoolean: arguments {
                ...goodBooleanArg
              }
              goodNonNull: arguments {
                ...goodNonNullArg
              }
            }
            
            fragment goodBooleanArg on Arguments {
              booleanArgField(booleanArg: true)
            }
            
            fragment goodNonNullArg on Arguments {
              nonNullBooleanArgField(nonNullBooleanArg: true)
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"goodBoolean":{"booleanArgField":true},"goodNonNull":{"nonNullBooleanArgField":true}}}
        """.trimIndent()

        // Example 147 - https://spec.graphql.org/September2026/#example-1f1d2
        testedSchema.executeBlocking(
            """
            {
              arguments {
                ...goodBooleanArgDefault
              }
            }
            
            fragment goodBooleanArgDefault on Arguments {
              booleanArgField
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"arguments":{"booleanArgField":null}}}
        """.trimIndent()

        // Counter Example 148 - https://spec.graphql.org/September2026/#example-f12a1
        expectRequestError<ValidationException>("Missing value for non-nullable argument 'nonNullBooleanArg' on field 'nonNullBooleanArgField'") {
            testedSchema.executeBlocking(
                """
                {
                  arguments {
                    ...missingRequiredArg
                  }
                }
                
                fragment missingRequiredArg on Arguments {
                  nonNullBooleanArgField
                }
            """.trimIndent()
            )
        }

        // Counter Example 149 - https://spec.graphql.org/September2026/#example-0bc81
        expectRequestError<ValidationException>("Value for non-nullable argument 'nonNullBooleanArg' on field 'nonNullBooleanArgField' must not be null") {
            testedSchema.executeBlocking(
                """
                {
                  arguments {
                    ...missingRequiredArg
                  }
                }
                
                fragment missingRequiredArg on Arguments {
                  nonNullBooleanArgField(nonNullBooleanArg: null)
                }
            """.trimIndent()
            )
        }
    }

    @Test
    fun `additional tests outside the spec`() {
        val testedSchema = schema {
            baseSchema()
            query("nonNullBooleanArgFieldWithDefault") {
                resolver { nonNullBooleanArg: Boolean -> nonNullBooleanArg }.withArgs {
                    arg<Boolean> {
                        name = "nonNullBooleanArg"; defaultValue = true
                    }
                }
            }
        }

        expectRequestError<ValidationException>("Argument 'atOtherHomes' must be unique on field 'isHouseTrained'") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...duplicateArgs
                  }
                }

                fragment duplicateArgs on Dog {
                  isHouseTrained(atOtherHomes: true, atOtherHomes: true)
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Argument 'if' must be unique on directive 'include'") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...duplicateArgs
                  }
                }

                fragment duplicateArgs on Dog {
                  isHouseTrained(atOtherHomes: true) @include(if: true, if: false)
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Missing value for non-nullable argument 'if' on directive 'include'") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...missingArgs
                  }
                }

                fragment missingArgs on Dog {
                  isHouseTrained(atOtherHomes: true) @include
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Value for non-nullable argument 'if' on directive 'include' must not be null") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...missingArgs
                  }
                }

                fragment missingArgs on Dog {
                  isHouseTrained(atOtherHomes: true) @include(if: null)
                }
            """.trimIndent()
            )
        }

        // Default value for argument should allow omitting it
        testedSchema.executeBlocking(
            """
            {
              nonNullBooleanArgFieldWithDefault
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"nonNullBooleanArgFieldWithDefault":true}}
        """.trimIndent()

        // But if the argument is provided, it must not be null
        expectRequestError<ValidationException>("Value for non-nullable argument 'nonNullBooleanArg' on field 'nonNullBooleanArgFieldWithDefault' must not be null") {
            testedSchema.executeBlocking(
                """
                {
                  nonNullBooleanArgFieldWithDefault(nonNullBooleanArg: null)
                }
            """.trimIndent()
            )
        }
    }
}
