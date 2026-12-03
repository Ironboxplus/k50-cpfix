package top.ironbox.cpfix

import android.os.SystemClock

/**
 * The app's source of the one data model ([Session]): the kernel history node for the past, its own
 * once-a-second polling for the present. Everything runs only while the activity is started; the
 * caller (MainActivity) owns the loop.
 *
 * All sample times are on one clock: seconds of [SystemClock.elapsedRealtime]. History records are
 * mapped onto it by the moment they were read.
 */
class Repository(private val clock: () -> Double = { SystemClock.elapsedRealtime() / 1000.0 }) {
    private var history: List<Sample> = emptyList()
    private val live = ArrayList<Sample>()

    private var version = ""
    private var pdos: List<Pdo> = emptyList()
    private var params: Map<String, Int> = emptyMap()
    private var patches: List<PatchLine> = emptyList()
    private var loaded = true

    private companion object {
        const val KEEP_S = 1800.0
    }

    private fun session(): Session {
        val samples = mergeSamples(history, live).ifEmpty { listOf(Sample(t = clock())) }
        return Session(
            version = version,
            pdos = pdos,
            params = params,
            patches = patches,
            samples = samples,
            moduleLoaded = loaded,
            newestWallMs = System.currentTimeMillis() - ((clock() - samples.last().t) * 1000).toLong(),
        )
    }

    /** The page came to the foreground: read everything once, the history again. */
    suspend fun enter(): Session {
        readStatic()
        val now = clock()
        val h = parseHistory(Root.read(Paths.HISTORY), now)
        if (h.isNotEmpty()) {
            history = h
            // the history covers the time the page was away; samples taken before are redundant
            live.clear()
        }
        live += liveSample(Root.dump(Paths.poll), clock())
        return session()
    }

    /** One poll: a single shell command over every live node. */
    suspend fun poll(): Session {
        val s = liveSample(Root.dump(Paths.poll), clock())
        live += s
        live.removeAll { it.t < s.t - KEEP_S }
        return session()
    }

    /** Version, patches, parameters and PDOs again (every 10 s, and when the patch sheet opens). */
    suspend fun refreshStatic(): Session {
        readStatic()
        return session()
    }

    private suspend fun readStatic() {
        loaded = Root.moduleLoaded()
        version = Root.read(Paths.VERSION).trim()
        patches = parsePatches(Root.read(Paths.PATCHES))
        pdos = Root.dump(Paths.pdos).entries
            .sortedBy { it.key }
            .mapNotNull { decodePdo(it.value) }
        // the module's values when it is loaded, else what cpfix.conf will load next time
        params = Params.all.associate { it.name to it.default } + Root.readConf() + Root.readParams()
    }
}
