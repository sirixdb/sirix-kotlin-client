package io.sirix.ktsirix

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.DataInputStream

class BuildRuntimeTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "EXPECTED_TEST_JAVA_VERSION", matches = ".+")
    fun selectedTestJavaRuntime() {
        assertThat(Runtime.version().feature()).isEqualTo(System.getenv("EXPECTED_TEST_JAVA_VERSION").toInt())
    }

    @Test
    fun libraryTargetsJava21() {
        val classFile = requireNotNull(Sirix::class.java.getResourceAsStream("Sirix.class"))
        DataInputStream(classFile).use { input ->
            assertThat(input.readInt()).isEqualTo(0xCAFEBABE.toInt())
            input.readUnsignedShort()
            assertThat(input.readUnsignedShort()).isEqualTo(65)
        }
    }
}
