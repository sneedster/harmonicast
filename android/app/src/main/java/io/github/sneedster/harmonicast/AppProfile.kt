package io.github.sneedster.harmonicast

/** Home configuration persists independently of any temporary room connection. */
enum class HomeMode { UNCONFIGURED, PERSONAL_PLEX }

data class PersonalPlexSource(
    val token: String,
    val baseUrl: String,
    val machineIdentifier: String,
    val serverName: String,
    val libraryKey: String,
    val libraryName: String,
    val accountToken: String = token,
    // Server-owner authority, not permission to update the signed-in user's ratings.
    val canWriteToPlex: Boolean = true,
)

interface ProfileStorage {
    fun read(key: String): String?
    fun write(values: Map<String, String>)
    /** Publish small, frequent player updates immediately and allow storage to flush them asynchronously. */
    fun updatePlayback(values: Map<String, String>) = write(values)
}

class HomeProfileStore(private val storage: ProfileStorage) {
    val mode: HomeMode get() = storage.read("home.mode")?.let {
        runCatching { HomeMode.valueOf(it) }.getOrNull()
    } ?: HomeMode.UNCONFIGURED
    val personalSource: PersonalPlexSource? get() {
        if (mode != HomeMode.PERSONAL_PLEX) return null
        val source = PersonalPlexSource(
            token = storage.read("home.plex.token").orEmpty(),
            baseUrl = storage.read("home.plex.base").orEmpty(),
            machineIdentifier = storage.read("home.plex.machineId").orEmpty(),
            serverName = storage.read("home.plex.serverName").orEmpty(),
            libraryKey = storage.read("home.plex.libraryKey").orEmpty(),
            libraryName = storage.read("home.plex.libraryName").orEmpty(),
            accountToken = storage.read("home.plex.accountToken").orEmpty()
                .ifBlank { storage.read("home.plex.token").orEmpty() },
            canWriteToPlex = storage.read("home.plex.canWrite")?.toBooleanStrictOrNull() ?: true,
        )
        return source.takeIf {
            it.token.isNotBlank() && it.baseUrl.isNotBlank() && it.machineIdentifier.isNotBlank() &&
                it.libraryKey.isNotBlank() && it.serverName.isNotBlank() && it.libraryName.isNotBlank()
        }
    }
    val homeReady: Boolean get() = personalSource != null

    fun savePersonalSource(source: PersonalPlexSource) {
        require(source.token.isNotBlank() && source.baseUrl.isNotBlank()) { "Plex credentials are incomplete" }
        require(source.machineIdentifier.isNotBlank() && source.libraryKey.matches(Regex("\\d+"))) {
            "Plex source is incomplete"
        }
        val previous = personalSource
        val newAccount = previous != null && source.accountToken != previous.accountToken
        val changed = previous != null && (newAccount || previous.machineIdentifier != source.machineIdentifier ||
            previous.libraryKey != source.libraryKey)
        // Credentials, order, history and the generation checks protecting
        // in-flight work must change in a single profile write.
        val reset = if (changed) emptyPlayback(newAccount) else emptyMap()
        storage.write(reset + mapOf(
            "home.mode" to HomeMode.PERSONAL_PLEX.name,
            "home.plex.token" to source.token,
            "home.plex.base" to source.baseUrl.trimEnd('/'),
            "home.plex.machineId" to source.machineIdentifier,
            "home.plex.serverName" to source.serverName,
            "home.plex.libraryKey" to source.libraryKey,
            "home.plex.libraryName" to source.libraryName,
            "home.plex.accountToken" to source.accountToken,
            "home.plex.canWrite" to source.canWriteToPlex.toString(),
        ))
    }
    fun clearPersonalPlaybackState() = storage.write(emptyPlayback(false))

    private fun emptyPlayback(clearAccount: Boolean): Map<String, String> = mapOf(
        "local.radioActive" to "false",
        "local.sonicRadio" to "false",
        "local.mixEpoch" to java.util.UUID.randomUUID().toString(),
        "local.radioReturnSeed" to "",
        "local.offlinePlayback" to "false",
        "local.radioSeed" to "",
        "local.radioRecent" to "[]",
        "local.queue" to "[]",
        "local.playback" to "",
        "local.playbackHistory" to "[]",
        ListeningHistory.GENERATION to java.util.UUID.randomUUID().toString(),
        "local.automaticMixStatus" to "",
        "local.jukeboxMixIndex" to "",
        ShuffleDeck.KEY to "",
        ShuffleReport.KEY to "",
        SmartOrderStore.ORDER to "",
    ) + if (clearAccount) mapOf(RecentTrackPlays.KEY to "{}", SmartPlaylistStore.KEY to "{}") else emptyMap()

    fun clearPersonalSource() {
        storage.write(emptyPlayback(true) + mapOf(
            "home.mode" to HomeMode.UNCONFIGURED.name,
            "home.plex.token" to "",
            "home.plex.base" to "",
            "home.plex.machineId" to "",
            "home.plex.serverName" to "",
            "home.plex.libraryKey" to "",
            "home.plex.libraryName" to "",
            "home.plex.accountToken" to "",
            "home.plex.canWrite" to "",
        ))
    }

}

/** Ephemeral overlay only. It is never the configuration source for the Media3 service. */
class ActiveRoom(val base: String, val capability: String, val expiresAtMillis: Long) {
    fun isExpired(nowMillis: Long) = nowMillis >= expiresAtMillis
}

class AppProfile(val home: HomeProfileStore) {
    var activeRoom: ActiveRoom? = null
        private set
    fun enterRoom(room: ActiveRoom, nowMillis: Long) {
        require(!room.isExpired(nowMillis)) { "Room invitation expired" }
        activeRoom = room
    }
    fun leaveRoom() { activeRoom = null }
    fun expireRoom(nowMillis: Long) {
        if (activeRoom?.isExpired(nowMillis) == true) leaveRoom()
    }
}
