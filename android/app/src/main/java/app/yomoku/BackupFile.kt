package app.yomoku

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** One self-contained SQLite snapshot, streamed through seekable or remote providers. */
internal object BackupFile {
    const val MIME_TYPE = "application/octet-stream"
    const val EXTENSION = "yomoku-backup"
    private val magic = "YOMOKUDB".toByteArray(Charsets.US_ASCII)
    private const val VERSION: Short = 1
    private const val MAX_SQLITE_BYTES = 0xFFFFFFFEL * 65_536L

    class InvalidFile : IOException()

    fun write(snapshot: File, destination: OutputStream) {
        val output = DataOutputStream(destination)
        val length = snapshot.length()
        if (length !in 512..MAX_SQLITE_BYTES) throw IOException("Invalid snapshot size")
        output.write(magic)
        output.writeShort(java.lang.Short.reverseBytes(VERSION).toInt())
        output.writeLong(java.lang.Long.reverseBytes(length))
        val digest = snapshot.inputStream().use { copy(it, output, length) }
        output.write(digest)
        output.flush()
    }

    fun read(source: InputStream, snapshot: File) {
        val input = DataInputStream(source)
        try {
            val signature = ByteArray(magic.size).also(input::readFully)
            val version = java.lang.Short.reverseBytes(input.readShort())
            val length = java.lang.Long.reverseBytes(input.readLong())
            if (
                !signature.contentEquals(magic) ||
                    version != VERSION ||
                    length !in 512..MAX_SQLITE_BYTES
            ) {
                throw InvalidFile()
            }
            val digest = snapshot.outputStream().use { copy(input, it, length) }
            val expected = ByteArray(digest.size).also(input::readFully)
            if (!digest.contentEquals(expected) || input.read() != -1) throw InvalidFile()
        } catch (_: EOFException) {
            throw InvalidFile()
        }
    }

    private fun copy(source: InputStream, destination: OutputStream, length: Long): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
            val count = source.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count <= 0) throw EOFException()
            digest.update(buffer, 0, count)
            destination.write(buffer, 0, count)
            remaining -= count
        }
        return digest.digest()
    }
}
