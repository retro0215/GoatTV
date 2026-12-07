package tv.own.owntv.features.multiscreen

/**
 * Phase 10O Stage 6B-2: how far a Multiscreen tile's stream quality is lowered, and why. Pure.
 *
 * Nothing is capped by default: a capable device plays every tile at the quality its stream offers. A cap is earned
 * only by pressure the tile itself showed ([pressureLevel]: an overloaded or frozen picture) or by the system's
 * critical memory warning ([memoryCapped]), and only helps a stream that offers smaller versions (HLS variants); a
 * single-version stream is never "capped" for show. The cap follows the tile's size on screen: level 1 is the smallest
 * standard height that still covers the tile (so the picture loses nothing visible), level 2 one step below. A tile
 * shown fullscreen is never capped, whatever it earned; back in the grid its cap applies again. Caps are lifted step by
 * step after healthy playback ([QUALITY_RELIEF_MS]), the memory cap once no warning came for [MEMORY_RELIEF_MS].
 */
internal object TileQuality {
    /** Standard video heights, largest first. */
    val TIERS = intArrayOf(2160, 1440, 1080, 720, 540, 360)

    const val MAX_PRESSURE_LEVEL = 2

    /** Healthy playback after which one pressure level is given back. */
    const val QUALITY_RELIEF_MS = 10 * 60_000L

    /** Without another critical memory warning for this long, the memory cap is lifted. */
    const val MEMORY_RELIEF_MS = 2 * 60_000L

    /** The level in force: none in fullscreen, else the larger of the tile's own pressure and the memory cap. */
    fun effectiveLevel(pressureLevel: Int, memoryCapped: Boolean, fullscreen: Boolean): Int =
        if (fullscreen) 0 else maxOf(pressureLevel.coerceIn(0, MAX_PRESSURE_LEVEL), if (memoryCapped) 1 else 0)

    /**
     * The largest video height allowed at [level] for a tile [tileHeightPx] tall on screen; null = no cap. An unknown
     * size (0) is treated as the 2x2 tile of a 1080p screen.
     */
    fun maxHeight(level: Int, tileHeightPx: Int): Int? {
        if (level <= 0) return null
        val px = if (tileHeightPx > 0) tileHeightPx else 540
        // The smallest tier that still covers the tile.
        val coverIndex = TIERS.indexOfLast { it >= px }.takeIf { it >= 0 } ?: 0
        val index = (coverIndex + (level - 1)).coerceAtMost(TIERS.lastIndex)
        return TIERS[index]
    }

    /**
     * Whether a cap of [capHeight] would change anything: the stream offers a smaller version ([variantHeights], the
     * video heights it advertises) and the one playing ([playingHeight], 0 = unknown) is above the cap.
     */
    fun wouldLower(capHeight: Int, variantHeights: List<Int>, playingHeight: Int): Boolean {
        val known = variantHeights.filter { it > 0 }
        if (known.size < 2) return false
        if (known.none { it <= capHeight }) return false
        return playingHeight == 0 || playingHeight > capHeight
    }
}
