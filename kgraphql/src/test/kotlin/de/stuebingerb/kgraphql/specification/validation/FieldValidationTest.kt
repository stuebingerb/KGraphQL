package de.stuebingerb.kgraphql.specification.validation

import de.stuebingerb.kgraphql.KGraphQL
import de.stuebingerb.kgraphql.Specification
import de.stuebingerb.kgraphql.ValidationException
import de.stuebingerb.kgraphql.expectRequestError
import de.stuebingerb.kgraphql.specification.validation.SpecSchemas.Companion.baseSchema
import de.stuebingerb.kgraphql.specification.validation.SpecSchemas.Companion.baseSchemaWithCatOwner
import de.stuebingerb.kgraphql.specification.validation.SpecSchemas.Companion.withAdditionalRootTypes
import de.stuebingerb.kgraphql.specification.validation.SpecSchemas.Companion.withArguments
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@Specification("5.3 Fields")
class FieldValidationTest {

    @Specification("5.3.1 Field Selections")
    @Test
    fun `field selections must exist`() {
        val testedSchema = KGraphQL.schema { baseSchema() }

        // Counter Example 123 - https://spec.graphql.org/September2026/#example-48706
        expectRequestError<ValidationException>("Property 'meowVolume' on 'Dog' does not exist") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...fieldNotDefined
                  }
                }
                
                fragment fieldNotDefined on Dog {
                  meowVolume
                }
            """.trimIndent()
            )
        }

        // Counter Example 123 - https://spec.graphql.org/September2026/#example-48706
        expectRequestError<ValidationException>("Property 'kawVolume' on 'Dog' does not exist") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...aliasedLyingFieldTargetNotDefined
                  }
                }
                
                fragment aliasedLyingFieldTargetNotDefined on Dog {
                  barkVolume: kawVolume
                }
            """.trimIndent()
            )
        }

        // Example 124 - https://spec.graphql.org/September2026/#example-d34e0
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...interfaceFieldSelection
              }
            }

            fragment interfaceFieldSelection on Pet {
              name
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Counter Example 125 - https://spec.graphql.org/September2026/#example-e3eef
        expectRequestError<ValidationException>("Property 'nickname' on 'Pet' does not exist") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...definedOnImplementersButNotInterface
                  }
                }
                
                fragment definedOnImplementersButNotInterface on Pet {
                  nickname
                }
            """.trimIndent()
            )
        }

        // Example 126 - https://spec.graphql.org/September2026/#example-245fa
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...inDirectFieldSelectionOnUnion
              }
            }

            fragment inDirectFieldSelectionOnUnion on CatOrDog {
              __typename
              ... on Pet {
                name
              }
              ... on Dog {
                barkVolume
              }
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Counter Example 127 - https://spec.graphql.org/September2026/#example-252ad
        expectRequestError<ValidationException>("Field 'name' cannot be selected on union type 'CatOrDog'") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...directFieldSelectionOnUnion
                  }
                }
                
                fragment directFieldSelectionOnUnion on CatOrDog {
                  name
                  barkVolume
                }
            """.trimIndent()
            )
        }
    }

    @Specification("5.3.2 Field Selection Merging")
    @Test
    fun `field selection merge must be possible`() {
        val testedSchema = KGraphQL.schema { baseSchema() }

        // Example 128 - https://spec.graphql.org/September2026/#example-4e10c
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...mergeIdenticalFields
              }
            }

            fragment mergeIdenticalFields on Dog {
              name
              name
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Example 128 - https://spec.graphql.org/September2026/#example-4e10c
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...mergeIdenticalAliasesAndFields
              }
            }

            fragment mergeIdenticalAliasesAndFields on Dog {
              otherName: name
              otherName: name
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Counter Example 129 - https://spec.graphql.org/September2026/#example-a2230
        expectRequestError<ValidationException>("Fields 'name' must have the same response shape") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...conflictingBecauseAlias
                  }
                }

                fragment conflictingBecauseAlias on Dog {
                  name: nickname
                  name
                }
            """.trimIndent()
            )
        }

        // Example 130 - https://spec.graphql.org/September2026/#example-b6369
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...mergeIdenticalFieldsWithIdenticalArgs
              }
            }

            fragment mergeIdenticalFieldsWithIdenticalArgs on Dog {
              doesKnowCommand(dogCommand: SIT)
              doesKnowCommand(dogCommand: SIT)
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Example 130 - https://spec.graphql.org/September2026/#example-b6369
        testedSchema.executeBlocking(
            """
            query (${'$'}dogCommand: DogCommand!) {
              dog {
                ...mergeIdenticalFieldsWithIdenticalValues
              }
            }

            fragment mergeIdenticalFieldsWithIdenticalValues on Dog {
              doesKnowCommand(dogCommand: ${'$'}dogCommand)
              doesKnowCommand(dogCommand: ${'$'}dogCommand)
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Counter Example 131 - https://spec.graphql.org/September2026/#example-00fbf
        expectRequestError<ValidationException>("Fields 'doesKnowCommand' must have the same arguments") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...conflictingArgsOnValues
                  }
                }

                fragment conflictingArgsOnValues on Dog {
                  doesKnowCommand(dogCommand: SIT)
                  doesKnowCommand(dogCommand: HEEL)
                }
            """.trimIndent()
            )
        }

        // Counter Example 131 - https://spec.graphql.org/September2026/#example-00fbf
        expectRequestError<ValidationException>("Fields 'doesKnowCommand' must have the same arguments") {
            testedSchema.executeBlocking(
                """
                query (${'$'}dogCommand: DogCommand!) {
                  dog {
                    ...conflictingArgsValueAndVar
                  }
                }

                fragment conflictingArgsValueAndVar on Dog {
                  doesKnowCommand(dogCommand: SIT)
                  doesKnowCommand(dogCommand: ${'$'}dogCommand)
                }
            """.trimIndent()
            )
        }

        // Counter Example 131 - https://spec.graphql.org/September2026/#example-00fbf
        expectRequestError<ValidationException>("Fields 'doesKnowCommand' must have the same arguments") {
            testedSchema.executeBlocking(
                """
                query (${'$'}varOne: DogCommand!, ${'$'}varTwo: DogCommand!) {
                  dog {
                    ...conflictingArgsWithVars
                  }
                }

                fragment conflictingArgsWithVars on Dog {
                  doesKnowCommand(dogCommand: ${'$'}varOne)
                  doesKnowCommand(dogCommand: ${'$'}varTwo)
                }
            """.trimIndent()
            )
        }

        // Counter Example 131 - https://spec.graphql.org/September2026/#example-00fbf
        expectRequestError<ValidationException>("Missing value for non-nullable argument 'dogCommand' on the field 'doesKnowCommand'") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...differingArgs
                  }
                }
                
                fragment differingArgs on Dog {
                  doesKnowCommand(dogCommand: SIT)
                  doesKnowCommand
                }
            """.trimIndent()
            )
        }

        // Example 132 - https://spec.graphql.org/September2026/#example-a8406
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...safeDifferingFields
              }
            }

            fragment safeDifferingFields on Pet {
              ... on Dog {
                volume: barkVolume
              }
              ... on Cat {
                volume: meowVolume
              }
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Example 132 - https://spec.graphql.org/September2026/#example-a8406
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...safeDifferingArgs
              }
            }

            fragment safeDifferingArgs on Pet {
              ... on Dog {
                doesKnowCommand(dogCommand: SIT)
              }
              ... on Cat {
                doesKnowCommand(catCommand: JUMP)
              }
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Counter Example 133 - https://spec.graphql.org/September2026/#example-54e3d
        expectRequestError<ValidationException>("Fields 'someValue' must have the same response shape") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...conflictingDifferingResponses
                  }
                }

                fragment conflictingDifferingResponses on Pet {
                  ... on Dog {
                    someValue: nickname
                  }
                  ... on Cat {
                    someValue: meowVolume
                  }
                }
            """.trimIndent()
            )
        }
    }

    @Specification("5.3.3 Leaf Field Selections")
    @Test
    fun `field selections must not exist on leaf fields`() {
        val testedSchema = KGraphQL.schema {
            baseSchema()
            withAdditionalRootTypes()
        }

        // Example 134 - https://spec.graphql.org/September2026/#example-e23c5
        testedSchema.executeBlocking(
            """
            {
              dog {
                ...scalarSelection
              }
            }

            fragment scalarSelection on Dog {
              barkVolume
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        // Counter Example 135 - https://spec.graphql.org/September2026/#example-13b69
        expectRequestError<ValidationException>("Selection set is not allowed on property 'barkVolume' of kind 'SCALAR'") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...scalarSelectionsNotAllowedOnInt
                  }
                }
                
                fragment scalarSelectionsNotAllowedOnInt on Dog {
                  barkVolume {
                    sinceWhen
                  }
                }
            """.trimIndent()
            )
        }

        // Counter Example 136 - https://spec.graphql.org/September2026/#example-bbf96
        expectRequestError<ValidationException>("Selection set is not allowed on property 'barkVolume' of kind 'SCALAR'") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...scalarEmptySelectionsNotAllowedOnInt
                  }
                }
                
                fragment scalarEmptySelectionsNotAllowedOnInt on Dog {
                  barkVolume {}
                }
            """.trimIndent()
            )
        }

        // Counter Example 138 - https://spec.graphql.org/September2026/#example-d68ee
        expectRequestError<ValidationException>("Missing selection set on property 'human' of type 'Human'") {
            testedSchema.executeBlocking(
                """
                query directQueryOnObjectWithoutSubFields {
                  human
                }
            """.trimIndent()
            )
        }

        // Counter Example 138 - https://spec.graphql.org/September2026/#example-d68ee
        expectRequestError<ValidationException>("Missing selection set on property 'pet' of type 'Pet'") {
            testedSchema.executeBlocking(
                """
                query directQueryOnInterfaceWithoutSubFields {
                  pet
                }
            """.trimIndent()
            )
        }

        // Counter Example 138 - https://spec.graphql.org/September2026/#example-d68ee
        expectRequestError<ValidationException>("Missing selection set on property 'catOrDog' of type 'CatOrDog'") {
            testedSchema.executeBlocking(
                """
                query directQueryOnUnionWithoutSubFields {
                  catOrDog
                }
            """.trimIndent()
            )
        }

        // Example 139 - https://spec.graphql.org/September2026/#example-1623a
        testedSchema.executeBlocking(
            """
            query directQueryOnObjectWithSubFields {
              human {
                name
              }
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"human":null}}
        """.trimIndent()

        // Example 140 - https://spec.graphql.org/September2026/#example-992f8
        testedSchema.executeBlocking(
            """
            query directQueryOnObjectWithEmptySelection {
              human {}
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"human":null}}
        """.trimIndent()
    }

    @Test
    fun `additional tests outside the spec`() {
        data class Person(val firstName: String, val lastName: String)
        val testedSchema = KGraphQL.schema {
            baseSchemaWithCatOwner()
            withAdditionalRootTypes()
            withArguments()
            type<Person>()
            query("person") {
                resolver { -> Person("John", "Doe") }
            }
        }

        testedSchema.executeBlocking(
            """
            {
              human { ...F }
            }
            fragment F on Human {
              pets {}
              pets {}
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"human":null}}
        """.trimIndent()

        expectRequestError<ValidationException>("Fields 'owner' must have the same response shape") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    ...F
                  }
                }

                fragment F on Dog {
                  owner { value: name }
                  owner { value: pets { name } }
                }
            """.trimIndent()
            )
        }

        // Order of arguments should not matter
        testedSchema.executeBlocking(
            """
            {
              ...F
            }

            fragment F on Query {
              findDog(searchBy: {name: "Fido", owner: "Ann"}) {name}
              findDog(searchBy: {owner: "Ann", name: "Fido"}) {name}
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"findDog":null}}
        """.trimIndent()

        expectRequestError<ValidationException>("Fields 'findDog' must have the same arguments") {
            testedSchema.executeBlocking(
                """
                {
                  ...F
                }
    
                fragment F on Query {
                  findDog(searchBy: {name: "Fido"}) {name}
                  findDog(searchBy: {owner: "Fido"}) {name}
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Fields 'multipleRequirements' must have the same arguments") {
            testedSchema.executeBlocking(
                """
                {
                  arguments {
                    ...F
                  }
                }
    
                fragment F on Arguments {
                  multipleRequirements(x: 1, y: 2)
                  multipleRequirements(y: 1, x: 2)
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Fields 'firstName' refer to different properties: [lastName,firstName]") {
            testedSchema.executeBlocking(
                """
                {
                  person {
                    firstName: lastName
                    firstName
                  }
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Fields 'name' refer to different properties: [firstName,lastName]") {
            testedSchema.executeBlocking(
                """
                {
                  person {
                    ...conflictingBecauseAlias
                  }
                }

                fragment conflictingBecauseAlias on Person {
                  name: firstName
                  name: lastName
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Fields 'doesKnowCommand' must have the same arguments") {
            testedSchema.executeBlocking(
                """
                {
                  dog { doesKnowCommand(dogCommand: SIT) }
                  dog { doesKnowCommand(dogCommand: HEEL) }
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Fields 'name' must have the same response shape") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    name: nickname
                    name
                  }
                }
            """.trimIndent()
            )
        }

        expectRequestError<ValidationException>("Fields 'dog' must have the same response shape") {
            testedSchema.executeBlocking(
                """
                {
                  dog {
                    name
                  }
                  dog {
                    name: nickname
                  }
                }
            """.trimIndent()
            )
        }

        // Shows that only comparing adjacent fields is not enough, unfortunately
        expectRequestError<ValidationException>("Fields 'result' must have the same arguments") {
            testedSchema.executeBlocking(
                """
                {
                  pet {
                    ... on Dog { result: doesKnowCommand(dogCommand: SIT) } 
                    ... on Cat { result: doesKnowCommand(catCommand: JUMP) } 
                    ... on Dog { result: doesKnowCommand(dogCommand: HEEL) } 
                  }
                }
            """.trimIndent()
            )
        }

        testedSchema.executeBlocking(
            """
            {
              human {
                pets {
                  ... on Dog {
                    value: barkVolume
                  }
                  ... on Cat {
                    value: meowVolume
                  }
                }
              }
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"human":null}}
        """.trimIndent()

        testedSchema.executeBlocking(
            """
            {
              dog {
                __typename
                ... on Pet {
                  __typename
                }
              }
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"dog":null}}
        """.trimIndent()

        testedSchema.executeBlocking(
            """
            {
              pet {
                ... on Dog { owner { label: name } }
                ... on Cat { owner { label: __typename } }
              }
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"pet":null}}
        """.trimIndent()

        testedSchema.executeBlocking(
            """
            {
              human {
                pets {
                  ... on Dog { value: barkVolume }
                  ... on Cat { value: meowVolume }
                }
                pets {
                  ... on Dog { value: barkVolume }
                  ... on Cat { value: meowVolume }
                }
              }
            }
        """.trimIndent()
        ) shouldBe """
            {"data":{"human":null}}
        """.trimIndent()
    }
}
