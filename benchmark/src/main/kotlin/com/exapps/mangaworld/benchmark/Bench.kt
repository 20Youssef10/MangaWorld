package com.exapps.mangaworld.benchmark

import android.app.Instrumentation
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.util.regex.Pattern

/**
 * Black-box device probes shared by the benchmark suites.
 *
 * The benchmark APK is a SEPARATE, self-instrumenting APK (that is what
 * `MacrobenchmarkRule` requires), so none of this code can call into the
 * app's Kotlin objects: every probe here works through the shell
 * (`UiAutomation.executeShellCommand`) or through UiAutomator.
 *
 * That is a deliberate constraint, not an oversight: a macrobenchmark must
 * measure the *installed* app, and the only app-side hooks available without
 * touching `app/src/main` are the ones the platform exposes to the shell.
 * Where a measurement therefore needs an app-side counter (Coil's memory
 * cache hit ratio, `FirebaseSyncManager.fetchAllCollection` call counts),
 * the test falls back to the closest black-box proxy and says so in its
 * KDoc — see benchmark/README.md §"Fidelity".
 */
object Bench {

    const val TAG = "MangaWorldBench"

    /** The app under test (applicationId, see app/build.gradle.kts). */
    const val APP_ID = "com.exapps.mangaworld"
    const val LAUNCH_ACTIVITY = "com.exapps.mangaworld.MainActivity"

    /**
     * Source used by the browse/reader scenarios.
     *
     * `hijala` is one of the two signed pilot plugins that ship inside the
     * APK, so it is registered on a fresh install without any network round
     * trip (see AGENTS.md §Source Plugins). The list still has to be fetched
     * from the site, so every scenario degrades to a JUnit *skip* when the
     * site is unreachable.
     */
    const val DEFAULT_SOURCE_ID = "hijala"

    /** Host of [DEFAULT_SOURCE_ID] (hijala -> https://hijala.com). */
    const val DEFAULT_SOURCE_HOST = "hijala.com"

    /**
     * Fixture source preference list (hardened 2026-12-24): `hijala` stays
     * first (APK-floor pilot; its host is also the MB-5 exact counter's
     * attribution host). Fallbacks are published ids
     * (`dashboard/scripts/sign-plugin.py` EXPECTED_PUBLISHED_IDS, all in
     * `BuiltinSourceIds.ALL` so fresh installs carry APK floor assets)
     * chosen for infra diversity — different sites/guests, so one site's
     * outage or Cloudflare wall does not sink every reader case:
     * hijala + lavascans (MangaReader guests, different sites), then
     * azora + olympus (custom guests). The first source whose browse grid
     * renders a cover wins; the reader-entry steps after that are
     * unchanged.
     */
    val SOURCE_PREFERENCE: List<String> = listOf("hijala", "lavascans", "azora", "olympus")

    /**
     * Cover-poll budget for the FIRST source tried in [openReader] (ms).
     * The remaining fallbacks get [FALLBACK_COVER_POLL_MS] each. Sized
     * against the CI suite budget: the macrobenchmark instrumentation
     * call runs under `timeout 900` for ALL SIX tests
     * (`.github/workflows/build.yml`), and four tests acquire this
     * fixture. Worst all-fail burn per test ≈ ensureAppReady (~37 s of
     * full-timeout waits on a warm app) + 50 s + 3×25 s polls ≈ 162 s;
     * ×4 ≈ 648 s — the honest all-sources-down outcome stays a reported
     * skip per test instead of a suite-level timeout kill that would
     * swallow the remaining tests' results. The positive cache
     * ([resolvedSourceId]) keeps the common case near-instant after the
     * first successful acquisition.
     */
    const val FIRST_COVER_POLL_MS = 50_000L
    const val FALLBACK_COVER_POLL_MS = 25_000L

    /**
     * First source whose browse rendered a cover this process, or null.
     * Instrumentation runs the suite's tests sequentially in one process,
     * so later reader cases skip the dead-source search once one source
     * has proven reachable. Positive-only caching: an all-fail sweep is
     * never cached (a later test may still succeed if the network
     * recovers mid-suite).
     */
    private var resolvedSourceId: String? = null

    // Arabic labels the app actually renders (app/src/main/res/values/strings.xml).
    const val LABEL_PAGE = "صفحة"                    // accessibility_page -> "صفحة %d"
    const val LABEL_CHAPTER = "الفصل"                // fmt_059           -> "الفصل %s"
    const val LABEL_SETTINGS = "إعدادات"              // settings
    const val LABEL_FILTER_NONE = "بدون"             // reader_filter_none
    const val LABEL_FILTER_SMART_CROP = "قص ذكي للحواف" // reader_filter_smart_crop
    const val LABEL_ONBOARDING_SKIP = "تخطي"          // onboarding_skip
    const val LABEL_SKIP_GUEST_LOGIN = "التخطي والدخول كضيف" // skip_guest_login
    const val LABEL_BROWSE_TAB = "تصفح"              // browse (bottom navigation)
    const val LABEL_FILTER = "تصفية"                 // filter
    const val LABEL_STATUS_ONGOING = "مستمر"          // ongoing
    const val LABEL_APPLY_FILTER = "تطبيق الفلتر"     // browse_filter_apply

    /**
     * Tags used by OkHttp's HttpLoggingInterceptor (BASIC level): 4.x logs
     * via java.util.logging (`okhttp.OkHttpClient`, bridged to logcat);
     * 5.x `AndroidPlatform` logs directly with tag `OkHttp`
     * (brief format renders it as `I/OkHttp(pid):`). Accept either so the
     * MB-5 counter does not silently measure nothing across the bump.
     */
    const val OKHTTP_LOG_TAG = "okhttp.OkHttpClient"
    const val OKHTTP_LOG_TAG_V5 = "OkHttp("

    private fun isOkHttpLogLine(line: String): Boolean =
        line.contains(OKHTTP_LOG_TAG) || line.contains(OKHTTP_LOG_TAG_V5)

    private val PAGE_NUMBER = Regex("(\\d+)")
    private val RX_BYTES = Regex("rxBytes=(\\d+)")
    private val TX_BYTES = Regex("txBytes=(\\d+)")
    private val UID_HEADER = Regex("uid=(\\d+)")

    /**
     * Matches ANY non-empty content description.
     *
     * The app is a Compose app: a manga cover is a *semantics* node whose
     * content description is the title (`MangaCard` merges its descendants
     * and sets `contentDescription = manga.title`), not an
     * `android.widget.ImageView`. See [waitForLargestCover].
     */
    private val ANY_DESCRIPTION: Pattern = Pattern.compile(".+")

    /** Minimum edge (px) a cover-like node must have to be considered a cover. */
    private const val MIN_COVER_EDGE_PX = 100

    private val instrumentation: Instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    fun device(): UiDevice = UiDevice.getInstance(instrumentation)

    /**
     * Creates this harness's app-specific external files directory — the
     * directory CI passes to the suite as `additionalTestOutputDir`
     * (`/sdcard/Android/data/<harness-pkg>/files`) and into which
     * `PerfettoCaptureWrapper.stop()` copies every finished trace.
     *
     * Only the owning app can create that directory, and only through this
     * API: on Android 11 (API 30, the CI emulator image) and higher, apps
     * cannot create their own app-specific directory on external storage by
     * raw path — the platform docs state this outright, and scoped-storage
     * FUSE enforces it. Both wrong-layer attempts are proven failures:
     * `adb shell mkdir -p /sdcard/Android/data/<harness-pkg>/files` dies
     * with `Permission denied` on the package component (run 48873908665,
     * job log: `mkdir: '/sdcard/Android/data/com.exapps.mangaworld.benchmark':
     * Permission denied`), and androidx.benchmark 1.3.3's own
     * `outputDirectory.mkdirs()` in `Outputs.init` fails the same way,
     * silently — its boolean result is ignored, so the suite only finds out
     * later, as an `ENOENT` when `FileMover.moveTo`/`copyTo` opens the trace
     * destination (mb5-macro + harnessColdStartSmoke, every run since the
     * suite first executed). `getExternalFilesDir(null)` is the sanctioned
     * creation path: StorageManager/vold create the directory with the
     * harness uid's ownership, so the harness process — the same process
     * that later writes the traces — can see and write it.
     *
     * Deliberately log-only, never throws: if creation still failed, the
     * Perfetto stop must remain the visible failure, and fixture-unreachable
     * tests must keep their honest `assumeTrue` skip instead of erroring in
     * setup. The logged package/path/exists triple makes the next run's
     * `bench-probes.log` self-proving either way.
     */
    fun ensureBenchmarkOutputDir() {
        val context = instrumentation.context
        val dir = runCatching { context.getExternalFilesDir(null) }.getOrNull()
        Log.i(
            TAG,
            "benchmark output dir: package=${context.packageName} " +
                "path=${dir?.absolutePath} exists=${dir?.exists()}"
        )
    }

    // ── shell ────────────────────────────────────────────────────────────────

    /**
     * The instrumentation's [UiAutomation].
     *
     * `Instrumentation.getUiAutomation()` returns **null** on API 31+ when the
     * connection to the accessibility service times out — the platform
     * documentation says the caller should check the value and retry. The
     * harness APK targets a modern SDK, so the first connection attempt can
     * legitimately fail.
     *
     * The retry is BOUNDED on purpose: the platform waits up to 60 s
     * (`Instrumentation.CONNECT_TIMEOUT_MILLIS`) before it gives up, and
     * every failed attempt starts the wait again. Without the "remember the
     * failure" latch below, one unavailable UiAutomation would stall the
     * whole suite for minutes on every probe.
     */
    private var uiAutomationUnavailable = false

    private fun uiAutomation(): UiAutomation {
        if (uiAutomationUnavailable) {
            throw IllegalStateException("UiAutomation is not available on this device")
        }
        repeat(2) { attempt ->
            val automation = runCatching { instrumentation.uiAutomation }.getOrNull()
            if (automation != null) return automation
            Log.w(TAG, "UiAutomation is not connected yet (attempt ${attempt + 1}/2)")
        }
        uiAutomationUnavailable = true
        throw IllegalStateException("UiAutomation could not be connected on this device")
    }

    /**
     * Runs [command] through the device shell and returns its stdout.
     *
     * `UiAutomation.executeShellCommand` returns the **read end of a pipe**
     * (a `ParcelFileDescriptor`), not a stream: it has to be wrapped in an
     * `AutoCloseInputStream` before it can be read. (This is exactly the
     * mistake that kept the module from ever compiling.)
     *
     * The command is exec'd directly — `Runtime.exec(String)` tokenises it on
     * whitespace and does NOT run a shell — so there is no piping, no
     * globbing and no quoting: callers pass plain argv-style strings and
     * parse the output in Kotlin.
     *
     * The command runs with the HARNESS's uid, not the shell's, so the
     * privileged probes (`dumpsys …`, `logcat -d`) are refused unless the
     * platform lets this app escalate — see [rootPrefix].
     */
    fun shell(command: String): String = exec(rootPrefix + command)

    /**
     * The prefix that gives a command root privileges, or "" when root is
     * not available.
     *
     * `UiAutomation.executeShellCommand` executes the command with the
     * harness's own uid: `dumpsys` (DUMP) and `logcat -d` (READ_LOGS) are
     * then refused and every privileged probe would read empty — the gate
     * would skip every case and report "measured nothing".
     *
     * On a userdebug/eng device (the CI emulator image) `su` is available to
     * a debuggable app, and `androidx.benchmark.Shell` uses exactly the same
     * trick (`su root <cmd>`) with the same runtime probe. The probe is
     * cached, so it costs two commands per process at most.
     */
    private val rootPrefix: String by lazy {
        val id = exec("id")
        when {
            id.contains("uid=0(root)") -> ""
            exec("su root id").contains("uid=0(root)") -> "su root "
            else -> {
                Log.w(TAG, "no root escalation available — privileged probes (dumpsys, logcat) will be refused")
                ""
            }
        }
    }

    /** Runs [command] with the harness's own uid. */
    private fun exec(command: String): String = try {
        val descriptor: ParcelFileDescriptor =
            uiAutomation().executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor)
            .bufferedReader()
            .use { it.readText() }
    } catch (t: Throwable) {
        Log.w(TAG, "shell($command) failed: ${t.message}")
        ""
    }

    // ── process probes ──────────────────────────────────────────────────────

    /**
     * PID of the app's MAIN process. The app also runs helper processes
     * (:push, :firebase), so the one whose /proc cmdline is exactly the
     * application id is picked.
     */
    fun appPid(): Int? {
        val pids = shell("pidof $APP_ID").trim()
            .split(Regex("\\s+"))
            .mapNotNull { it.toIntOrNull() }
        if (pids.isEmpty()) return null
        return pids.firstOrNull { pid ->
            shell("cat /proc/$pid/cmdline").trim { it == '\u0000' || it == ' ' } == APP_ID
        } ?: pids.first()
    }

    /**
     * CPU time (utime + stime) burnt by the app's main process, in ms.
     *
     * /proc/<pid>/stat counts in clock ticks; Android uses 100 Hz. This is
     * the only black-box signal for "did the app decode the bitmap again?"
     * — a decode is CPU work, a cache hit is not.
     */
    fun appCpuTimeMs(): Long? {
        val pid = appPid() ?: return null
        val stat = shell("cat /proc/$pid/stat")
        val close = stat.lastIndexOf(')')
        if (close < 0) return null
        // Everything after ')' starts at field 3 (state), so utime (field 14)
        // is index 11 and stime (field 15) is index 12.
        val fields = stat.substring(close + 1).trim().split(Regex("\\s+"))
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
        return (utime + stime) * 10L
    }

    /** PSS of the app's main process in KB (`dumpsys meminfo`). */
    fun appPssKb(): Long? {
        val out = shell("dumpsys meminfo $APP_ID")
        Regex("TOTAL PSS:\\s+(\\d+)").find(out)?.let { m ->
            return m.groupValues[1].toLongOrNull()
        }
        Regex("(?m)^\\s*TOTAL\\s+(\\d+)").find(out)?.let { m ->
            return m.groupValues[1].toLongOrNull()
        }
        return null
    }

    /** UID of the app; netstats buckets are keyed by uid. */
    fun appUid(): Int? =
        Regex("userId=(\\d+)")
            .find(shell("dumpsys package $APP_ID"))
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()

    /**
     * Bytes the app's uid exchanged with the network, summed over the
     * netstats history buckets.
     *
     * The absolute value covers the whole bucket window, so this is only
     * ever used as a DELTA around a phase.
     *
     * Returns **null** when the platform did not expose a per-uid byte
     * counter. That distinction matters: "the dump contained the uid but no
     * byte counter" means UNKNOWN, not ZERO, and reporting zero would make
     * every "no bytes were moved" assertion pass vacuously.
     */
    fun appNetworkBytes(): Long? {
        val uid = appUid() ?: return null
        var sum = 0L
        var parsed = false
        // The netstats dump groups the counters per uid; the uid header and
        // the byte counters are usually on DIFFERENT lines, so the current
        // uid is tracked while walking the dump.
        var currentUid: Int? = null
        for (line in netstatsDump().lineSequence()) {
            UID_HEADER.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { currentUid = it }
            if (currentUid != uid) continue
            val rx = RX_BYTES.find(line)?.groupValues?.get(1)?.toLongOrNull()
            val tx = TX_BYTES.find(line)?.groupValues?.get(1)?.toLongOrNull()
            if (rx == null && tx == null) continue
            parsed = true
            sum += (rx ?: 0L) + (tx ?: 0L)
        }
        return if (parsed) sum else null
    }

    /**
     * The netstats dump.
     *
     * `dumpsys netstats` prints the per-uid counters; some builds only
     * include the byte counters in the verbose form, so that is tried too.
     */
    private fun netstatsDump(): String {
        val summary = shell("dumpsys netstats")
        if (RX_BYTES.containsMatchIn(summary) || TX_BYTES.containsMatchIn(summary)) {
            return summary
        }
        val detail = shell("dumpsys netstats detail")
        return if (RX_BYTES.containsMatchIn(detail) || TX_BYTES.containsMatchIn(detail)) {
            detail
        } else {
            summary
        }
    }

    /**
     * Network bytes moved by the app during a quiet window of [windowMs].
     * Returns -1 when the platform does not expose per-uid counters.
     */
    fun networkBytesOverWindow(windowMs: Long): Long {
        val before = appNetworkBytes() ?: return -1L
        Thread.sleep(windowMs)
        val after = appNetworkBytes() ?: return -1L
        return (after - before).coerceAtLeast(0L)
    }

    /** CPU milliseconds burnt by the app during [block]. */
    fun cpuDuring(block: () -> Unit): Long {
        val before = appCpuTimeMs() ?: 0L
        block()
        val after = appCpuTimeMs() ?: before
        return (after - before).coerceAtLeast(0L)
    }

    // ── frame stats ─────────────────────────────────────────────────────────

    /**
     * Jank statistics of the app's UI thread, read from `dumpsys gfxinfo`.
     *
     * Returns (janky frames, total frames) or null when the platform does
     * not report them. The counters are reset before the measured phase.
     */
    fun gfxInfo(): Pair<Int, Int>? {
        val out = shell("dumpsys gfxinfo $APP_ID")
        val total = Regex("Total frames rendered:\\s*(\\d+)").find(out)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val janky = Regex("Janky frames:\\s*(\\d+)").find(out)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        return janky to total
    }

    fun resetGfxInfo() {
        shell("dumpsys gfxinfo $APP_ID reset")
    }

    // ── logcat ──────────────────────────────────────────────────────────────

    fun clearLogcat() {
        shell("logcat -c")
    }

    fun logcat(): String = shell("logcat -d -v brief")

    /**
     * Counts the HTTP requests the app's OkHttp client logged for [host].
     *
     * The app only enables that logger in DEBUG builds
     * (`core/di/Modules.kt`: HttpLoggingInterceptor at BASIC when
     * BuildConfig.DEBUG), so this is meaningful for the debug-paired
     * instrumentation variant only. The macrobenchmark build is
     * non-debuggable (MacrobenchmarkRule rejects debuggable apps), so the
     * counter is 0 there — that is why the exact counter lives in
     * src/debug/ and the macrobenchmark uses byte budgets instead.
     */
    fun countLoggedRequests(log: String, host: String): Int =
        log.lineSequence().count {
            isOkHttpLogLine(it) && it.contains("-->") && it.contains(host)
        }

    /**
     * Diagnostic for the MB-5 exact counter (2026-12-24, run
     * 51427071310: zero logged requests in the measured window): counts
     * ANY OkHttp-tagged line in [log], request lines or not. Comparing
     * the fixture-load window against the measured window distinguishes
     * "the logger never emitted" (wrong build type / tag-format drift)
     * from "the logger was active but the scroll issued no requests"
     * (paging/memo served the scroll from already-fetched windows).
     */
    fun countOkHttpLogLines(log: String): Int =
        log.lineSequence().count { isOkHttpLogLine(it) }

    /**
     * Parses the app's OkHttp request log into per-host request counts.
     * Only meaningful for DEBUG builds (the logger is disabled otherwise).
     */
    fun loggedRequestsPerHost(log: String): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        for (line in log.lineSequence()) {
            if (!isOkHttpLogLine(line) || !line.contains("-->")) continue
            val url = line.substringAfter("-->").trim()
            val host = url.substringAfter("//", "").substringBefore('/').substringBefore(':')
            if (host.isBlank()) continue
            counts[host] = (counts[host] ?: 0) + 1
        }
        return counts
    }

    // ── UI ──────────────────────────────────────────────────────────────────

    fun launchApp(): Boolean {
        shell("am start -W -n $APP_ID/$LAUNCH_ACTIVITY")
        return waitFor(By.pkg(APP_ID).depth(0), 20_000) != null
    }

    /**
     * Gets the app past its first-launch gates.
     *
     * A fresh install shows the onboarding wizard, and once onboarding is
     * complete the guest-login overlay is shown on EVERY launch (it is
     * `rememberSaveable`, not persisted). Both sit in front of the nav
     * host, so a deep link cannot reach the browse screen until they are
     * dismissed — every scenario therefore starts here.
     */
    fun ensureAppReady(timeoutMs: Long = 20_000) {
        launchApp()
        val skipOnboarding = waitFor(By.text(LABEL_ONBOARDING_SKIP), timeoutMs)
        if (skipOnboarding != null) {
            runCatching { skipOnboarding.click() }
            Thread.sleep(2_000)
        }
        val skipLogin = waitFor(By.text(LABEL_SKIP_GUEST_LOGIN), 12_000)
        if (skipLogin != null) {
            runCatching { skipLogin.click() }
            Thread.sleep(2_000)
        }
    }

    /**
     * Opens the bottom-navigation Browse tab and applies a status filter.
     *
     * That is the path that uses `MangaPagingSource` with a LOCAL filter
     * (`needsLocalFiltering`) — the three-subpage window that U-27(d)
     * memoises. The per-source browse screen (`source_browse`) uses a
     * different, unpaged path and would never hit the memo.
     */
    fun openBrowseTabWithStatusFilter(): String? {
        ensureAppReady()
        val tab = waitFor(By.text(LABEL_BROWSE_TAB), 20_000)
            ?: return "the bottom navigation has no Browse tab"
        runCatching { tab.click() }
        Thread.sleep(2_500)
        val filterButton = waitFor(By.text(LABEL_FILTER), 12_000)
            ?: return "the Browse screen has no filter button"
        runCatching { filterButton.click() }
        Thread.sleep(1_500)
        val status = waitFor(By.text(LABEL_STATUS_ONGOING), 12_000)
            ?: return "the filter sheet has no status chip"
        runCatching { status.click() }
        Thread.sleep(700)
        val apply = waitFor(By.text(LABEL_APPLY_FILTER), 12_000)
            ?: return "the filter sheet has no apply button"
        runCatching { apply.click() }
        Thread.sleep(3_000)
        // Hardened (2026-12-24): bounded backoff poll, 60 s — the filtered
        // grid fans out across every enabled source, so first paint on the
        // CI emulator can take far longer than the old flat 30 s wait.
        return if (waitForCoverWithBackoff(60_000) == null) {
            "the filtered browse grid never rendered a cover${pollFailureSuffix()}"
        } else {
            null
        }
    }

    /** Waits for the first node matching [selector]; null on timeout. */
    fun waitFor(selector: BySelector, timeoutMs: Long): UiObject2? {
        val device = device()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val found = runCatching { device.findObject(selector) }.getOrNull()
            if (found != null) return found
            Thread.sleep(400)
        }
        return null
    }

    /**
     * Largest cover-like node on screen; null on timeout.
     *
     * The app is a Compose app, so a cover is **not** an
     * `android.widget.ImageView`: it is a semantics node whose content
     * description is the manga title (`MangaCard` merges its descendants
     * and sets `contentDescription = manga.title`, and `MangaCover` sets the
     * same on the image). Searching for ImageViews therefore finds nothing
     * in a Compose UI — every scenario would time out, skip, and the gate
     * would report green while measuring nothing.
     *
     * Both shapes are probed (described semantics nodes first, real
     * ImageViews as a fallback for a plain View based UI) and the largest
     * candidate wins.
     *
     * The whole poll body — find **and** bounds evaluation — runs inside one
     * `runCatching`. UiAutomator nodes detach as the window churns (a grid
     * still populating, covers still loading), and reading `visibleBounds`
     * on a detached node throws `StaleObjectException`; that must abort only
     * the current poll iteration, never escape to the caller. The callers
     * turn a timeout into their reason string (see [openBrowse]), which is
     * what the tests' `assumeTrue(...)` converts into an honest skip — an
     * escaping exception would masquerade as a hard failure instead
     * (run 48703150136: mb1/mb3/mb4 died exactly this way while mb2, whose
     * poll happened not to touch a detached node, skipped cleanly). The
     * last swallowed exception's simple name is kept in
     * [lastCoverPollFailure] so the reason string stays diagnosable. Bounds
     * are also snapshotted once per candidate instead of being re-read for
     * the filter and again for the area maximum.
     */
    fun waitForLargestCover(timeoutMs: Long): UiObject2? {
        val deadline = System.currentTimeMillis() + timeoutMs
        lastCoverPollFailure = null
        while (System.currentTimeMillis() < deadline) {
            findLargestCoverOnce()?.let { return it }
            Thread.sleep(500)
        }
        return null
    }

    /**
     * One guarded cover probe (see [waitForLargestCover]'s KDoc for why
     * the whole find+bounds body must stay inside one `runCatching`).
     */
    private fun findLargestCoverOnce(): UiObject2? {
        val device = device()
        return runCatching {
            val candidates = device.findObjects(By.desc(ANY_DESCRIPTION)) +
                device.findObjects(By.clazz("android.widget.ImageView"))
            candidates
                .map { candidate -> candidate to candidate.visibleBounds }
                .filter { (_, bounds) ->
                    bounds.width() > MIN_COVER_EDGE_PX &&
                        bounds.height() > MIN_COVER_EDGE_PX
                }
                .maxByOrNull { (_, bounds) -> bounds.width() * bounds.height() }
                ?.first
        }.onFailure { error ->
            lastCoverPollFailure = error.javaClass.simpleName
            Log.w(
                TAG,
                "waitForLargestCover poll failed ($lastCoverPollFailure): ${error.message}"
            )
        }.getOrNull()
    }

    /**
     * Cover poll with bounded exponential backoff (500 ms doubling to a
     * 4 s cap) up to [timeoutMs]. Fixture hardening (2026-12-24): on the
     * CI emulator the browse grid can take far longer than the old flat
     * 30 s wait to first paint (cold plugin registration + network +
     * cover decode under swiftshader), and hammering UiAutomator every
     * 500 ms for a minute-plus only adds churn. The deadline is checked
     * before every probe and sleeps are clamped to the remaining time,
     * so the total never exceeds [timeoutMs] by more than one probe.
     * Returns the cover node, or null on timeout (same contract and
     * [lastCoverPollFailure] diagnostics as [waitForLargestCover]).
     */
    fun waitForCoverWithBackoff(timeoutMs: Long): UiObject2? {
        val deadline = System.currentTimeMillis() + timeoutMs
        lastCoverPollFailure = null
        var intervalMs = 500L
        while (true) {
            findLargestCoverOnce()?.let { return it }
            val remainingMs = deadline - System.currentTimeMillis()
            if (remainingMs <= 0L) return null
            Thread.sleep(minOf(intervalMs, remainingMs))
            intervalMs = (intervalMs * 2).coerceAtMost(4_000L)
        }
    }

    /**
     * Simple name of the last exception swallowed by the most recent
     * [waitForLargestCover] poll (e.g. `StaleObjectException`), or null when
     * that poll never threw. Cleared at the start of every poll; read by the
     * reason-string helpers so a timeout caused by repeated poll failures
     * says so instead of looking identical to a clean timeout.
     */
    private var lastCoverPollFailure: String? = null

    /** "" normally; " (last poll failure: X)" when the last cover poll threw. */
    private fun pollFailureSuffix(): String =
        lastCoverPollFailure?.let { " (last poll failure: $it)" } ?: ""

    /**
     * Opens the browse screen of [sourceId] (app already ready) and polls
     * for the grid with bounded backoff up to [pollBudgetMs]. Returns
     * null on success, or the reason it failed.
     */
    private fun openBrowseAfterReady(sourceId: String, pollBudgetMs: Long): String? {
        shell("am start -a android.intent.action.VIEW -d mangaworld://screen/source_browse/$sourceId")
        return if (waitForCoverWithBackoff(pollBudgetMs) == null) {
            "source browse screen for $sourceId never rendered a cover${pollFailureSuffix()}"
        } else {
            null
        }
    }

    /**
     * Opens the browse screen of [sourceId] and waits for the grid to
     * render. Returns null on success, or the reason it failed.
     */
    fun openBrowse(sourceId: String = DEFAULT_SOURCE_ID): String? {
        ensureAppReady()
        return openBrowseAfterReady(sourceId, 30_000)
    }

    /**
     * Source attempt order for [openReader]: the positively-cached
     * working source first (when any), then [SOURCE_PREFERENCE]; an
     * explicitly requested [preferred] source leads when it is not the
     * default. Duplicates removed, order preserved.
     */
    private fun sourceAttemptOrder(preferred: String): List<String> {
        val cached = resolvedSourceId
        val base = if (cached != null) listOf(cached) + SOURCE_PREFERENCE else SOURCE_PREFERENCE
        return if (preferred == DEFAULT_SOURCE_ID) base.distinct()
        else (listOf(preferred) + base).distinct()
    }

    /**
     * Drives the app to the reader: source browse grid -> first manga ->
     * first chapter.
     *
     * Fixture hardening (2026-12-24, run 51427071310: MB-1/MB-2/MB-4
     * skipped because hijala's browse never rendered a cover on the CI
     * emulator): the browse step now polls with bounded backoff and
     * falls back across [SOURCE_PREFERENCE] — first source (hijala)
     * gets [FIRST_COVER_POLL_MS], later fallbacks
     * [FALLBACK_COVER_POLL_MS] each; budgets sized so the all-sources-
     * down worst case still reports honest skips within the suite's
     * `timeout 900`. A source that renders a cover is positively cached
     * for later tests in this process. The reader-entry steps after
     * browse acquisition are unchanged, and a failure there does NOT
     * fall through to the next source (the browse rendered — the
     * failure is the fixture's, reported as-is).
     *
     * Returns null on success, or a human readable reason why the fixture
     * could not be reached (site unreachable, empty list, Cloudflare wall,
     * ...). When every source fails, the reason names every source tried
     * and its failure. Callers turn a non-null reason into a JUnit skip:
     * a benchmark that cannot reach its fixture must not report a green
     * number.
     */
    fun openReader(sourceId: String = DEFAULT_SOURCE_ID): String? {
        ensureAppReady()
        val tried = mutableListOf<String>()
        val failures = mutableListOf<String>()
        var winningSourceId: String? = null
        for ((index, candidate) in sourceAttemptOrder(sourceId).withIndex()) {
            tried += candidate
            val budgetMs = if (index == 0) FIRST_COVER_POLL_MS else FALLBACK_COVER_POLL_MS
            val browseFailure = openBrowseAfterReady(candidate, budgetMs)
            if (browseFailure == null) {
                winningSourceId = candidate
                break
            }
            failures += "$candidate: $browseFailure"
            Log.w(TAG, "reader fixture: $browseFailure (tried so far: $tried)")
        }
        val winning = winningSourceId
            ?: return "reader fixture unavailable: no cover rendered for any source " +
                "tried $tried (${failures.joinToString("; ")})"
        resolvedSourceId = winning
        val cover = waitForLargestCover(10_000)
            ?: return "source browse screen for $winning lost its covers${pollFailureSuffix()}"
        val openManga = runCatching { cover.click() }
        if (openManga.isFailure) {
            return "could not open the first manga: ${openManga.exceptionOrNull()?.message}"
        }
        val chapter = waitFor(By.textStartsWith(LABEL_CHAPTER), 30_000)
            ?: return "detail screen never listed a chapter"
        val openChapter = runCatching { chapter.click() }
        if (openChapter.isFailure) {
            return "could not open the chapter: ${openChapter.exceptionOrNull()?.message}"
        }
        if (!waitForReader(40_000)) return "reader never rendered a page"
        return null
    }

    /**
     * Current reader page (1-based), read from the page image's content
     * description ("صفحة N" — `R.string.accessibility_page`). -1 when the
     * reader is not on screen.
     */
    fun currentReaderPage(): Int {
        // Same poll pattern as waitForLargestCover: find AND the per-node
        // contentDescription reads must be guarded together — a node that
        // detaches mid-scan (reader still settling) throws
        // StaleObjectException on read, which here must degrade to -1
        // ("reader not on screen yet"), not escape into waitForReader's
        // poll loop or scrollReaderPages.
        return runCatching {
            val nodes = device().findObjects(By.descStartsWith(LABEL_PAGE))
            var max = -1
            for (node in nodes) {
                val desc = node.contentDescription ?: continue
                val number = PAGE_NUMBER.find(desc)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (number > max) max = number
            }
            max
        }.onFailure { error ->
            Log.w(
                TAG,
                "currentReaderPage poll failed (${error.javaClass.simpleName}): ${error.message}"
            )
        }.getOrDefault(-1)
    }

    fun waitForReader(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (currentReaderPage() > 0) return true
            Thread.sleep(500)
        }
        return false
    }

    /**
     * Scrolls the reader forward until [pages] page turns happened (or the
     * swipe budget runs out). Returns the number of page turns observed.
     */
    fun scrollReaderPages(pages: Int, maxSwipes: Int = pages * 8): Int {
        val device = device()
        val start = currentReaderPage()
        var last = start
        var swipes = 0
        while (swipes < maxSwipes) {
            swipeUp()
            swipes++
            val now = currentReaderPage()
            if (now > last) last = now
            if (last - start >= pages) break
        }
        return last - start
    }

    /** One full-height "next page" swipe. */
    fun swipeUp() {
        val device = device()
        val w = device.displayWidth
        val h = device.displayHeight
        device.swipe(w / 2, (h * 0.82).toInt(), w / 2, (h * 0.18).toInt(), 12)
    }

    fun swipeDown() {
        val device = device()
        val w = device.displayWidth
        val h = device.displayHeight
        device.swipe(w / 2, (h * 0.18).toInt(), w / 2, (h * 0.82).toInt(), 12)
    }

    /** [count] full-height swipes (the "strip" unit of the long-scroll case). */
    fun swipeUp(count: Int) {
        repeat(count) { swipeUp() }
    }

    /**
     * Switches the reader image filter chip. [label] is the Arabic chip
     * label ("بدون" = NONE, "قص ذكي للحواف" = SMART_CROP).
     *
     * The reader chrome is hidden until the page is tapped, and the filter
     * chips live in the reader settings sheet.
     */
    fun selectReaderFilter(label: String): Boolean {
        val device = device()
        device.click(device.displayWidth / 2, device.displayHeight / 2)
        Thread.sleep(1_000)
        val settings = waitFor(By.desc(LABEL_SETTINGS), 10_000) ?: return false
        settings.click()
        Thread.sleep(1_500)
        val chip = waitFor(By.text(label), 10_000) ?: return false
        chip.click()
        Thread.sleep(2_000)
        device.pressBack()
        Thread.sleep(1_000)
        return true
    }

    /** Scrolls the browse grid forward [times] times (one page each). */
    fun scrollGrid(times: Int) {
        val device = device()
        val w = device.displayWidth
        val h = device.displayHeight
        repeat(times) {
            device.swipe(w / 2, (h * 0.80).toInt(), w / 2, (h * 0.25).toInt(), 10)
            Thread.sleep(1_500)
        }
    }
}
