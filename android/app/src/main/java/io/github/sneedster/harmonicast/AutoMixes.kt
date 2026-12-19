package io.github.sneedster.harmonicast

/** Retain both original Android Auto IDs for bookmarked actions. Resolve a
 * preset against current storage at play time, never against a row number. */
internal data class AutoMix(val mode: MixDiscovery, val preset: MixPreset? = null) {
    val id = when {
        preset != null -> PRESET + preset.id
        mode == MixDiscovery.SHUFFLE -> SHUFFLE
        mode == MixDiscovery.STANDARD -> STANDARD
        else -> DISCOVERY + mode.name
    }
    val title = preset?.name ?: if (mode == MixDiscovery.STANDARD) "Play automatic mix" else mode.title

    companion object {
        private const val SHUFFLE = "harmonicast:shuffle-library"
        private const val STANDARD = "harmonicast:play-random"
        private const val DISCOVERY = "harmonicast:mix:"
        private const val PRESET = "harmonicast:preset:"

        val builtIn = MixDiscovery.entries.map { AutoMix(it) }
        fun handles(id: String) = id == SHUFFLE || id == STANDARD || id.startsWith(DISCOVERY) || id.startsWith(PRESET)
    }
}
