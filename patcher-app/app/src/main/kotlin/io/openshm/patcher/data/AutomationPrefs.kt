package io.openshm.patcher.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Range and default of [AutomationState.advanceSeconds]. */
const val ADVANCE_SECONDS_MIN = 2
const val ADVANCE_SECONDS_MAX = 60
const val ADVANCE_SECONDS_DEFAULT = 5

/**
 * The automation switches of the Welcome screen. [freeRun] and [uninstallMismatch] only act while
 * [unattended] is on: with it off they stay stored but behave as off (see [freeRunActive] and
 * [uninstallActive]).
 */
data class AutomationState(
    /** "Show Tic's tips": Tic explains the next setup step on the app's own screens (key `guidePet`, kept from the old guide). */
    val guidePet: Boolean = true,
    /**
     * Do everything that can be automated over ADB and advance between steps on a countdown. Off until the
     * user turns it on: it only ever runs a set of changes the user confirmed on the review screen.
     */
    val unattended: Boolean = false,
    /** Do not stop at operation confirmations (skipped steps, profile correction, notices). */
    val freeRun: Boolean = false,
    /** Uninstall (with its data) an app signed with another key, without asking. */
    val uninstallMismatch: Boolean = false,
    /** The user ticked "Don't show again" on the free-run warning. */
    val freeRunWarningHidden: Boolean = false,
    /** The first-launch notice (the official apps are always fetched by hand) was acknowledged. */
    val appsNoticeSeen: Boolean = false,
    /** Seconds a countdown takes before a step continues by itself, when Advance freely is off. */
    val advanceSeconds: Int = ADVANCE_SECONDS_DEFAULT,
    /** China mode chosen by the user; null follows the region detection ([Region.detected]). */
    val chinaMode: Boolean? = null,
    /**
     * An earlier version stored unattended mode as on, and nothing shows whether the user chose it (the old
     * default was on and every change wrote every switch). Welcome asks once; until then it acts as off.
     */
    val unattendedQuestionPending: Boolean = false,
) {
    val freeRunActive: Boolean get() = unattended && freeRun
    val uninstallActive: Boolean get() = unattended && uninstallMismatch

    /**
     * The apps notice is still to be shown; it only concerns unattended mode, so it waits until the user
     * turns that on. Welcome also requires an official app to be missing before showing it.
     */
    val appsNoticePending: Boolean get() = unattended && !appsNoticeSeen
}

/** Whether China mode is on: the user's choice when there is one, the detection otherwise. */
fun AutomationState.chinaModeActive(detected: Boolean): Boolean = chinaMode ?: detected

/** The China mode switch is shown where it was detected, or where the user ever set it (to turn it back). */
fun chinaModeToggleVisible(detected: Boolean, stored: Boolean?): Boolean = detected || stored != null

/**
 * Process-wide automation settings, persisted in SharedPreferences once [init] has run (the app does
 * it in `PatcherApplication`); in-memory defaults before that, which is what previews and unit tests see.
 *
 * Only the keys a setter changed are written, and each one is recorded in [KEY_EXPLICIT], so a stored
 * value always means the user chose it. [migrate] sorts out preferences an older version wrote.
 */
object Automation {
    private const val PREFS = "automation"
    internal const val KEY_GUIDE_PET = "guidePet"
    internal const val KEY_UNATTENDED = "unattended"
    internal const val KEY_FREE_RUN = "freeRun"
    internal const val KEY_UNINSTALL_MISMATCH = "uninstallMismatch"
    internal const val KEY_WARNING_HIDDEN = "freeRunWarningHidden"
    internal const val KEY_APPS_NOTICE_SEEN = "appsNoticeSeen"
    internal const val KEY_ADVANCE_SECONDS = "advanceSeconds"
    internal const val KEY_CHINA_MODE = "chinaMode"

    /** Version of the stored layout; absent in what versions before the explicit-choice tracking wrote. */
    internal const val KEY_SCHEMA = "schema"
    internal const val SCHEMA = 2

    /** The keys the user set through a setter (string set). */
    internal const val KEY_EXPLICIT = "explicitKeys"

    /** Set while the one-time unattended question is open. */
    internal const val KEY_UNATTENDED_QUESTION = "unattendedQuestion"

    private val _state = MutableStateFlow(AutomationState())
    val state: StateFlow<AutomationState> = _state.asStateFlow()

    private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(context: Context) = load(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    /** Reads [p] (migrating what an older version wrote) and persists every later change there. */
    @Synchronized
    internal fun load(p: SharedPreferences) {
        migrate(p)
        val d = AutomationState()
        _state.value = AutomationState(
            guidePet = p.getBoolean(KEY_GUIDE_PET, d.guidePet),
            unattended = p.getBoolean(KEY_UNATTENDED, d.unattended),
            freeRun = p.getBoolean(KEY_FREE_RUN, d.freeRun),
            uninstallMismatch = p.getBoolean(KEY_UNINSTALL_MISMATCH, d.uninstallMismatch),
            freeRunWarningHidden = p.getBoolean(KEY_WARNING_HIDDEN, d.freeRunWarningHidden),
            appsNoticeSeen = p.getBoolean(KEY_APPS_NOTICE_SEEN, d.appsNoticeSeen),
            advanceSeconds = p.getInt(KEY_ADVANCE_SECONDS, d.advanceSeconds).coerceIn(ADVANCE_SECONDS_MIN, ADVANCE_SECONDS_MAX),
            chinaMode = if (p.contains(KEY_CHINA_MODE)) p.getBoolean(KEY_CHINA_MODE, false) else null,
            unattendedQuestionPending = p.getBoolean(KEY_UNATTENDED_QUESTION, false),
        ).let { if (it.unattendedQuestionPending) it.copy(unattended = false) else it }
        prefs = p
    }

    /**
     * One-time upgrade of preferences written before [SCHEMA] 2, when the default of unattended mode was on
     * and every change wrote every key:
     * - no `unattended` key: the old default was inherited, never chosen, so the new default (off) applies;
     * - `unattended=false`: it differs from the old default, so the user chose it: kept, marked explicit;
     * - `unattended=true`: cannot be told apart from the inherited default, so Welcome asks once (until
     *   then it acts as off). The other keys hold whatever was stored and are kept as they are.
     */
    internal fun migrate(p: SharedPreferences) {
        if (p.getInt(KEY_SCHEMA, 0) >= SCHEMA) return
        val editor = p.edit()
        val explicit = mutableSetOf<String>()
        if (p.contains(KEY_UNATTENDED)) {
            if (p.getBoolean(KEY_UNATTENDED, false)) {
                editor.putBoolean(KEY_UNATTENDED_QUESTION, true)
            } else {
                explicit += KEY_UNATTENDED
            }
        }
        // Values that differ from defaults that never changed were certainly chosen.
        if (p.getBoolean(KEY_FREE_RUN, false)) explicit += KEY_FREE_RUN
        if (p.getBoolean(KEY_UNINSTALL_MISMATCH, false)) explicit += KEY_UNINSTALL_MISMATCH
        if (p.contains(KEY_CHINA_MODE)) explicit += KEY_CHINA_MODE
        // A stored guidePet=true is the old write-all of the default (the .noguide build hid the switch), so it is
        // not a choice and the tips stay on by default; only an off can have been chosen.
        if (!p.getBoolean(KEY_GUIDE_PET, true)) explicit += KEY_GUIDE_PET
        editor.putStringSet(KEY_EXPLICIT, explicit).putInt(KEY_SCHEMA, SCHEMA).apply()
    }

    /** The keys the user set explicitly (empty before [init]). */
    fun explicitKeys(): Set<String> = prefs?.getStringSet(KEY_EXPLICIT, emptySet()).orEmpty()

    fun setGuidePet(value: Boolean) = update { it.copy(guidePet = value) }

    fun setUnattended(value: Boolean) = update { it.copy(unattended = value, unattendedQuestionPending = false) }

    /** The answer to the one-time question about the unattended mode an older version stored as on. */
    fun answerUnattendedQuestion(keepOn: Boolean) = setUnattended(keepOn)

    fun setFreeRun(value: Boolean) = update { it.copy(freeRun = value) }

    fun setUninstallMismatch(value: Boolean) = update { it.copy(uninstallMismatch = value) }

    fun hideFreeRunWarning() = update { it.copy(freeRunWarningHidden = true) }

    fun acknowledgeAppsNotice() = update { it.copy(appsNoticeSeen = true) }

    fun setAdvanceSeconds(value: Int) = update { it.copy(advanceSeconds = value.coerceIn(ADVANCE_SECONDS_MIN, ADVANCE_SECONDS_MAX)) }

    fun setChinaMode(value: Boolean) = update { it.copy(chinaMode = value) }

    /** Writes only the keys [transform] changed, and records them as chosen by the user. */
    @Synchronized
    private fun update(transform: (AutomationState) -> AutomationState) {
        val previous = _state.value
        val next = transform(previous)
        _state.value = next
        val p = prefs ?: return
        val editor = p.edit()
        val changed = mutableSetOf<String>()
        fun bool(key: String, old: Boolean, new: Boolean) {
            if (old != new) {
                editor.putBoolean(key, new)
                changed += key
            }
        }
        bool(KEY_GUIDE_PET, previous.guidePet, next.guidePet)
        bool(KEY_UNATTENDED, previous.unattended, next.unattended)
        bool(KEY_FREE_RUN, previous.freeRun, next.freeRun)
        bool(KEY_UNINSTALL_MISMATCH, previous.uninstallMismatch, next.uninstallMismatch)
        bool(KEY_WARNING_HIDDEN, previous.freeRunWarningHidden, next.freeRunWarningHidden)
        bool(KEY_APPS_NOTICE_SEEN, previous.appsNoticeSeen, next.appsNoticeSeen)
        if (previous.advanceSeconds != next.advanceSeconds) {
            editor.putInt(KEY_ADVANCE_SECONDS, next.advanceSeconds)
            changed += KEY_ADVANCE_SECONDS
        }
        if (previous.chinaMode != next.chinaMode) {
            // Absent means "follow the detection".
            if (next.chinaMode != null) editor.putBoolean(KEY_CHINA_MODE, next.chinaMode) else editor.remove(KEY_CHINA_MODE)
            changed += KEY_CHINA_MODE
        }
        if (previous.unattendedQuestionPending && !next.unattendedQuestionPending) {
            editor.remove(KEY_UNATTENDED_QUESTION)
            // The answer is a choice even when it matches the value acted on until now.
            editor.putBoolean(KEY_UNATTENDED, next.unattended)
            changed += KEY_UNATTENDED
        }
        if (changed.isEmpty()) return
        editor.putStringSet(KEY_EXPLICIT, p.getStringSet(KEY_EXPLICIT, emptySet()).orEmpty() + changed)
        editor.apply()
    }
}
