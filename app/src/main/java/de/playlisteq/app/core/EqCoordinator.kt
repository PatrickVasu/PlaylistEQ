package de.playlisteq.app.core

import de.playlisteq.app.audio.EqEngine
import de.playlisteq.app.model.AppSettings
import de.playlisteq.app.model.EqProfile
import de.playlisteq.app.model.MatchField
import de.playlisteq.app.model.NowPlaying
import de.playlisteq.app.model.Rule
import de.playlisteq.app.model.Songs
import de.playlisteq.app.model.SpotifyContext
import de.playlisteq.app.spotify.SpotifyClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Entscheidet, welches Profil für welche App/Playlist gilt, und steuert die Engine. */
object EqCoordinator {
    const val SPOTIFY_PKG = "com.spotify.music"

    /** Zuletzt passende Playlist-Regel je App, die empfohlene Songs einschließt. */
    private data class Sticky(val ruleId: String, var lastActive: Long, val title: String?)
    private val sticky = HashMap<String, Sticky>()
    private const val STICKY_TIMEOUT_MS = 10 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine = EqEngine()
    private var started = false

    private data class Config(val settings: AppSettings, val profiles: List<EqProfile>, val rules: List<Rule>)
    private data class Snapshot(
        val cfg: Config,
        val np: NowPlaying?,
        val sessions: Map<Int, String>,
        val sp: SpotifyContext?,
    )

    fun start() {
        if (started) return
        started = true

        val cfgFlow = combine(Store.settings, Store.profiles, Store.rules) { s, p, r -> Config(s, p, r) }
        scope.launch {
            combine(cfgFlow, LiveState.nowPlaying, LiveState.sessions, LiveState.spotify) { c, n, se, sp ->
                Snapshot(c, n, se, sp)
            }.collect { refresh(it) }
        }

        // Spotify: bei jedem Titelwechsel die aktuelle Playlist über die Web API nachschlagen
        scope.launch {
            val trackKey = LiveState.nowPlaying
                .map { np -> np?.takeIf { it.packageName == SPOTIFY_PKG }?.let { "${it.title}|${it.artist}" } }
                .distinctUntilChanged()
            combine(trackKey, SpotifyClient.connectedTick) { key, _ -> key }.collectLatest { key ->
                if (key == null || !SpotifyClient.isConnected()) return@collectLatest
                delay(700)
                val ctx = withContext(Dispatchers.IO) { runCatching { SpotifyClient.fetchContext() }.getOrNull() }
                if (ctx != null) LiveState.spotify.value = ctx
            }
        }
    }

    private fun refresh(snap: Snapshot) {
        val s = snap.cfg.settings
        if (!s.enabled) {
            engine.releaseAll()
            LiveState.applied.value = emptyMap()
            LiveState.currentProfileName.value = null
            LiveState.engineError.value = null
            return
        }
        val desired = HashMap<Int, EqProfile?>()
        if (s.globalMode) {
            desired[0] = resolve(snap.np?.packageName, snap)
        } else {
            snap.sessions.forEach { (id, pkg) -> desired[id] = resolve(pkg, snap) }
        }
        engine.sync(desired)
        LiveState.applied.value = desired.mapValues { it.value?.name ?: "Aus" }
        val cur = resolveWithReason(snap.np?.packageName, snap)
        LiveState.currentProfileName.value = cur.profile?.name
        LiveState.reason.value = cur.reason
        LiveState.matchedRuleId.value = cur.rule?.id
        cur.rule?.let { r -> snap.np?.let { n -> learnFromQueue(r, n) } }
        LiveState.followUp.value = cur.followUpOf
    }

    private data class Resolution(
        val profile: EqProfile?,
        val reason: String,
        val followUpOf: String? = null,
        val rule: Rule? = null,
    )

    private fun resolve(pkg: String?, snap: Snapshot): EqProfile? = resolveWithReason(pkg, snap).profile

    /**
     * Reihenfolge: 1. passende Playlist/Album/Künstler/Titel-Regel der App,
     * 2. empfohlene Songs nach einer Playlist (falls aktiviert), 3. "Ganze App"-Regel, 4. Standardprofil.
     */
    private fun resolveWithReason(pkg: String?, snap: Snapshot): Resolution {
        val byId = snap.cfg.profiles.associateBy { it.id }
        if (pkg != null) {
            val appRules = snap.cfg.rules.filter { it.packageName == pkg }
            val np = snap.np?.takeIf { it.packageName == pkg }
            if (np != null) {
                val now = System.currentTimeMillis()
                val current = playlistOf(np, snap.sp)
                val hit = appRules.filter { it.field != MatchField.APP }.firstOrNull { matches(it, np, snap.sp) }
                if (hit != null) {
                    // Gelernte Songs brauchen das nicht: die Warteschlange zeigt selbst, ob die Playlist noch läuft.
                    if (hit.includeFollowUps && hit.field != MatchField.SONGS) sticky[pkg] = Sticky(hit.id, now, current)
                    else sticky.remove(pkg)
                    byId[hit.profileId]?.let { return Resolution(it, "Regel: ${describe(hit)}", rule = hit) }
                }
                // Keine Regel passt: laufen gerade empfohlene Songs nach einer Playlist?
                val st = sticky[pkg]
                if (st != null) {
                    val rule = appRules.firstOrNull { it.id == st.ruleId && it.includeFollowUps }
                    val switchedPlaylist = current != null && !current.equals(st.title, ignoreCase = true) &&
                        !looksLikeRecommendation(current)
                    if (rule != null && !switchedPlaylist && now - st.lastActive < STICKY_TIMEOUT_MS) {
                        if (np.playing) st.lastActive = now
                        byId[rule.profileId]?.let {
                            return Resolution(it, "Empfohlene Songs nach „${rule.pattern}“", rule.pattern)
                        }
                    } else {
                        sticky.remove(pkg)
                    }
                }
            }
            appRules.firstOrNull { it.field == MatchField.APP }?.let { r ->
                byId[r.profileId]?.let { return Resolution(it, "Regel „Ganze App“ für ${r.appLabel}") }
            }
        }
        val def = snap.cfg.settings.defaultProfileId?.let { byId[it] }
        return if (def != null) Resolution(def, "Standardprofil (keine Regel passt)")
        else Resolution(null, "Keine Regel passt, kein Standardprofil")
    }

    private fun describe(r: Rule): String =
        if (r.field == MatchField.APP) "Ganze App"
        else if (r.field == MatchField.SONGS) "Gelernte Songs „${r.pattern}“"
        else "${r.field.title} ${if (r.contains) "enthält" else "="} „${r.pattern}“"

    private val RECOMMENDATION_HINTS = listOf(
        "empfohlen", "radio", "autoplay", "basierend", "ähnlich", "recommended", "similar", "based on", "station",
    )

    private fun looksLikeRecommendation(title: String): Boolean {
        val t = title.lowercase()
        return RECOMMENDATION_HINTS.any { t.contains(it) }
    }

    private fun matches(rule: Rule, np: NowPlaying, sp: SpotifyContext?): Boolean {
        val candidates: List<String> = when (rule.field) {
            MatchField.PLAYLIST -> playlistCandidates(np, sp)
            MatchField.ALBUM -> listOfNotNull(np.album)
            MatchField.ARTIST -> listOfNotNull(np.artist)
            MatchField.TITLE -> listOfNotNull(np.title)
            MatchField.APP -> return true
            MatchField.SONGS -> return matchesSongs(rule, np)
        }
        val pattern = normalizePattern(rule.pattern)
        if (pattern.isEmpty()) return false
        return candidates.any { c ->
            val v = c.trim().lowercase()
            if (rule.contains) v.contains(pattern) else v == pattern
        }
    }

    /**
     * Playlist ohne Namen (z. B. YouTube Music): Sie gilt als erkannt, wenn die Warteschlange größtenteils
     * aus gelernten Songs besteht. Ein einzelner gemeinsamer Song in einer anderen Playlist reicht nicht.
     */
    private fun queueOverlap(rule: Rule, np: NowPlaying): Pair<Int, Int> {
        val set = rule.songs.toHashSet()
        return np.queueKeys.count { it in set } to np.queueKeys.size
    }

    private fun matchesSongs(rule: Rule, np: NowPlaying): Boolean {
        if (rule.songs.isEmpty()) return false
        val current = Songs.key(np.title)
        val currentKnown = current != null && current in rule.songs
        if (np.queueKeys.isEmpty()) return currentKnown
        val (hits, size) = queueOverlap(rule, np)
        val queueIsPlaylist = hits >= minOf(3, rule.songs.size) && hits.toFloat() / size >= 0.4f
        return queueIsPlaylist && (currentKnown || rule.includeFollowUps)
    }

    /**
     * Lange Playlists: Die App zeigt nur einen Ausschnitt der Warteschlange. Solange dieser eindeutig zur
     * Playlist gehört, werden neue Songs automatisch dazugelernt.
     */
    private fun learnFromQueue(rule: Rule, np: NowPlaying) {
        if (rule.field != MatchField.SONGS || np.packageName != rule.packageName) return
        val (hits, size) = queueOverlap(rule, np)
        if (size == 0 || hits.toFloat() / size < 0.6f) return
        val current = Songs.key(np.title)
        // Nur Songs bis einschließlich des aktuellen – was danach kommt, kann schon Automix sein.
        val idx = current?.let { np.queueKeys.indexOf(it) } ?: -1
        if (idx < 0) return
        val learn = np.queueKeys.take(idx + 1).filter { it !in rule.songs }
        if (learn.isEmpty()) return
        Store.updateRule(rule.id) { it.copy(songs = (it.songs + learn).distinct()) }
    }

    private fun playlistCandidates(np: NowPlaying, sp: SpotifyContext?): List<String> {
        // Was die App selbst meldet, ist immer aktuell – die Web-API-Antwort kann veraltet sein.
        np.contextTitle?.let { return listOf(it) }
        val list = mutableListOf<String>()
        if (np.packageName == SPOTIFY_PKG && sp?.type == "playlist") {
            sp.name?.let { list += it }
            sp.uri?.let { list += it }
        }
        np.queueTitle?.let { list += it }
        return list
    }

    /** Erlaubt auch Spotify-Links: open.spotify.com/playlist/ID?si=… -> spotify:playlist:id */
    private fun normalizePattern(raw: String): String {
        val p = raw.trim()
        val marker = "open.spotify.com/playlist/"
        val idx = p.indexOf(marker)
        if (idx >= 0) {
            val id = p.substring(idx + marker.length).substringBefore("?").substringBefore("/")
            return "spotify:playlist:$id".lowercase()
        }
        return p.lowercase()
    }

    /** Playlist-Name zur Anzeige / zum Anlegen einer Regel. */
    fun playlistOf(np: NowPlaying, sp: SpotifyContext?): String? {
        np.contextTitle?.let { return it }
        if (np.packageName == SPOTIFY_PKG && sp?.type == "playlist") {
            sp.name?.let { return it }
        }
        if (np.packageName == SPOTIFY_PKG && sp?.type == "playlist" && sp.uri != null) return sp.uri
        return np.queueTitle?.takeIf { it.isNotBlank() }
    }
}
