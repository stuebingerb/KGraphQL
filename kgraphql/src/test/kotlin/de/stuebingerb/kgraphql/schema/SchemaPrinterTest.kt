package de.stuebingerb.kgraphql.schema

import de.stuebingerb.kgraphql.KGraphQL
import de.stuebingerb.kgraphql.integration.InputObjectTest
import de.stuebingerb.kgraphql.integration.InputObjectTest.PostElement
import de.stuebingerb.kgraphql.request.Parser
import de.stuebingerb.kgraphql.specification.typesystem.InputObjectsSpecificationTest
import de.stuebingerb.kgraphql.specification.typesystem.ScalarsSpecificationTest.Sho
import de.stuebingerb.kgraphql.specification.validation.SpecSchemas
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random
import kotlin.reflect.typeOf

class SchemaPrinterTest {

    data class Author(val name: String, val books: List<Book>)
    data class Book(val title: String?, val author: Author)
    data class Scenario(val author: String, val content: String)
    data class InputObject(val id: Int, val stringInput: String, val intInput: Int, val optional: String?)
    data class TestObject(val name: String)
    enum class TestEnum {
        TYPE1, TYPE2
    }

    data class DeprecatedObject(
        val old: String,
        val new: String
    )

    interface BaseInterface {
        val base: String
    }

    interface SimpleInterface : BaseInterface {
        val simple: String
    }

    interface OtherInterface {
        val other1: String?
        val other2: List<String?>?
    }

    data class Simple(override val base: String, override val simple: String, val extra: String) : SimpleInterface
    data class Complex(
        override val base: String,
        override val other1: String?,
        override val other2: List<String?>?,
        val extra: Int
    ) : BaseInterface, OtherInterface

    data class NestedLists(
        val nested1: List<List<String?>>,
        val nested2: List<List<List<List<List<String>?>>?>>,
        val nested3: List<List<List<List<List<List<List<String?>>?>>>>>?
    )

    @Test
    fun `schema with types should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            type<Book>()
            type<Author>()
        }

        SchemaPrinter().print(schema) shouldBe """
            type Author {
              books: [Book!]!
              name: String!
            }

            type Book {
              author: Author!
              title: String
            }
            
            type Query {
              dummy: String!
            }

        """.trimIndent()
    }

    @Test
    fun `schema with nested lists should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            type<NestedLists>()
        }

        SchemaPrinter().print(schema) shouldBe """
            type NestedLists {
              nested1: [[String]!]!
              nested2: [[[[[String!]]!]]!]!
              nested3: [[[[[[[String]!]]!]!]!]!]
            }
            
            type Query {
              dummy: String!
            }

        """.trimIndent()
    }

    @Test
    fun `schema with union types should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("scenario") {
                resolver { -> Scenario("Gamil Kalus", "TOO LONG") }
            }

            val linked = unionType("Linked") {
                type<Author>()
                type<Scenario>()
            }

            type<Scenario> {
                unionProperty("pdf") {
                    returnType = linked
                    description = "link to pdf representation of scenario"
                    resolver { scenario: Scenario ->
                        if (scenario.author.startsWith("Gamil")) {
                            Scenario("gambino", "nope")
                        } else {
                            Author("Chance", emptyList())
                        }
                    }
                }
                unionProperty("nullablePdf") {
                    returnType = linked
                    nullable = true
                    description = "link to pdf representation of scenario"
                    resolver { null }
                }
            }
        }

        SchemaPrinter().print(schema) shouldBe """
            type Author {
              books: [Book!]!
              name: String!
            }
            
            type Book {
              author: Author!
              title: String
            }

            type Query {
              scenario: Scenario!
            }

            type Scenario {
              author: String!
              content: String!
              nullablePdf: Linked
              pdf: Linked!
            }
            
            union Linked = Author | Scenario
            
        """.trimIndent()
    }

    sealed class Child
    data class Child1(val one: String) : Child()
    data class Child2(val two: String?) : Child()

    @Test
    fun `schema with union types out of sealed classes should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("child") {
                resolver<Child> { Child1("one") }
            }
            query("childs") {
                resolver<List<Child>> { listOf(Child2("one")) }
            }
            query("nullchilds") {
                resolver<List<Child?>?> { null }
            }
        }

        SchemaPrinter().print(schema) shouldBe """
            type Child1 {
              one: String!
            }
            
            type Child2 {
              two: String
            }
            
            type Query {
              child: Child!
              childs: [Child!]!
              nullchilds: [Child]
            }
            
            union Child = Child1 | Child2
            
        """.trimIndent()
    }

    @Test
    fun `schema with interfaces should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            type<Simple>()
            type<Complex>()
            type<BaseInterface>()
            type<SimpleInterface>()
            type<OtherInterface>()
        }

        SchemaPrinter().print(schema) shouldBe """
            type Complex implements BaseInterface & OtherInterface {
              base: String!
              extra: Int!
              other1: String
              other2: [String]
            }
            
            type Query {
              dummy: String!
            }
            
            type Simple implements BaseInterface & SimpleInterface {
              base: String!
              extra: String!
              simple: String!
            }
            
            interface BaseInterface {
              base: String!
            }
            
            interface OtherInterface {
              other1: String
              other2: [String]
            }
            
            interface SimpleInterface implements BaseInterface {
              base: String!
              simple: String!
            }
            
        """.trimIndent()
    }

    @Test
    fun `schema with input types should be printed as expected`() {
        data class OneOfSubInput(val b: String)
        data class OneOfInput(val a: Int?, val b: OneOfSubInput?)

        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            mutation("add") {
                resolver { input: TestObject -> input }
            }
            inputType<OneOfInput> {
                isOneOf = true
            }
        }

        val sdl = SchemaPrinter().print(schema)

        sdl shouldBe """
            type Mutation {
              add(input: TestObjectInput!): TestObject!
            }
            
            type Query {
              dummy: String!
            }
            
            type TestObject {
              name: String!
            }
            
            input OneOfInput @oneOf {
              a: Int
              b: OneOfSubInput
            }
            
            input OneOfSubInput {
              b: String!
            }
            
            input TestObjectInput {
              name: String!
            }
            
        """.trimIndent()

        // SDL should also be valid according to our own parser (i.e. not throw an exception)
        shouldNotThrowAny {
            Parser(sdl).parseDocument()
        }
    }

    @Test
    fun `schema with custom scalars should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            stringScalar<UUID> {
                deserialize = UUID::fromString
                serialize = UUID::toString
                specifiedByURL = "https://tools.ietf.org/html/rfc4122"
            }
            stringScalar<LocalDate> {
                deserialize = LocalDate::parse
                serialize = LocalDate::toString
            }
        }

        val sdl = SchemaPrinter().print(schema)

        sdl shouldBe """
            scalar LocalDate
            
            scalar UUID @specifiedBy(url: "https://tools.ietf.org/html/rfc4122")
            
            type Query {
              dummy: String!
            }
            
        """.trimIndent()

        // SDL should also be valid according to our own parser (i.e. not throw an exception)
        shouldNotThrowAny {
            Parser(sdl).parseDocument()
        }
    }

    @Test
    fun `schema with custom type extensions should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            type<TestObject> {
                property("addedProperty") {
                    resolver { _ -> "added" }
                }
            }
        }

        SchemaPrinter().print(schema) shouldBe """
            type Query {
              dummy: String!
            }
            
            type TestObject {
              addedProperty: String!
              name: String!
            }
            
        """.trimIndent()
    }

    @Test
    fun `schema with queries should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("getString") {
                resolver { -> "foo" }
            }
            query("randomString") {
                resolver { possibleReturns: List<String> -> possibleReturns.random() }
            }
            query("randomInt") {
                resolver { min: Int, max: Int? -> Random.nextInt(min, max ?: Integer.MAX_VALUE) }
            }
            query("getNullString") {
                resolver<String?> { null }
            }
            query("getObject") {
                resolver { nullObject: Boolean ->
                    if (nullObject) {
                        null
                    } else {
                        TestObject("foo")
                    }
                }
            }
        }

        SchemaPrinter().print(schema) shouldBe """
            type Query {
              getNullString: String
              getObject(nullObject: Boolean!): TestObject
              getString: String!
              randomInt(max: Int, min: Int!): Int!
              randomString(possibleReturns: [String!]!): String!
            }
            
            type TestObject {
              name: String!
            }
            
        """.trimIndent()
    }

    @Test
    fun `schema with mutations should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            mutation("addString") {
                resolver { string: String -> string }
            }
            mutation("addFloat") {
                // Float is Kotlin Double
                resolver { float: Double -> float }
            }
        }

        SchemaPrinter().print(schema) shouldBe """
            type Mutation {
              addFloat(float: Float!): Float!
              addString(string: String!): String!
            }
            
            type Query {
              dummy: String!
            }
            
        """.trimIndent()
    }

    @Test
    fun `schema with enums should be printed as expected`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            enum<TestEnum>()
        }

        SchemaPrinter().print(schema) shouldBe """
            type Query {
              dummy: String!
            }
            
            enum TestEnum {
              TYPE1
              TYPE2
            }

        """.trimIndent()
    }

    @Test
    fun `schema with default values should be printed as expected`() {
        data class SearchOptions(val limit: Int, val offset: Int)
        data class AccountId(val value: String)
        data class PetCopy(val pet: SpecSchemas.PetInput)
        data class PrivateInput(private val limit: Int)
        data class NonDataClassParent(val child: InputObjectsSpecificationTest.NonDataClass)

        val schema = KGraphQL.schema {
            stringScalar<UUID> {
                deserialize = { uuid: String -> UUID.fromString(uuid) }
                serialize = UUID::toString
            }
            stringScalar<AccountId> {
                serialize = { it.value }
                deserialize = ::AccountId
            }
            shortScalar<Sho> {
                deserialize = ::Sho
                serialize = { (short) -> short }
            }
            inputType<SpecSchemas.PetInput> {
                SpecSchemas.CatInput::class.configure {
                    name = "cat"
                }
                SpecSchemas.DogInput::class.configure {
                    name = "dog"
                }
            }
            inputType<SpecSchemas.CatInput> {
                name = "RenamedCatInput"
            }
            inputType<SearchOptions> {
                name = "SearchOptionsInput"
                property(SearchOptions::offset) {
                    name = "startAt"
                }
            }
            query("account") {
                resolver { id: AccountId -> id.value }.withArgs {
                    arg<AccountId> { name = "id"; defaultValue = AccountId("acct-42") }
                }
            }
            query("getStringWithDefault") {
                resolver { type: TestEnum, string: String -> type.name + string }.withArgs {
                    arg<TestEnum> { name = "type"; defaultValue = TestEnum.TYPE1 }
                }
            }
            query("getStringsForTypes") {
                resolver { types: List<TestEnum>? -> types.orEmpty().map { it.name } }.withArgs {
                    arg(List::class, typeOf<List<TestEnum>?>()) {
                        name = "types"; defaultValue = listOf(TestEnum.TYPE1, TestEnum.TYPE2)
                    }
                }
            }
            query("randomString") {
                resolver { seed: UUID -> seed.toString() }.withArgs {
                    arg<UUID> { name = "seed"; defaultValue = UUID.fromString("00000000-0000-0000-0000-000000000000") }
                }
            }
            query("joinStrings") {
                resolver { strings: List<String?> -> strings.joinToString(",") }.withArgs {
                    arg<List<String?>> { name = "strings"; defaultValue = listOf("Hello", "World!", null) }
                }
            }
            query("searchStrings") {
                resolver { query: String, options: SearchOptions -> emptyList<String>() }.withArgs {
                    arg<SearchOptions> { name = "options"; defaultValue = SearchOptions(10, 0) }
                }
            }
            query("short") {
                resolver { sho: Sho -> sho.toString() }.withArgs {
                    arg<Sho> { name = "sho"; defaultValue = Sho(42) }
                }
            }
            query("nonDataClass") {
                resolver { input: InputObjectsSpecificationTest.NonDataClass -> "${input.param2}.${input.param3}" }.withArgs {
                    // param1 is not a member property, so it cannot be obtained during schema compilation. Therefore,
                    // we are unable to print a default value in the SDL. This is included here for documentation purposes.
                    arg<InputObjectsSpecificationTest.NonDataClass> {
                        name = "input"
                        defaultValue = InputObjectsSpecificationTest.NonDataClass(param1 = "default", param3 = true)
                    }
                }
            }
            query("nonDataClassList") {
                resolver { values: List<InputObjectsSpecificationTest.NonDataClass> -> values.size }.withArgs {
                    arg<List<InputObjectsSpecificationTest.NonDataClass>> {
                        name = "values"
                        defaultValue = listOf(InputObjectsSpecificationTest.NonDataClass(param1 = "default", param3 = true))
                    }
                }
            }
            query("nonDataClassWithParent") {
                resolver { input: NonDataClassParent -> input.child.param3.toString() }.withArgs {
                    arg<NonDataClassParent> {
                        name = "input"
                        defaultValue = NonDataClassParent(InputObjectsSpecificationTest.NonDataClass(param1 = "default", param3 = true))
                    }
                }
            }
            query("privateInput") {
                resolver { input: PrivateInput -> input.toString() }.withArgs {
                    arg<PrivateInput> {
                        name = "input"
                        defaultValue = PrivateInput(42)
                    }
                }
            }
            mutation("addStringWithDefault") {
                resolver { prefix: String, string: String, suffix: String?, other: String? -> prefix + string + suffix }.withArgs {
                    arg<String> { name = "prefix"; defaultValue = "_" }
                    arg(String::class, typeOf<String?>()) { name = "suffix"; defaultValue = null }
                    arg<String> { name = "other"; defaultValue = "\"before\u0007after\"" }
                }
            }
            mutation("addPet") {
                resolver<SpecSchemas.Pet?, SpecSchemas.PetInput> { pet: SpecSchemas.PetInput -> null }.withArgs {
                    arg<SpecSchemas.PetInput> {
                        name = "pet"
                        defaultValue = SpecSchemas.CatInput(name = "Brontie", nickname = null, meowVolume = null)
                    }
                }
            }
            mutation("copyPet") {
                resolver<SpecSchemas.Pet?, PetCopy> { pet: PetCopy -> null }.withArgs {
                    arg<PetCopy> {
                        name = "pet"
                        defaultValue = PetCopy(SpecSchemas.DogInput(name = "Fido", nickname = null, barkVolume = 100))
                    }
                }
            }
            mutation("addPost") {
                resolver { input: List<PostElement> -> input.toString() }.withArgs {
                    arg<List<PostElement>> {
                        name = "input"
                        defaultValue = listOf(
                            InputObjectTest.Paragraph(text = "My First Post"),
                            InputObjectTest.BlockQuote(
                                text = "This is a nice post",
                                attribution = "Someone",
                                attributionUrl = null
                            )
                        )
                    }
                }
            }
        }

        val sdl = SchemaPrinter().print(schema)

        sdl shouldBe """
            scalar AccountId

            scalar Sho
            
            scalar UUID
            
            type Mutation {
              addPet(pet: PetInput! = {cat: {name: "Brontie"}}): Pet
              addPost(input: [PostElementInput!]! = [{paragraph: {text: "My First Post"}}, {blockquote: {attribution: "Someone", text: "This is a nice post"}}]): String!
              addStringWithDefault(other: String! = "\"before\u0007after\"", prefix: String! = "_", string: String!, suffix: String): String!
              copyPet(pet: PetCopyInput! = {pet: {dog: {barkVolume: 100, name: "Fido"}}}): Pet
            }
            
            type Query {
              account(id: AccountId! = "acct-42"): String!
              getStringsForTypes(types: [TestEnum!] = [TYPE1, TYPE2]): [String!]!
              getStringWithDefault(string: String!, type: TestEnum! = TYPE1): String!
              joinStrings(strings: [String]! = ["Hello", "World!", null]): String!
              nonDataClass(input: NonDataClassInput!): String!
              nonDataClassList(values: [NonDataClassInput!]!): Int!
              nonDataClassWithParent(input: NonDataClassParentInput!): String!
              privateInput(input: PrivateInput! = {limit: 42}): String!
              randomString(seed: UUID! = "00000000-0000-0000-0000-000000000000"): String!
              searchStrings(options: SearchOptionsInput! = {limit: 10, startAt: 0}, query: String!): [String!]!
              short(sho: Sho! = 42): String!
            }
            
            interface Pet {
              name: String!
            }
            
            enum TestEnum {
              TYPE1
              TYPE2
            }
            
            input BlockQuoteInput {
              attribution: String
              attributionUrl: String
              text: String!
            }
            
            input DogInput {
              barkVolume: Int
              name: String!
              nickname: String
            }
            
            input GalleryInput {
              attribution: String
              caption: String
              imageUrls: [String!]!
            }
            
            input NonDataClassInput {
              param1: String!
              param3: Boolean
            }
            
            input NonDataClassParentInput {
              child: NonDataClassInput!
            }
            
            input ParagraphInput {
              text: String!
            }
            
            input PetCopyInput {
              pet: PetInput!
            }
            
            input PetInput @oneOf {
              cat: RenamedCatInput
              dog: DogInput
            }
            
            input PostElementInput @oneOf {
              blockquote: BlockQuoteInput
              gallery: GalleryInput
              paragraph: ParagraphInput
            }
            
            input PrivateInput {
              limit: Int!
            }
            
            input RenamedCatInput {
              meowVolume: Int
              name: String!
              nickname: String
            }
            
            input SearchOptionsInput {
              limit: Int!
              startAt: Int!
            }

        """.trimIndent()

        // SDL should also be valid according to our own parser (i.e. not throw an exception)
        shouldNotThrowAny {
            Parser(sdl).parseDocument()
        }
    }

    private class SelfReferencingLink(var next: SelfReferencingLink? = null)
    private class MutualCycleA(var b: MutualCycleB? = null)
    private class MutualCycleB(var a: MutualCycleA? = null)
    private data class SharedDefaultChild(val value: String)
    private data class SharedDefaultParent(
        val left: SharedDefaultChild,
        val right: SharedDefaultChild
    )

    @Test
    fun `self-referencing default should be omitted from SDL`() {
        // SelfReferencingLink references itself, leading to an infinite recursion when trying to print the
        // default value in the SDL; it should therefore be omitted
        val link = SelfReferencingLink().also { it.next = it }

        val schema = KGraphQL.schema {
            query("selfCycle") {
                resolver { value: SelfReferencingLink -> value.next === value }.withArgs {
                    arg<SelfReferencingLink> { name = "value"; defaultValue = link }
                }
            }
        }

        schema.printSchema() shouldBe """
            type Query {
              selfCycle(value: SelfReferencingLinkInput!): Boolean!
            }

            input SelfReferencingLinkInput {
              next: SelfReferencingLinkInput
            }

        """.trimIndent()

        // During runtime, the default value should still be applied
        schema.executeBlocking("query { selfCycle }") shouldBe
            """{"data":{"selfCycle":true}}"""
    }

    @Test
    fun `mutually referencing defaults should be omitted from SDL`() {
        // a and b reference each other, leading to an infinite recursion when trying to print the default value
        // in the SDL; it should therefore be omitted
        val a = MutualCycleA()
        val b = MutualCycleB()
        a.b = b
        b.a = a

        val schema = KGraphQL.schema {
            query("mutualCycle") {
                resolver { value: MutualCycleA -> value.b?.a === value }.withArgs {
                    arg<MutualCycleA> { name = "value"; defaultValue = a }
                }
            }
        }

        schema.printSchema() shouldBe """
            type Query {
              mutualCycle(value: MutualCycleAInput!): Boolean!
            }

            input MutualCycleAInput {
              b: MutualCycleBInput
            }

            input MutualCycleBInput {
              a: MutualCycleAInput
            }

        """.trimIndent()

        // During runtime, the default value should still be applied
        schema.executeBlocking("query { mutualCycle }") shouldBe
            """{"data":{"mutualCycle":true}}"""
    }

    @Test
    fun `acyclic default with a shared child should print both references`() {
        val child = SharedDefaultChild("shared")
        val parent = SharedDefaultParent(left = child, right = child)

        val schema = KGraphQL.schema {
            query("sharedDefault") {
                resolver { value: SharedDefaultParent -> value.left === value.right }.withArgs {
                    arg<SharedDefaultParent> { name = "value"; defaultValue = parent }
                }
            }
        }

        schema.printSchema() shouldBe """
            type Query {
              sharedDefault(value: SharedDefaultParentInput! = {left: {value: "shared"}, right: {value: "shared"}}): Boolean!
            }

            input SharedDefaultChildInput {
              value: String!
            }

            input SharedDefaultParentInput {
              left: SharedDefaultChildInput!
              right: SharedDefaultChildInput!
            }

        """.trimIndent()

        schema.executeBlocking("query { sharedDefault }") shouldBe
            """{"data":{"sharedDefault":true}}"""
    }

    @Test
    fun `schema with deprecations should be printed as expected`() {
        val schema = KGraphQL.schema {
            type<DeprecatedObject> {
                property(DeprecatedObject::old) {
                    deprecate("deprecated old value")
                }
            }
            enum<TestEnum> {
                value(TestEnum.TYPE2) {
                    deprecate("deprecated enum value")
                }
            }
            mutation("doStuff") {
                resolver { inputObject: InputObject -> inputObject.id }
            }
            inputType<InputObject> {
                InputObject::optional.configure {
                    deprecate("deprecated old input value")
                }
            }
            query("data") {
                @Suppress("unused")
                resolver { oldOptional: String?, new: String -> "" }.withArgs {
                    arg(String::class, typeOf<String?>()) {
                        name = "oldOptional"; defaultValue = ""; deprecate("deprecated arg")
                    }
                    arg<String> { name = "new" }
                }
            }
        }

        val sdl = SchemaPrinter().print(schema)

        sdl shouldBe """
            type DeprecatedObject {
              new: String!
              old: String! @deprecated(reason: "deprecated old value")
            }
            
            type Mutation {
              doStuff(inputObject: InputObject!): Int!
            }
            
            type Query {
              data(
                new: String!
                oldOptional: String = "" @deprecated(reason: "deprecated arg")
              ): String!
            }
            
            enum TestEnum {
              TYPE1
              TYPE2 @deprecated(reason: "deprecated enum value")
            }
            
            input InputObject {
              id: Int!
              intInput: Int!
              optional: String @deprecated(reason: "deprecated old input value")
              stringInput: String!
            }
            
        """.trimIndent()

        // SDL should also be valid according to our own parser (i.e. not throw an exception)
        shouldNotThrowAny {
            Parser(sdl).parseDocument()
        }
    }

    @Test
    fun `schema with descriptions should be printed as expected if descriptions are included`() {
        val schema = KGraphQL.schema {
            description = "Description for tested schema"
            extendedScalars()
            type<TestObject> {
                description = "Description for query object"
                property(TestObject::name) {
                    description = "This is the name"
                }
                property("NAME") {
                    description = "This is the original \"name\" but in uppercase; backslash \\ for funzies"
                    resolver { testObject: TestObject -> testObject.name.uppercase() }
                }
            }
            inputType<TestObject> {
                name = "TestObjectInput"
                description = "Description for input object\nMulti-line works as well"
            }
            enum<TestEnum> {
                value(TestEnum.TYPE1) {
                    description = "Enum value description"
                }
            }
            query("getObject") {
                description = "Get a test object"
                resolver { name: String -> TestObject(name) }.withArgs {
                    arg<String> { name = "name"; description = "The desired name" }
                }
            }
            mutation("addObject") {
                description = """
                    Add a test object
                    With some multi-line description
                    (& special characters like " and \n)
                """.trimIndent()
                resolver { toAdd: TestObject -> toAdd }
            }
            subscription("subscribeObject") {
                description = "Subscribe to an object"
                resolver { -> TestObject("name") }
            }
        }

        // Triple quotes to be used inside a multi-line string
        val tq = "\"\"\""

        val sdl = SchemaPrinter(
            SchemaPrinterConfig(includeSchemaDefinition = true, includeDescriptions = true)
        ).print(schema)

        sdl shouldBe """
            "Description for tested schema"
            schema {
              query: Query
              mutation: Mutation
              subscription: Subscription
            }
            
            "The Char scalar type represents a 16-bit Unicode character"
            scalar Char

            "The Long scalar type represents a signed 64-bit numeric non-fractional value"
            scalar Long

            "The Short scalar type represents a signed 16-bit numeric non-fractional value"
            scalar Short
            
            "Mutation object"
            type Mutation {
              $tq
              Add a test object
              With some multi-line description
              (& special characters like " and \n)
              $tq
              addObject(toAdd: TestObjectInput!): TestObject!
            }
            
            "Query object"
            type Query {
              "Get a test object"
              getObject(
                "The desired name"
                name: String!
              ): TestObject!
            }
            
            "Subscription object"
            type Subscription {
              "Subscribe to an object"
              subscribeObject: TestObject!
            }
            
            "Description for query object"
            type TestObject {
              "This is the name"
              name: String!
              $tq
              This is the original "name" but in uppercase; backslash \ for funzies
              $tq
              NAME: String!
            }
            
            enum TestEnum {
              "Enum value description"
              TYPE1
              TYPE2
            }
            
            $tq
            Description for input object
            Multi-line works as well
            $tq
            input TestObjectInput {
              name: String!
            }
            
        """.trimIndent()

        // SDL should also be valid according to our own parser (i.e. not throw an exception)
        shouldNotThrowAny {
            Parser(sdl).parseDocument()
        }
    }

    @Test
    fun `schema with descriptions should be printed as expected if descriptions are excluded`() {
        val schema = KGraphQL.schema {
            type<TestObject> {
                property(TestObject::name) {
                    description = "This is the name"
                }
            }
            enum<TestEnum> {
                value(TestEnum.TYPE1) {
                    description = "Enum value description"
                }
            }
            query("getObject") {
                description = "Get a test object"
                resolver { -> TestObject("name") }
            }
            mutation("addObject") {
                description = """
                    Add a test object
                    With some multi-line description
                    (& special characters like " and \n)
                """.trimIndent()
                resolver { toAdd: TestObject -> toAdd }
            }
            subscription("subscribeObject") {
                description = "Subscribe to an object"
                resolver { -> TestObject("name") }
            }
        }

        SchemaPrinter(SchemaPrinterConfig(includeDescriptions = false)).print(schema) shouldBe """
            type Mutation {
              addObject(toAdd: TestObjectInput!): TestObject!
            }
            
            type Query {
              getObject: TestObject!
            }
            
            type Subscription {
              subscribeObject: TestObject!
            }
            
            type TestObject {
              name: String!
            }
            
            enum TestEnum {
              TYPE1
              TYPE2
            }
            
            input TestObjectInput {
              name: String!
            }
            
        """.trimIndent()
    }

    @Test
    fun `empty and blank descriptions should be ignored`() {
        val schema = KGraphQL.schema {
            type<TestObject> {
                description = ""
                property(TestObject::name) {
                    description = ""
                }
            }
            query("getObject") {
                description = ""
                resolver { name: String -> TestObject(name) }.withArgs {
                    arg<String> { name = "name"; description = "" }
                }
            }
            mutation("addObject") {
                description = """""".trimIndent()
                resolver { toAdd: TestObject -> toAdd }
            }
            subscription("subscribeObject") {
                description = "    "
                resolver { -> TestObject("name") }
            }
        }

        val sdl = SchemaPrinter(
            SchemaPrinterConfig(includeSchemaDefinition = true, includeDescriptions = true)
        ).print(schema)

        sdl shouldBe """
            schema {
              query: Query
              mutation: Mutation
              subscription: Subscription
            }
            
            "Mutation object"
            type Mutation {
              addObject(toAdd: TestObjectInput!): TestObject!
            }
            
            "Query object"
            type Query {
              getObject(name: String!): TestObject!
            }
            
            "Subscription object"
            type Subscription {
              subscribeObject: TestObject!
            }
            
            type TestObject {
              name: String!
            }
            
            input TestObjectInput {
              name: String!
            }
            
        """.trimIndent()

        // SDL should also be valid according to our own parser (i.e. not throw an exception)
        shouldNotThrowAny {
            Parser(sdl).parseDocument()
        }
    }

    @Test
    fun `schema built-in directives should be printed as expected if built-in directives are included`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            type<TestObject>()
        }

        val sdl = SchemaPrinter(SchemaPrinterConfig(includeBuiltInDirectives = true)).print(schema)

        sdl shouldBe """
            type Query {
              dummy: String!
            }
            
            type TestObject {
              name: String!
            }
            
            directive @deprecated(reason: String) on FIELD_DEFINITION | ARGUMENT_DEFINITION | INPUT_FIELD_DEFINITION | ENUM_VALUE

            directive @include(if: Boolean!) on FIELD | FRAGMENT_SPREAD | INLINE_FRAGMENT

            directive @oneOf on INPUT_OBJECT
            
            directive @skip(if: Boolean!) on FIELD | FRAGMENT_SPREAD | INLINE_FRAGMENT
            
            directive @specifiedBy(url: String!) on SCALAR
            
        """.trimIndent()

        // SDL should also be valid according to our own parser (i.e. not throw an exception)
        shouldNotThrowAny {
            Parser(sdl).parseDocument()
        }
    }

    @Test
    fun `schema itself should be included if enforced`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            type<TestObject>()
        }

        SchemaPrinter(SchemaPrinterConfig(includeSchemaDefinition = true)).print(schema) shouldBe """
            schema {
              query: Query
            }
            
            type Query {
              dummy: String!
            }
            
            type TestObject {
              name: String!
            }
            
        """.trimIndent()
    }

    @Test
    fun `schema itself should by default be included if required - other type named Mutation`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            type<TestObject> {
                name = "Mutation"
            }
        }

        SchemaPrinter().print(schema) shouldBe """
            schema {
              query: Query
            }
            
            type Mutation {
              name: String!
            }
            
            type Query {
              dummy: String!
            }
            
        """.trimIndent()
    }

    @Test
    fun `schema itself should by default be included if required - other type named Subscription`() {
        val schema = KGraphQL.schema {
            query("dummy") {
                resolver { -> "dummy" }
            }
            type<TestObject> {
                name = "Subscription"
            }
        }

        SchemaPrinter().print(schema) shouldBe """
            schema {
              query: Query
            }
            
            type Query {
              dummy: String!
            }
            
            type Subscription {
              name: String!
            }
            
        """.trimIndent()
    }
}
