package ir.virapay.app

/**
 * Chunking for the ntfy.sh relay. A single upload must stay under the public 2 MB
 * attachment cap, and one visitor can only keep 20 MB of attachments at a time.
 */
object ChatWire {
    const val CHUNK = 1024 * 1024
    const val USER_MAX = 5 * 1024 * 1024
    const val BROADCAST_MAX = 12 * 1024 * 1024

    fun limit(broadcast: Boolean): Int = if (broadcast) BROADCAST_MAX else USER_MAX

    fun partCount(fileSize: Long): Int {
        if (fileSize <= 0L) return 1
        val n = (fileSize + CHUNK - 1) / CHUNK
        return n.toInt().coerceAtLeast(1)
    }

    fun frame(header: ByteArray, file: ByteArray): ByteArray {
        val out = ByteArray(4 + header.size + file.size)
        val n = header.size
        out[0] = (n shr 24).toByte()
        out[1] = (n shr 16).toByte()
        out[2] = (n shr 8).toByte()
        out[3] = n.toByte()
        System.arraycopy(header, 0, out, 4, header.size)
        if (file.isNotEmpty()) System.arraycopy(file, 0, out, 4 + header.size, file.size)
        return out
    }

    fun unframe(plain: ByteArray): Pair<ByteArray, ByteArray>? {
        if (plain.size < 4) return null
        val n = ((plain[0].toInt() and 0xff) shl 24) or
            ((plain[1].toInt() and 0xff) shl 16) or
            ((plain[2].toInt() and 0xff) shl 8) or
            (plain[3].toInt() and 0xff)
        if (n < 0 || 4 + n > plain.size) return null
        val header = plain.copyOfRange(4, 4 + n)
        val file = plain.copyOfRange(4 + n, plain.size)
        return header to file
    }
}
