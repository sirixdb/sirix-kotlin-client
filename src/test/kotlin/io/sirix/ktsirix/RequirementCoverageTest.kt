package io.sirix.ktsirix

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isNotEmpty
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Keeps the specification and the suites in step.
 *
 * `docs/CONTRACT.md` defines one stable ID per wire-level rule and every test
 * names the ID it proves. A table saying so would go stale the first time
 * someone adds a requirement, so the mapping is checked instead of written
 * down: a new ID with no test fails here, and so does a test naming an ID the
 * contract does not define.
 */
@DisplayName("requirement coverage")
class RequirementCoverageTest {
    @Test
    @DisplayName("every requirement in docs/CONTRACT.md is named by at least one test")
    fun everyRequirementHasATest() {
        val specified = idsDefinedInContract()
        assertThat(specified).isNotEmpty()

        val covered = idsNamedInTests()
        val uncovered = (specified - covered).sorted()

        assertThat(uncovered, "requirements with no test naming them").isEmpty()
    }

    @Test
    @DisplayName("every requirement a test names is defined in docs/CONTRACT.md")
    fun everyNamedRequirementExists() {
        val specified = idsDefinedInContract()
        val unknown = (idsNamedInTests() - specified).sorted()

        assertThat(unknown, "requirement IDs named by a test but not specified").isEmpty()
    }

    private fun idsDefinedInContract(): Set<String> =
        // A definition is the bold ID in the left-hand column of a requirement
        // table; a plain mention in prose is a cross-reference, not a definition.
        DEFINITION.findAll(contractFile().readText()).map { it.groupValues[1] }.toSet()

    private fun idsNamedInTests(): Set<String> =
        TEST_SOURCE_ROOTS
            .map(::File)
            .filter(File::isDirectory)
            .flatMap { it.walkTopDown().filter { file -> file.isFile && file.extension == "kt" }.toList() }
            .filter { it.name != SELF }
            .flatMap { file -> REFERENCE.findAll(file.readText()).map { it.value } }
            .toSet()

    private fun contractFile(): File {
        val file = File(CONTRACT)
        check(file.isFile) {
            "$CONTRACT not found relative to ${File("").absolutePath}; the test must run with the project as its working directory"
        }
        return file
    }

    private companion object {
        const val CONTRACT = "docs/CONTRACT.md"
        const val SELF = "RequirementCoverageTest.kt"
        val TEST_SOURCE_ROOTS = listOf("src/test/kotlin", "src/integrationTest/kotlin")
        val DEFINITION = Regex("""\|\s*\*\*(KC-[A-Z]+-\d+)\*\*\s*\|""")
        val REFERENCE = Regex("""KC-[A-Z]+-\d+""")
    }
}
