package com.LiquidVivo.xposed.hooks.gallery

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Resolve actual host capabilities; component version is diagnostic only. */
object ContactsDialpadController {
    private const val MODEL = "com.android.dialer.fos.viewmodel.DialpadViewModel"
    private const val CONTAINER = "com.android.contacts.container.HomePageContainer"
    private class State(val container: WeakReference<Any>, val model: WeakReference<Any>) {
        var intent = WeakReference<Intent>(null)
        var currentMode = "unknown"
        var currentPage = -1
        var refreshQueued = false
    }
    private val states = WeakHashMap<Activity, State>()
    private lateinit var modeGetter: Method
    private lateinit var inputGetter: Method
    private lateinit var valueGetter: Method
    private lateinit var modeSetter: Method
    private lateinit var pageGetter: Method
    private lateinit var containerField: Field
    private lateinit var modelField: Field
    private lateinit var noPad: Any
    private var installed = false
    private var lifecycleInstalled = false
    private var resolutionAttempted = false
    private var activeModule: HookEntry? = null
    private var installElapsedUs = 0L
    private var installPhase = "not-started"
    private var launcherEntry = false
    private var inputPresent = false
    private var stage = "not-installed"
    private var componentVersion = "unknown"
    private var mode = "unknown"
    private var collapses = 0L
    private var transitions = 0L
    private var failures = 0L
    private var restored = 0L
    private var nativeRestores = 0L
    private var skipped = 0L
    private var failureType = "none"
    fun diagnosticState() = "policy=post-resume-confirmed-v3 entryRequests=$entryRequests entryRuns=$entryRuns maxEntryCpuUs=$maxEntryCpuUs lifecycleInstalled=$lifecycleInstalled resolutionAttempted=$resolutionAttempted installed=$installed installElapsedUs=$installElapsedUs installPhase=$installPhase launcherEntry=$launcherEntry inputPresent=$inputPresent version=$componentVersion stage=$stage mode=$mode collapses=$collapses transitions=$transitions savedEntries=$restored nativeLayoutRestores=$nativeRestores skipped=$skipped failures=$failures failureType=$failureType simMutation=false renderVerified=false"

    private fun typedField(type: Class<*>, name: String): Field {
        // Resolve only the nearest declaring class. Inspecting ALL base classes
        // even after finding a match forces unrelated OEM field types to load.
        var owner: Class<*>? = type
        while (owner != null && owner != Any::class.java) {
            val matches = owner.declaredFields.filter { it.type.name == name }
            if (matches.size > 1) error("Ambiguous host field type")
            if (matches.size == 1) return matches.single().apply { isAccessible = true }
            owner = owner.superclass
        }
        error("Missing host field type")
    }

    fun install(module: HookEntry, loader: ClassLoader) {
        if (lifecycleInstalled) return
        activeModule = module
        // PackageLoaded's loader may precede the Activity's real/split loader.
        // Resolve host ABI from the actual Activity, after its native startup.
        module.hook(Instrumentation::class.java.getDeclaredMethod("callActivityOnResume", Activity::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val host = chain.args.firstOrNull() as? Activity ?: return result
                    if (host.javaClass.name == "com.android.dialer.BBKTwelveKeyDialer") {
                        runCatching { queueEntry(host, host.intent) }.onFailure { failed(it) }
                    }
                    return result
                }
            })
        lifecycleInstalled = true
        stage = "lifecycle-installed-awaiting-host"
        record("lifecycle")
    }

    private fun resolveHost(activityHost: Activity) {
        if (resolutionAttempted) return
        resolutionAttempted = true
        val module = activeModule ?: return
        val loader = activityHost.javaClass.classLoader ?: return
        val started = android.os.SystemClock.elapsedRealtimeNanos()
        installPhase = "resolve-activity"
        runCatching {
            val activity = Class.forName("com.android.contacts.activity.DialtactsActivity", false, loader)
            installPhase = "resolve-container"
            val container = Class.forName(CONTAINER, false, loader)
            val base = Class.forName("com.android.dialer.fos.viewmodel.BaseDialpadViewModel", false, loader)
            val enum = Class.forName("com.android.dialer.utils.DialerMode", false, loader)
            installPhase = "resolve-fields"
            containerField = typedField(activity, CONTAINER)
            modelField = typedField(container, MODEL)
            installPhase = "resolve-methods"
            modeGetter = base.getDeclaredMethod("b")
            inputGetter = base.getDeclaredMethod("c")
            valueGetter = Class.forName("androidx.lifecycle.LiveData", false, loader).getDeclaredMethod("getValue")
            modeSetter = base.getDeclaredMethod("i", enum)
            pageGetter = container.getDeclaredMethod("K")
            installPhase = "resolve-enum"
            noPad = requireNotNull(enum.enumConstants).single { (it as Enum<*>).name == "NOPAD" }
            val newIntent = activity.getDeclaredMethod("onMNewIntent", Intent::class.java)
            val switchPage = container.getDeclaredMethod("a0", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            installPhase = "install-host-hooks"
            module.hook(newIntent).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    runCatching {
                        val host = chain.thisObject as? Activity ?: return@runCatching
                        queueEntry(host, chain.args.firstOrNull() as? Intent)
                    }.onFailure { failed(it) }
                    return result
                }
            })
            module.hook(switchPage).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    runCatching {
                        val host = states.entries.firstOrNull { it.value.container.get() === chain.thisObject }?.key
                            ?: return@runCatching
                        states[host]?.currentPage = page(host)
                        requestRefresh(host)
                    }.onFailure { failed(it) }
                    return result
                }
            })
            installPhase = "install-mode-hook"
            module.hook(modeSetter).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val next = (chain.args.firstOrNull() as? Enum<*>)?.name
                    val activity = states.entries.firstOrNull { it.value.model.get() === chain.thisObject }?.key
                    // Restore original parents and dimensions before native mode
                    // observers calculate keyboard/SIM controls and navigation animation.
                    if (activity != null && (next == "NORMAL" || next == "NORMAL_HAS_INPUT")) {
                        runCatching {
                            if (page(activity) == 0) GalleryBottomBarController.suspendContactsBar(activity)
                        }.onFailure { failed(it) }
                    }
                    val result = chain.proceed()
                    if (activity != null) {
                        transitions++
                        mode = next ?: "unknown"
                        states[activity]?.currentMode = mode
                        requestRefresh(activity)
                    }
                    return result
                }
            })
            installed = true
            stage = "abi-installed-awaiting-activity"
            installPhase = "ready"
        }.onFailure { failed(it) }
        installElapsedUs = (android.os.SystemClock.elapsedRealtimeNanos() - started) / 1000L
        record("install")
    }

    private fun bind(activity: Activity): State? {
        if (!installed || activity.isFinishing || activity.isDestroyed) return null
        states[activity]?.let { return it }
        componentVersion = activity.packageManager.getPackageInfo("com.android.contacts", 0).versionName ?: "unknown"
        val container = containerField.get(activity) ?: run { stage = "container-not-ready"; return null }
        val model = modelField.get(container) ?: run { stage = "model-not-ready"; return null }
        return State(WeakReference(container), WeakReference(model)).also {
            states[activity] = it; stage = "native-model-bound"
        }
    }
    private fun page(activity: Activity): Int = states[activity]?.container?.get()?.let {
        pageGetter.invoke(it) as? Int
    } ?: -1

    private val entering = WeakHashMap<Activity, Boolean>()
    private var entryRequests = 0L
    private var entryRuns = 0L
    private var maxEntryCpuUs = 0L
    private fun queueEntry(activity: Activity, intent: Intent?) {
        if (entering.put(activity, true) == true) return
        entryRequests++
        val owner = WeakReference(activity)
        val launch = WeakReference(intent)
        val task = object : Runnable {
            var attempts = 0
            override fun run() {
                val host = owner.get() ?: return
                if (host.isDestroyed || host.isFinishing) { entering.remove(host); return }
                entryRuns++
                attempts++
                val start = android.os.SystemClock.elapsedRealtimeNanos()
                runCatching {
                    resolveHost(host)
                    enter(host, launch.get(), false)
                }.onFailure { failed(it) }
                maxEntryCpuUs = maxOf(maxEntryCpuUs, (android.os.SystemClock.elapsedRealtimeNanos() - start) / 1000L)
                record("entry")
                val state = states[host]
                if (attempts < 3 && launch.get() != null && state?.intent?.get() !== launch.get()) {
                    if (!host.window.decorView.postDelayed(this, 80L)) entering.remove(host)
                } else { entering.remove(host) }
            }
        }
        // Let the original Activity complete its first layout before native
        // keyboard observers animate. Never block a frame waiting for readiness.
        if (!activity.window.decorView.postDelayed(task, 48L)) entering.remove(activity)
    }

    private fun enter(activity: Activity, intent: Intent?, saved: Boolean) {
        val state = bind(activity) ?: return
        if (intent == null) { skipped++; stage = "missing-intent-native"; return }
        if (state.intent.get() === intent) { stage = "same-entry-native-controls"; requestRefresh(activity); return }
        // Only a plain launcher entry; never suppress an external dial request,
        // a tel URI, existing digits, saved UI or a contacts/favourites entry.
        val launcher = intent.action == Intent.ACTION_MAIN && intent.data == null
        launcherEntry = launcher
        if (saved) { restored++; stage = "waiting-for-resume"; return }
        val model = state.model.get() ?: return
        val current = valueGetter.invoke(modeGetter.invoke(model)) as? Enum<*>
        mode = current?.name ?: "unknown"
        state.currentMode = mode
        val currentPage = page(activity)
        state.currentPage = currentPage
        if (currentPage < 0 || current == null) { stage = "waiting-for-native-state"; return }
        val hasInput = !((valueGetter.invoke(inputGetter.invoke(model)) as? CharSequence).isNullOrEmpty())
        inputPresent = hasInput
        if (ContactsDialpadPolicy.shouldCollapse(launcher, saved, false, currentPage, mode, hasInput)) {
            modeSetter.invoke(model, noPad)
            val actual = valueGetter.invoke(modeGetter.invoke(model)) as? Enum<*>
            state.currentMode = actual?.name ?: "unknown"
            mode = state.currentMode
            if (mode == "NOPAD") {
                state.intent = WeakReference(intent)
                collapses++; stage = "native-collapse-state-confirmed"
            } else { stage = "collapse-not-confirmed" }
        } else {
            state.intent = WeakReference(intent)
            skipped++
            stage = when {
                !launcher -> "external-entry-native"
                saved -> "saved-entry-native"
                page(activity) != 0 -> "other-page-native"
                hasInput -> "existing-input-native"
                else -> "mode-kept-native"
            }
        }
        requestRefresh(activity)
    }
    fun shouldUseLiquidBar(activity: Activity): Boolean {
        // Optional keyboard adaptation must not disable the existing liquid bar.
        // Native parent translation/visibility still controls an unknown host.
        if (!installed) return true
        val state = states[activity] ?: return true
        if (state.currentMode == "unknown") return true
        if (state.currentPage < 0) return true
        return ContactsDialpadPolicy.useLiquidBar(state.currentPage, state.currentMode)
    }

    fun recordNativeRestore() { nativeRestores++ }

    private fun requestRefresh(activity: Activity) {
        val state = states[activity] ?: return
        if (state.refreshQueued) return
        state.refreshQueued = true
        val owner = WeakReference(activity)
        runCatching {
            activity.window.decorView.post {
                val host = owner.get() ?: return@post
                states[host]?.refreshQueued = false
                runCatching { GalleryBottomBarController.refreshContactsBar(host) }.onFailure { failed(it) }
            }
        }.onFailure { state.refreshQueued = false; failed(it) }
    }

    private fun record(event: String) {
        // Existing recorder bounds frequency/output and writes off the UI thread.
        // Only modes/booleans/counts/timing; never include Intent data or digits.
        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record(
            "contactsDialpad:$event", diagnosticState())
    }

    private fun failed(error: Throwable) {
        failures++; failureType = (error.cause ?: error).javaClass.simpleName.take(64)
        stage = "abi-or-state-failed-native"
        record("failure")
    }
}
