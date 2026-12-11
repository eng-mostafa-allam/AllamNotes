package com.xnotes.core.tools

import com.xnotes.core.model.Rgba

/** The preset ink colours (spec 04 §4). Ink colour is global across stroke tools. */
object InkPalette {
    private fun hex(rgb: Int) = Rgba((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF, 255)

    /**
     * NoteWise-inspired study palette (dark chrome partners):
     * Warm Off-White (partner to Charcoal), Deep Blood Crimson Red, Calm Study Blue,
     * Calm Sage Green, Warm Highlighter Gold, Soft Lavender, Calm Teal, Warm Terracotta...
     */
    val dark = listOf(
        hex(0xECE8E1), hex(0xDC1C24), hex(0x74A5E8), hex(0x68C496), hex(0xF5D260),
        hex(0xB39DDB), hex(0x6BC7D4), hex(0xEE9A6E), hex(0xA3C978), hex(0xD49BB8),
        hex(0x9BA3AE), hex(0xC9A07A), hex(0x8899D6), hex(0xB91C1C), hex(0x26292E),
    )

    /**
     * NoteWise-inspired study palette (light chrome):
     * Charcoal Black, Deep Blood Crimson Red, Calm Study Blue, Calm Forest/Sage Green,
     * Warm Highlighter Amber, Soft Plum/Lavender, Calm Teal, Warm Terracotta...
     */
    val light = listOf(
        hex(0x26292E), hex(0xB31217), hex(0x2E64B5), hex(0x2F855A), hex(0xEAB308),
        hex(0x7C5CBF), hex(0x268A99), hex(0xD46B38), hex(0x6B9A3A), hex(0xB55D85),
        hex(0x6B7280), hex(0x8C6240), hex(0x3B4F9E), hex(0x7F0D12), hex(0xEAECEF),
    )

    val DEFAULT = light[0]

    /** What a stroke, tape or shape saved without a colour has always loaded as; pinned, it must not follow [DEFAULT]. */
    val LEGACY = Rgba(0, 230, 118, 255)

    /** The one swatch set before light and dark had their own, to tell an untouched set from an edited one. */
    val legacyPresets = listOf(
        LEGACY, hex(0xECECEC), hex(0xFF5C5C), hex(0xFFC740), hex(0x58C4FF), hex(0xC786FF), hex(0x808080),
        hex(0xFF913C), hex(0xFF69B4), hex(0x4678FF), hex(0xBEF03C), hex(0x00BEB4), hex(0xA06E46), hex(0x283C8C), hex(0x141414),
    )

    /** Most swatches the toolbar can show; one per preset. */
    val MAX_SWATCHES = dark.size
}
