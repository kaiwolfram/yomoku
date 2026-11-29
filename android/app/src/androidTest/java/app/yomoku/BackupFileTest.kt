package app.yomoku

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupFileTest {
    @Test
    fun streamsVersionOneAndRejectsBrokenFramingOrChecksum() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val directory = Files.createTempDirectory(cache.toPath(), "backup-format-").toFile()
        try {
            val payload = ByteArray(128 * 1024) { it.toByte() }
            val source = directory.resolve("original").apply { writeBytes(payload) }
            val result = directory.resolve("restored")
            val file = ByteArrayOutputStream().also { BackupFile.write(source, it) }.toByteArray()
            assertArrayEquals("YOMOKUDB".toByteArray(), file.copyOfRange(0, 8))
            assertArrayEquals(byteArrayOf(1, 0, 0, 0, 2, 0, 0, 0, 0, 0), file.copyOfRange(8, 18))
            BackupFile.read(file.inputStream(), result)
            assertArrayEquals(payload, result.readBytes())

            val invalid =
                listOf(
                    file.copyOf().apply { this[8] = 2 },
                    file.copyOf().apply { this[50] = (this[50] + 1).toByte() },
                    file.copyOf(file.size - 1),
                    file + 0.toByte(),
                )
            invalid.forEach { bytes ->
                assertThrows(BackupFile.InvalidFile::class.java) {
                    BackupFile.read(bytes.inputStream(), result)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
