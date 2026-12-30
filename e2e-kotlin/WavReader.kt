package local.tvvoice

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Spec-compliant RIFF/WAVE chunk parser (walks subchunks until "data", properly
 * handling arbitrary metadata chunks such as 4096-byte FLLR chunks).
 */
object WavReader {
    data class WavData(val sampleRate: Int, val channels: Int, val bitsPerSample: Int, val pcm16Le: ByteArray)

    @Throws(IOException::class)
    fun read(path: Path): WavData {
        val all = Files.readAllBytes(path)
        if (all.size < 12) {
            throw IOException("WAV too short: $path")
        }
        val riff = String(all, 0, 4, StandardCharsets.US_ASCII)
        val wave = String(all, 8, 4, StandardCharsets.US_ASCII)
        if (riff != "RIFF" || wave != "WAVE") {
            throw IOException("Not a RIFF/WAVE file: $path")
        }
        val buf = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var data: ByteArray? = null

        while (pos + 8 <= all.size) {
            val chunkId = String(all, pos, 4, StandardCharsets.US_ASCII)
            val chunkSize = buf.getInt(pos + 4)
            val dataStart = pos + 8
            if (chunkSize < 0 || dataStart + chunkSize > all.size) {
                throw IOException("Corrupt WAV chunk $chunkId in $path")
            }
            if (chunkId == "fmt " && chunkSize >= 16) {
                channels = buf.getShort(dataStart + 2).toInt() and 0xFFFF
                sampleRate = buf.getInt(dataStart + 4)
                bitsPerSample = buf.getShort(dataStart + 14).toInt() and 0xFFFF
            } else if (chunkId == "data") {
                data = all.copyOfRange(dataStart, dataStart + chunkSize)
                break
            }
            pos = dataStart + chunkSize + (chunkSize and 1) // RIFF word alignment
        }
        val pcm = data
        if (pcm == null || sampleRate == 0) {
            throw IOException("Missing fmt/data chunk in $path")
        }
        return WavData(sampleRate, channels, bitsPerSample, pcm)
    }
}
