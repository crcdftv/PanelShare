package com.panelshare

/**
 * Presets de qualidade de transmissão.
 *
 * Controla o teto de resolução da captura e a taxa de bits do encoder H.264.
 * A ordem dos valores é usada como código serializado via Intent (ordinal).
 */
enum class StreamQuality(
    val maxWidth: Int,
    val maxHeight: Int,
    val bitsPerPixel: Double,
    val maxBitrate: Int
) {
    /** Melhor qualidade possível — captura em até 4K com taxa de bits alta. */
    HIGH(3840, 2160, 0.18, 40_000_000),

    /** Equilíbrio — até 1080p, boa para Wi-Fi. */
    MEDIUM(1920, 1080, 0.15, 20_000_000),

    /** Menor consumo de rede — até 720p. */
    LOW(1280, 720, 0.10, 10_000_000);

    companion object {
        fun fromOrdinal(value: Int): StreamQuality {
            val values = values()
            return if (value in values.indices) values[value] else HIGH
        }
    }
}
