package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.shared.db.DailySatoriDatabase
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.URLClassLoader
import java.security.MessageDigest
import kotlin.test.Test

/** No fetch or build dependencies. Supply already verified public files in a private temporary directory. */
class AssistantVectorComparisonTest {
    @Test fun isolated() {
        assumeTrue(System.getenv("DAILY_VECTOR_BENCHMARK") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        fun verified(name: String, hash: String): File = File(dir, name).also {
            val digest = MessageDigest.getInstance("SHA-256")
            it.inputStream().buffered().use { stream ->
                val bytes = ByteArray(65536)
                while (true) {
                    val size = stream.read(bytes)
                    if (size == -1) break
                    digest.update(bytes, 0, size)
                }
            }
            check(digest.digest().joinToString("") { b -> "%02x".format(b) } == hash)
        }
        verified("model_int8.onnx", "b9837c19ce154ff0726d398ee77abbc03a7faf0476c6f93016c84e531be7ebb5")
        verified("vocab.txt", "45bbac6b341c319adc98a532532882e91a9cefc0329aa57bac9ae761c27b291c")
        val jar = verified("jvm/onnxruntime-1.22.0.jar", "41bb3b51b6a2e489cd39f538d5a1c74e4333845ab1ccad63e752b6f19ebeee45")
        URLClassLoader(arrayOf(jar.toURI().toURL()), ClassLoader.getSystemClassLoader().parent).use { loader ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                AssistantVectorComparison.measure(driver, dir, loader)
            }
        }
    }
}
