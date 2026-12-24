package com.example.routing

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import androidx.annotation.Keep
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Remote Binder service hosted inside Shizuku's privileged `app_process` (UID 2000 `com.android.shell`
 * or UID 0 `root`).
 *
 * ### Why This Fixes Android 17 `AttributionSource` Mismatch
 * On Android 16/17, calling `AudioManager.registerAudioPolicy` from the app process (e.g. UID 10452)
 * via `ShizukuBinderWrapper` (UID 2000) fails with:
 * `SecurityException: Calling uid: 2000 doesn't match source uid: 10452`
 *
 * Because **this** service executes natively inside Shizuku's process:
 * - `Process.myUid()` == `2000` (or `0` for root)
 * - `Binder.getCallingUid()` seen by `AudioService` == `2000`
 * - `shellContext.getAttributionSource().getUid()` == `2000`
 *
 * Every `AudioPolicy` registration, `setUidDeviceAffinity`, and `setPreferredDevicesForStrategy`
 * call therefore uses the **exact OEM/Android-version compiled `AudioManager` methods** with zero
 * UID mismatch and zero `p8:NullPointerException`.
 */
@Keep
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class PrivilegedAudioUserService : Binder {

    companion object {
        const val DESCRIPTOR = "com.example.routing.IPrivilegedAudioService"

        // Shizuku's reserved transaction code instructing a UserService to clean up and exit
        const val TX_DESTROY = 16777115 // IBinder.FIRST_CALL_TRANSACTION + 16777114

        const val TX_PING = FIRST_CALL_TRANSACTION + 1
        const val TX_APPLY_ROUTING = FIRST_CALL_TRANSACTION + 2
        const val TX_UPDATE_UID = FIRST_CALL_TRANSACTION + 3
        const val TX_CLEAR_ROUTING = FIRST_CALL_TRANSACTION + 4
        const val TX_GET_DIAGNOSTICS = FIRST_CALL_TRANSACTION + 5
        const val TX_SET_DEVICE_VOLUME = FIRST_CALL_TRANSACTION + 6
        const val TX_GET_DEVICE_VOLUMES = FIRST_CALL_TRANSACTION + 7
        const val TX_CHECK_HEALTH = FIRST_CALL_TRANSACTION + 8
        const val TX_SEND_MEDIA_PLAY = FIRST_CALL_TRANSACTION + 9
    }

    private var hostContext: Context? = null
    private var shellContext: Context? = null
    private var audioManager: AudioManager? = null
    private var iAudioService: Any? = null

    private var activeAudioPolicy: Any? = null
    private var activePolicyCallback: Any? = null
    private var activeMixHasUidRule = false
    private var activeUsingSpeakerMix = false
    private var activeSpeakerMixRuleKind = "none"
    private var activePhoneAddress = ""
    private var lastForceAlertsToPhone = true
    private var lastSelfAppUid = -1
    private val lastOtherAppUids = mutableSetOf<Int>()
    private var lastVolumeMethodNote = "not used"
    private val activeUids = mutableSetOf<Int>()
    private var initialized = false

    // Native Android 17 Focus Isolation state (Layer 1: separate MediaFocusControl per-UID!)
    private var focusEnvToken: Binder? = null
    private var focusEnvCreated = false
    private val isolatedFocusUids = mutableSetOf<Int>()
    private var lastFocusIsolationDiag: String = "not started"
    private var usingFocusIsolation = false
    private var simultaneousPlaybackEnabled = false

    // External Audio Focus Policy state (Layer 2 fallback if FocusIsolation is unavailable)
    private var focusPolicyCallbackBinder: IBinder? = null
    private var focusPolicyCallbackStub: Any? = null
    private var focusPolicyRegId: String? = null
    private var setFocusResultMethod: Method? = null
    private var lastFocusPolicyDiag: String = "not started"
    private val focusInterceptCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val focusGrantCallCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val lastFocusPackage = java.util.concurrent.atomic.AtomicReference("")
    private val lastFocusError = java.util.concurrent.atomic.AtomicReference("")
    private val recentFocusEvents = java.util.concurrent.ConcurrentLinkedDeque<String>()

    // Native Multi-Audio Focus state (AOSP MediaFocusControl)
    private var didEnableMultiFocus = false
    private var previousMultiFocusSetting: String? = null
    private var lastMultiFocusDiag: String = "not started"

    // AppOps TAKE_AUDIO_FOCUS fallback tracking (Layer 3 if ROM rejects both above)
    private val appOpsModifiedPackages = mutableSetOf<String>()
    private var usingAppOpsFocusFallback = false

    @Keep
    constructor() : super() {
        attachInterface(null, DESCRIPTOR)
    }

    @Keep
    constructor(context: Context) : super() {
        attachInterface(null, DESCRIPTOR)
        hostContext = context
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // Shizuku sends transaction 16777115 to request graceful teardown of the UserService process
        if (code == TX_DESTROY) {
            destroy()
            reply?.writeNoException()
            return true
        }

        return when (code) {
            TX_PING -> {
                data.enforceInterface(DESCRIPTOR)
                val initErr = ensureInitialized()
                reply?.writeNoException()
                reply?.writeInt(Process.myUid())
                reply?.writeString(shellContext?.packageName ?: initErr ?: "unknown")
                true
            }

            TX_APPLY_ROUTING -> {
                data.enforceInterface(DESCRIPTOR)
                val uids = data.createIntArray() ?: IntArray(0)
                val externalType = data.readInt()
                val externalAddress = data.readString().orEmpty()
                val externalSystemDeviceId = data.readInt()
                val phoneAddress = data.readString().orEmpty()
                val forceAlerts = data.readInt() != 0
                val preferPhoneMic = data.readInt() != 0
                val allowSimultaneousPlayback = if (data.dataAvail() > 0) data.readInt() != 0 else true
                val useSpeakerMix = if (data.dataAvail() > 0) data.readInt() != 0 else false
                val otherAppUids = if (data.dataAvail() > 0) (data.createIntArray() ?: IntArray(0)) else IntArray(0)
                val selfAppUid = if (data.dataAvail() > 0) data.readInt() else -1

                val res = handleApplyRouting(
                    uids = uids,
                    externalType = externalType,
                    externalAddress = externalAddress,
                    externalSystemDeviceId = externalSystemDeviceId,
                    phoneAddress = phoneAddress,
                    forceAlerts = forceAlerts,
                    preferPhoneMic = preferPhoneMic,
                    allowSimultaneousPlayback = allowSimultaneousPlayback,
                    useSpeakerMix = useSpeakerMix,
                    otherAppUids = otherAppUids,
                    selfAppUid = selfAppUid,
                )
                reply?.writeNoException()
                reply?.writeInt(if (res.success) 1 else 0)
                reply?.writeIntArray(res.appliedUids.toIntArray())
                reply?.writeString(res.mechanism)
                reply?.writeString(res.detail)
                true
            }

            TX_UPDATE_UID -> {
                data.enforceInterface(DESCRIPTOR)
                val uid = data.readInt()
                val add = data.readInt() != 0
                val externalType = data.readInt()
                val externalAddress = data.readString().orEmpty()
                val externalSystemDeviceId = data.readInt()
                val otherAppUids = if (data.dataAvail() > 0) (data.createIntArray() ?: IntArray(0)) else IntArray(0)

                val (ok, detail) = handleUpdateUid(
                    uid = uid,
                    add = add,
                    externalType = externalType,
                    externalAddress = externalAddress,
                    externalSystemDeviceId = externalSystemDeviceId,
                    otherAppUids = otherAppUids,
                )
                reply?.writeNoException()
                reply?.writeInt(if (ok) 1 else 0)
                reply?.writeString(detail)
                true
            }

            TX_CLEAR_ROUTING -> {
                data.enforceInterface(DESCRIPTOR)
                val uids = data.createIntArray() ?: IntArray(0)
                val detail = handleClearRouting(uids)
                reply?.writeNoException()
                reply?.writeString(detail)
                true
            }

            TX_GET_DIAGNOSTICS -> {
                data.enforceInterface(DESCRIPTOR)
                val diag = handleGetDiagnostics()
                reply?.writeNoException()
                reply?.writeString(diag)
                true
            }

            TX_SET_DEVICE_VOLUME -> {
                data.enforceInterface(DESCRIPTOR)
                val deviceType = data.readInt()
                val deviceAddress = data.readString().orEmpty()
                val percent = data.readInt()
                val (ok, actualPercent, note) = handleSetDeviceVolume(deviceType, deviceAddress, percent)
                reply?.writeNoException()
                reply?.writeInt(if (ok) 1 else 0)
                reply?.writeInt(actualPercent)
                reply?.writeString(note)
                true
            }

            TX_GET_DEVICE_VOLUMES -> {
                data.enforceInterface(DESCRIPTOR)
                val externalType = data.readInt()
                val externalAddress = data.readString().orEmpty()
                val phoneAddress = data.readString().orEmpty()
                val (ok, extPct, phonePct, note) = handleGetDeviceVolumes(externalType, externalAddress, phoneAddress)
                reply?.writeNoException()
                reply?.writeInt(if (ok) 1 else 0)
                reply?.writeInt(extPct)
                reply?.writeInt(phonePct)
                reply?.writeString(note)
                true
            }

            TX_CHECK_HEALTH -> {
                data.enforceInterface(DESCRIPTOR)
                val expectSpeakerMix = data.readInt() != 0
                val (healthy, reason) = handleCheckHealth(expectSpeakerMix)
                reply?.writeNoException()
                reply?.writeInt(if (healthy) 1 else 0)
                reply?.writeString(reason)
                true
            }

            TX_SEND_MEDIA_PLAY -> {
                data.enforceInterface(DESCRIPTOR)
                val targetPackages = data.createStringArray() ?: emptyArray()
                val ok = handleSendMediaPlay(targetPackages)
                reply?.writeNoException()
                reply?.writeInt(if (ok) 1 else 0)
                true
            }

            else -> super.onTransact(code, data, reply, flags)
        }
    }

    private fun destroy() {
        runCatching { handleClearRouting(activeUids.toIntArray()) }
        runCatching { destroyFocusEnvironmentIfCreated() }
        kotlin.system.exitProcess(0)
    }

    private data class ServiceApplyResult(
        val success: Boolean,
        val appliedUids: Set<Int>,
        val mechanism: String,
        val detail: String,
    )

    private fun ensureInitialized(): String? {
        if (initialized && audioManager != null && shellContext != null) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
            }

            if (Looper.myLooper() == null) {
                runCatching { Looper.prepareMainLooper() }
            }

            val ctx = resolveShellContext()
                ?: return "Failed to create com.android.shell Context inside UID ${Process.myUid()}"
            shellContext = ctx
            audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return "AudioManager unavailable in UID ${Process.myUid()}"

            iAudioService = runCatching {
                val smClass = Class.forName("android.os.ServiceManager")
                val binder = smClass.getMethod("getService", String::class.java)
                    .invoke(null, Context.AUDIO_SERVICE) as? IBinder
                if (binder != null) {
                    val stubClass = Class.forName("android.media.IAudioService\$Stub")
                    stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                } else {
                    null
                }
            }.getOrNull()

            initialized = true
            null
        } catch (t: Throwable) {
            describeThrowable(t)
        }
    }

    /**
     * Resolves a `Context` whose `packageName` and `AttributionSource` UID match `Process.myUid()`
     * (`com.android.shell` for UID 2000, or system context for UID 0).
     */
    private fun resolveShellContext(): Context? {
        val targetPkg = if (Process.myUid() == 0) "android" else "com.android.shell"

        // 1. Obtain system/current ActivityThread context
        val baseContext = runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val current = runCatching {
                atClass.getMethod("currentActivityThread").invoke(null)
            }.getOrNull() ?: runCatching {
                atClass.getMethod("systemMain").invoke(null)
            }.getOrNull()
            if (current != null) {
                atClass.getMethod("getSystemContext").invoke(current) as? Context
            } else {
                null
            }
        }.getOrNull() ?: hostContext

        if (baseContext == null) return null

        // 2. If base context already matches target package, use it directly
        if (baseContext.packageName == targetPkg) return baseContext

        // 3. Otherwise create a package context for com.android.shell so AttributionSource UID matches 2000
        return runCatching {
            baseContext.createPackageContext(targetPkg, Context.CONTEXT_IGNORE_SECURITY)
        }.getOrNull() ?: baseContext
    }

    private fun handleApplyRouting(
        uids: IntArray,
        externalType: Int,
        externalAddress: String,
        externalSystemDeviceId: Int,
        phoneAddress: String,
        forceAlerts: Boolean,
        preferPhoneMic: Boolean,
        allowSimultaneousPlayback: Boolean,
        useSpeakerMix: Boolean,
        otherAppUids: IntArray,
        selfAppUid: Int,
    ): ServiceApplyResult {
        val initErr = ensureInitialized()
        if (initErr != null) {
            return ServiceApplyResult(false, emptySet(), "UserService(UID ${Process.myUid()})", initErr)
        }

        val am = audioManager!!
        val ctx = shellContext!!
        val attrUid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { ctx.attributionSource.uid }.getOrDefault(-1)
        } else {
            Process.myUid()
        }
        val diagnostics = mutableListOf(
            "UserService UID=${Process.myUid()} attrUid=$attrUid pkg=${ctx.packageName}",
        )

        activePhoneAddress = phoneAddress
        lastForceAlertsToPhone = forceAlerts
        lastSelfAppUid = selfAppUid
        lastOtherAppUids.clear()
        otherAppUids.forEach { if (it > 0) lastOtherAppUids += it }

        // Always tear down any previous policy and focus override before registering fresh rules
        // so stale mixes or focus listeners never conflict or leak old UIDs.
        clearAudioFocusOverride()
        unregisterCurrentPolicy(am)
        activeUids.clear()

        if (useSpeakerMix) {
            return applySpeakerMixRouting(
                ctx = ctx,
                am = am,
                selectedMusicUids = uids,
                phoneAddress = phoneAddress,
                forceAlerts = forceAlerts,
                preferPhoneMic = preferPhoneMic,
                allowSimultaneousPlayback = allowSimultaneousPlayback,
                otherAppUids = otherAppUids,
                selfAppUid = selfAppUid,
                diagnostics = diagnostics,
            )
        }

        activeUsingSpeakerMix = false
        activeSpeakerMixRuleKind = "none"

        val externalDeviceInfo = findOutputDevice(am, externalSystemDeviceId, externalType, externalAddress)
        val internalType = convertDeviceTypeToInternal(externalType)
        val resolvedAddress = externalDeviceInfo?.address ?: externalAddress

        // 1. Register an AudioPolicy with a STRICTLY UID-SCOPED AudioMix (RULE_MATCH_UID)
        //    targeting the external device (e.g. Bluetooth CH-8806).
        //    - Because ONLY the selected UIDs are added via RULE_MATCH_UID (no blanket
        //      USAGE_MEDIA rule!), unselected apps like TikTok/Reels NEVER hit this mix.
        //    - Because the mix binds CH-8806 to the AudioPolicy, setUidDeviceAffinity ALSO
        //      recognizes CH-8806 instead of failing with status=-1.
        val (policyOk, uidMixOk, policyDiag) = ensurePolicyRegisteredForUids(
            ctx = ctx,
            am = am,
            targetDevice = externalDeviceInfo,
            targetUids = uids,
        )
        diagnostics += policyDiag

        // 2. Also apply setUidDeviceAffinity per selected UID when available as reinforcement
        //    (especially helpful if the ROM also accepts affinity calls alongside the UID mix).
        val applied = mutableSetOf<Int>()
        val errors = mutableListOf<String>()
        var mechanism = if (uidMixOk) {
            "UserService AudioMix (RULE_MATCH_UID)"
        } else {
            "AudioPolicy.setUidDeviceAffinity"
        }
        val policyObj = activeAudioPolicy
        val cb = activePolicyCallback

        for (uid in uids) {
            var affinityOk = false
            var lastErr = ""

            if (policyOk && policyObj != null && externalDeviceInfo != null) {
                val (ok, err) = invokePolicySetUidDeviceAffinity(policyObj, uid, listOf(externalDeviceInfo))
                if (ok) {
                    affinityOk = true
                    mechanism = if (uidMixOk) {
                        "AudioMix (RULE_MATCH_UID) + UID Affinity"
                    } else {
                        "UserService AudioPolicy.setUidDeviceAffinity"
                    }
                } else {
                    lastErr = err
                }
            }

            if (!affinityOk && cb != null && iAudioService != null) {
                val (ok, err) = invokeServiceSetUidDeviceAffinity(
                    callback = cb,
                    uid = uid,
                    deviceTypes = intArrayOf(internalType),
                    deviceAddresses = arrayOf(resolvedAddress),
                )
                if (ok) {
                    affinityOk = true
                    mechanism = if (uidMixOk) {
                        "AudioMix (RULE_MATCH_UID) + IAudioService Affinity"
                    } else {
                        "UserService IAudioService.setUidDeviceAffinity"
                    }
                } else {
                    lastErr = if (lastErr.isBlank()) err else "$lastErr; $err"
                }
            }

            // A registered RULE_MATCH_UID AudioMix routes this UID at Priority #1 on its own
            if (uidMixOk || affinityOk) {
                applied += uid
                activeUids += uid
                if (uidMixOk && !affinityOk && lastErr.isNotBlank()) {
                    diagnostics += "UID $uid routed via mix (affinity note: $lastErr)"
                }
            } else {
                errors += "UID $uid: ${lastErr.ifBlank { "policy not registered" }}"
            }
        }

        // 3. Force all UNSELECTED apps (and optionally notifications/rings/alarms) to the
        //    built-in phone speaker. Selected UIDs bypass this via the Priority #1 UID AudioMix
        //    and/or Priority #2 setUidDeviceAffinity.
        val (strategyOk, strategyDiag) = applySpeakerStrategies(am, phoneAddress, forceAlerts)
        diagnostics += if (strategyOk) strategyDiag else "Strategy pin: $strategyDiag"

        val (forceOk, forceDiag) = setForceUseForMedia(forceSpeaker = true)
        diagnostics += forceDiag
        if (!forceOk && !strategyOk) {
            diagnostics += "WARNING: unselected media may still play on Bluetooth"
        }

        // 4. Simultaneous playback focus isolation (prevents phone-speaker apps like TikTok
        //    from pausing/ducking Bluetooth music via exclusive AUDIOFOCUS_GAIN).
        simultaneousPlaybackEnabled = allowSimultaneousPlayback
        if (allowSimultaneousPlayback && applied.isNotEmpty()) {
            val (focusOk, focusDiag) = applySimultaneousFocusOverride(ctx, applied.toIntArray())
            diagnostics += focusDiag
            if (!focusOk) {
                diagnostics += "WARNING: apps may still pause each other on focus change"
            }
        } else if (!allowSimultaneousPlayback) {
            diagnostics += "Simultaneous focus: disabled"
        }

        // 5. Optional Beta: prefer built-in phone mic while keeping Bluetooth A2DP output
        if (preferPhoneMic) {
            val (micOk, micDiag) = applyPhoneMicrophonePreference(am)
            diagnostics += if (micOk) "Beta mic lock active" else "Beta mic: $micDiag"
        }

        val success = applied.isNotEmpty()
        val detail = if (success) {
            "Routed ${applied.size} UID(s) via $mechanism. ${diagnostics.joinToString(" • ")}"
        } else {
            "UID affinity failed (${errors.take(2).joinToString("; ")}). [${diagnostics.joinToString("; ")}]"
        }

        return ServiceApplyResult(success, applied, mechanism, detail)
    }

    private fun handleUpdateUid(
        uid: Int,
        add: Boolean,
        externalType: Int,
        externalAddress: String,
        externalSystemDeviceId: Int,
        otherAppUids: IntArray,
    ): Pair<Boolean, String> {
        val initErr = ensureInitialized()
        if (initErr != null) return false to initErr
        val am = audioManager!!
        val ctx = shellContext!!

        if (otherAppUids.isNotEmpty()) {
            lastOtherAppUids.clear()
            otherAppUids.forEach { if (it > 0) lastOtherAppUids += it }
        }

        if (add) activeUids += uid else activeUids -= uid
        if (usingFocusIsolation && simultaneousPlaybackEnabled) {
            updateFocusIsolationForUid(uid, isolate = add)
        }
        if (usingAppOpsFocusFallback) {
            updateAppOpsForUid(ctx, uid, ignore = add)
        }

        // Speaker-Mix hot update: rebuild the speaker AudioMix excluding the updated music UID set
        if (activeUsingSpeakerMix) {
            unregisterCurrentPolicy(am)
            if (activeUids.isEmpty()) {
                return true to "No active music UIDs left"
            }
            val speakerDevice = findOutputDevice(am, -1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, activePhoneAddress)
                ?: return false to "Built-in speaker device not found"
            val (ok, ruleKind, diag) = ensureSpeakerMixRegistered(
                ctx = ctx,
                am = am,
                speakerDevice = speakerDevice,
                excludedMusicUids = activeUids.toIntArray(),
                otherAppUids = lastOtherAppUids.toIntArray(),
                selfAppUid = lastSelfAppUid,
                forceAlerts = lastForceAlertsToPhone,
            )
            activeSpeakerMixRuleKind = ruleKind
            return ok to diag
        }

        // When using a UID-scoped AudioMix, rebuild the lightweight policy immediately so the
        // RULE_MATCH_UID list stays exact for all added/removed apps while speaker stays pinned.
        val deviceInfo = findOutputDevice(am, externalSystemDeviceId, externalType, externalAddress)
        if (activeMixHasUidRule || activeAudioPolicy == null) {
            unregisterCurrentPolicy(am)
            if (activeUids.isEmpty()) {
                return true to "No active UIDs left"
            }
            val (ok, mixOk, diag) = ensurePolicyRegisteredForUids(
                ctx = ctx,
                am = am,
                targetDevice = deviceInfo,
                targetUids = activeUids.toIntArray(),
            )
            if (ok && mixOk) {
                if (deviceInfo != null && activeAudioPolicy != null) {
                    activeUids.forEach { targetUid ->
                        invokePolicySetUidDeviceAffinity(activeAudioPolicy!!, targetUid, listOf(deviceInfo))
                    }
                }
                return true to "Updated UID mix (${activeUids.size} app(s))"
            }
            return false to diag
        }

        val policyObj = activeAudioPolicy
        val cb = activePolicyCallback
        return if (add) {
            if (policyObj != null && deviceInfo != null) {
                val (ok, err) = invokePolicySetUidDeviceAffinity(policyObj, uid, listOf(deviceInfo))
                if (ok) return true to "Added UID $uid via AudioPolicy"
                if (cb != null && iAudioService != null) {
                    return invokeServiceSetUidDeviceAffinity(
                        cb,
                        uid,
                        intArrayOf(convertDeviceTypeToInternal(externalType)),
                        arrayOf(deviceInfo.address),
                    )
                }
                return false to err
            }
            false to "No active AudioPolicy"
        } else {
            var ok = false
            if (policyObj != null) ok = invokePolicyRemoveUidDeviceAffinity(policyObj, uid)
            if (!ok && cb != null && iAudioService != null) ok = invokeServiceRemoveUidDeviceAffinity(cb, uid)
            ok to if (ok) "Removed UID $uid" else "Remove failed for UID $uid"
        }
    }

    private fun handleClearRouting(uids: IntArray): String {
        val am = audioManager
        val policyObj = activeAudioPolicy
        val cb = activePolicyCallback
        val allUids = (activeUids + uids.toSet()).toSet()

        allUids.forEach { uid ->
            if (policyObj != null) invokePolicyRemoveUidDeviceAffinity(policyObj, uid)
            if (cb != null && iAudioService != null) invokeServiceRemoveUidDeviceAffinity(cb, uid)
        }
        activeUids.clear()

        // Always remove simultaneous focus override & restore any AppOps entries first
        val focusClearNote = clearAudioFocusOverride()

        // Restore default media routing (clear FORCE_SPEAKER and preferred strategy pins)
        setForceUseForMedia(forceSpeaker = false)
        if (am != null) {
            clearSpeakerStrategies(am)
            unregisterCurrentPolicy(am)
        }
        activeAudioPolicy = null
        activePolicyCallback = null
        activeMixHasUidRule = false
        activeUsingSpeakerMix = false
        activeSpeakerMixRuleKind = "none"
        return "Cleared ${allUids.size} UID(s), reset speaker force-use, unregistered policy ($focusClearNote)"
    }

    private fun unregisterCurrentPolicy(am: AudioManager) {
        val policyObj = activeAudioPolicy
        if (policyObj != null) {
            runCatching {
                am.javaClass.getMethod("unregisterAudioPolicyAsync", policyObj.javaClass)
                    .invoke(am, policyObj)
            }.onFailure {
                runCatching {
                    am.javaClass.getMethod("unregisterAudioPolicy", policyObj.javaClass)
                        .invoke(am, policyObj)
                }
            }
        }
        activeAudioPolicy = null
        activePolicyCallback = null
        activeMixHasUidRule = false
    }

    /**
     * Registers a strictly UID-scoped `AudioPolicy` (`RULE_MATCH_UID`) targeting [targetDevice].
     * Returns `Triple(policyRegistered, uidMixActive, diagnosticSummary)`.
     */
    private fun ensurePolicyRegisteredForUids(
        ctx: Context,
        am: AudioManager,
        targetDevice: AudioDeviceInfo?,
        targetUids: IntArray,
    ): Triple<Boolean, Boolean, String> {
        val attempts = mutableListOf<String>()

        if (targetDevice != null && targetUids.isNotEmpty()) {
            // Use explicit 48kHz (then 44.1kHz) first — omitting setFormat ("auto") stopped
            // RULE_MATCH_UID routing to Bluetooth A2DP (CH-8806) on Android 17.
            val formatConfigs = listOf(48000 to "48k", 44100 to "44.1k", 0 to "auto")
            for ((sampleRate, label) in formatConfigs) {
                val (ok, err) = buildAndRegisterPolicy(
                    ctx = ctx,
                    am = am,
                    targetDevice = targetDevice,
                    targetUids = targetUids,
                    sampleRate = sampleRate,
                )
                if (ok) {
                    activeMixHasUidRule = true
                    return Triple(
                        true,
                        true,
                        "UID AudioMix registered (${targetUids.size} UID(s) → ${targetDevice.productName}, $label)",
                    )
                }
                attempts += "uidMix[$label]=$err"
            }
        }

        // Last-resort fallback: minimal affinity-only policy if UID mix fails on an unusual HAL
        val (okMin, errMin) = buildAndRegisterPolicy(
            ctx = ctx,
            am = am,
            targetDevice = null,
            targetUids = IntArray(0),
            sampleRate = 0,
        )
        if (okMin) {
            activeMixHasUidRule = false
            return Triple(
                true,
                false,
                "Affinity-only policy registered (mix fallback: ${attempts.joinToString(" | ")})",
            )
        }
        attempts += "minimal=$errMin"

        return Triple(false, false, "Policy registration failed (${attempts.joinToString(" | ")})")
    }

    private fun buildAndRegisterPolicy(
        ctx: Context,
        am: AudioManager,
        targetDevice: AudioDeviceInfo?,
        targetUids: IntArray,
        sampleRate: Int,
    ): Pair<Boolean, String> {
        return try {
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val builderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val builderCtor: Constructor<*> = builderClass.getConstructor(Context::class.java)
            val builder = builderCtor.newInstance(ctx)

            runCatching {
                builderClass.getMethod("setLooper", Looper::class.java)
                    .invoke(builder, Looper.getMainLooper())
            }

            if (targetDevice != null && targetUids.isNotEmpty()) {
                val (mixingRule, ruleErr) = buildUidOnlyMixingRule(targetUids)
                if (mixingRule == null) {
                    return false to "uidRule:$ruleErr"
                }
                val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
                val mixRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
                val mixBuilder = mixBuilderClass.getConstructor(mixRuleClass).newInstance(mixingRule)

                if (sampleRate > 0) {
                    val format = AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                    mixBuilderClass.getMethod("setFormat", AudioFormat::class.java)
                        .invoke(mixBuilder, format)
                }

                val routeFlagRender = runCatching {
                    Class.forName("android.media.audiopolicy.AudioMix")
                        .getField("ROUTE_FLAG_RENDER")
                        .getInt(null)
                }.getOrDefault(0x1)

                mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
                    .invoke(mixBuilder, routeFlagRender)
                mixBuilderClass.getMethod("setDevice", AudioDeviceInfo::class.java)
                    .invoke(mixBuilder, targetDevice)

                val audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder)
                val audioMixClass = Class.forName("android.media.audiopolicy.AudioMix")
                builderClass.getMethod("addMix", audioMixClass).invoke(builder, audioMix)
            }

            val policy = builderClass.getMethod("build").invoke(builder)
                ?: return false to "Builder.build() returned null"

            // Call AudioManager.registerAudioPolicy natively inside UID 2000 (com.android.shell)!
            val regMethod = am.javaClass.getMethod("registerAudioPolicy", policyClass)
            val resultCode = regMethod.invoke(am, policy) as? Int ?: -1
            if (resultCode == 0) {
                activeAudioPolicy = policy
                activePolicyCallback = extractPolicyCallback(policy)
                return true to "ok"
            }

            // Fallback: check direct IAudioService.registerAudioPolicy with valid AttributionSource
            val cfg = extractPolicyConfig(policy)
            val cb = extractPolicyCallback(policy)
            if (cfg != null && cb != null && iAudioService != null) {
                val (directOk, directInfo) = invokeDirectRegisterWithAttribution(cfg, cb, ctx)
                if (directOk) {
                    runCatching {
                        policy.javaClass.getDeclaredField("mRegistrationId").apply { isAccessible = true }
                            .set(policy, directInfo)
                        policy.javaClass.getDeclaredField("mStatus").apply { isAccessible = true }
                            .setInt(policy, 2)
                    }
                    activeAudioPolicy = policy
                    activePolicyCallback = cb
                    return true to "ok(direct:$directInfo)"
                }
                return false to "amStatus=$resultCode, direct=$directInfo"
            }

            false to "amStatus=$resultCode"
        } catch (t: Throwable) {
            false to describeThrowable(t)
        }
    }

    /**
     * Builds an `AudioMixingRule` matching ONLY the specified application UIDs
     * (`RULE_MATCH_UID` + `MIX_ROLE_PLAYERS`). Does NOT add any broad `USAGE_MEDIA` rule,
     * ensuring unselected apps never get pulled into the Bluetooth mix.
     */
    private fun buildUidOnlyMixingRule(uids: IntArray): Pair<Any?, String> {
        return try {
            val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()

            // Set targetMixRole = MIX_ROLE_PLAYERS (0) when supported (Android 12+)
            val mixRolePlayers = runCatching {
                Class.forName("android.media.audiopolicy.AudioMix")
                    .getField("MIX_ROLE_PLAYERS")
                    .getInt(null)
            }.getOrDefault(0)
            runCatching {
                ruleBuilderClass.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                    .invoke(ruleBuilder, mixRolePlayers)
            }

            val ruleMatchUid = runCatching {
                ruleClass.getField("RULE_MATCH_UID").getInt(null)
            }.getOrDefault(0x4)

            val addMixRuleMethod = ruleBuilderClass.methods.firstOrNull {
                it.name == "addMixRule" && it.parameterTypes.size == 2
            } ?: return null to "addMixRule missing"

            for (uid in uids) {
                addMixRuleMethod.invoke(ruleBuilder, ruleMatchUid, uid)
            }

            val built = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)
            built to "ok"
        } catch (t: Throwable) {
            null to describeThrowable(t)
        }
    }

    /**
     * Forces default (non-UID-affined) media audio to the built-in phone speaker using
     * `AudioSystem.setForceUse(FOR_MEDIA=1, FORCE_SPEAKER=1)` (or resets to `FORCE_NONE=0`).
     *
     * Because `setUidDeviceAffinity` sits ABOVE `setForceUse` in Android's AudioPolicyManager
     * precedence hierarchy, selected apps stay locked to Bluetooth while TikTok/Reels/system media
     * play cleanly from the phone speaker simultaneously.
     */
    private fun setForceUseForMedia(forceSpeaker: Boolean): Pair<Boolean, String> {
        val forMedia = 1 // AudioSystem.FOR_MEDIA
        val forceConfig = if (forceSpeaker) 1 else 0 // FORCE_SPEAKER = 1, FORCE_NONE = 0
        val errors = mutableListOf<String>()
        var anyOk = false
        val notes = mutableListOf<String>()

        // 1. IAudioService.setForceUse(int usage, int config, String eventSource) FIRST
        //    so AudioService's internal cached mForcedUseForMedia stays synced and doesn't reset to 0!
        val svc = iAudioService
        if (svc != null) {
            try {
                val m = svc.javaClass.methods.firstOrNull {
                    it.name == "setForceUse" && it.parameterTypes.size >= 2
                }
                if (m != null) {
                    val res = when (m.parameterTypes.size) {
                        3 -> m.invoke(svc, forMedia, forceConfig, "SeparateSound")
                        2 -> m.invoke(svc, forMedia, forceConfig)
                        else -> null
                    }
                    if (res == 0 || res == Unit || res == null) {
                        anyOk = true
                        notes += "IAudioService"
                    } else {
                        errors += "IAudioService=$res"
                    }
                }
            } catch (t: Throwable) {
                errors += "IAudioService=${describeThrowable(t)}"
            }
        }

        // 2. Direct AudioSystem.setForceUse(int usage, int config) to reinforce native AudioPolicyManager
        try {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val m = audioSystemClass.getMethod(
                "setForceUse",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            val res = m.invoke(null, forMedia, forceConfig)
            if (res == 0 || res == Unit || res == null) {
                anyOk = true
                notes += "AudioSystem"
            } else {
                errors += "AudioSystem=$res"
            }
        } catch (t: Throwable) {
            errors += "AudioSystem=${describeThrowable(t)}"
        }

        val readBack = runCatching {
            Class.forName("android.media.AudioSystem")
                .getMethod("getForceUse", Int::class.javaPrimitiveType)
                .invoke(null, forMedia) as? Int
        }.getOrNull()

        val errSuffix = if (errors.isNotEmpty()) ", note=${errors.joinToString(";")}" else ""
        return if (anyOk) {
            true to if (forceSpeaker) {
                "Forced default media → Phone Speaker (FORCE_SPEAKER via ${notes.joinToString("+")}, readBack=$readBack$errSuffix)"
            } else {
                "Reset FOR_MEDIA → FORCE_NONE (via ${notes.joinToString("+")}, readBack=$readBack$errSuffix)"
            }
        } else {
            false to "Force speaker failed (${errors.joinToString(", ")})"
        }
    }

    private fun invokeDirectRegisterWithAttribution(
        config: Any,
        callback: Any,
        ctx: Context,
    ): Pair<Boolean, String> {
        val svc = iAudioService ?: return false to "iAudioService null"
        val candidates = svc.javaClass.methods.filter {
            it.name == "registerAudioPolicy" && it.parameterTypes.size >= 2
        }
        val errors = mutableListOf<String>()
        for (method in candidates.sortedBy { it.parameterTypes.size }) {
            try {
                val args = arrayOfNulls<Any?>(method.parameterTypes.size)
                args[0] = config
                args[1] = callback
                for (i in 2 until args.size) {
                    val pType = method.parameterTypes[i]
                    args[i] = when {
                        pType == Boolean::class.javaPrimitiveType || pType == Boolean::class.java -> false
                        pType == Int::class.javaPrimitiveType || pType == Int::class.java -> 0
                        pType == String::class.java -> ctx.packageName
                        pType.name == "android.content.AttributionSource" -> {
                            runCatching { ctx.attributionSource }.getOrNull()
                        }
                        else -> null
                    }
                }
                val result = method.invoke(svc, *args)
                if (result is String && result.isNotBlank()) return true to result
                errors += "p${args.size}=null"
            } catch (t: Throwable) {
                errors += "p${method.parameterTypes.size}:${describeThrowable(t)}"
            }
        }
        return false to errors.joinToString(",")
    }

    /**
     * Locates audio product strategies across Android 12–17 API locations:
     * 1. `AudioManager.getAudioProductStrategies()` (preferred on Android 16/17)
     * 2. `IAudioService.getAudioProductStrategies()`
     * 3. `AudioProductStrategy.getAudioProductStrategies()` (Android 12–15)
     */
    private fun getProductStrategies(am: AudioManager): Pair<List<Any>?, String> {
        val errors = mutableListOf<String>()

        // 1. AudioManager.getAudioProductStrategies()
        try {
            val m = am.javaClass.methods.firstOrNull {
                it.name == "getAudioProductStrategies" && it.parameterTypes.isEmpty()
            }
            if (m != null) {
                @Suppress("UNCHECKED_CAST")
                val list = m.invoke(am) as? List<Any>
                if (!list.isNullOrEmpty()) return list to "AudioManager"
                errors += "am=empty"
            } else {
                errors += "am=missing"
            }
        } catch (t: Throwable) {
            errors += "am=${describeThrowable(t)}"
        }

        // 2. IAudioService.getAudioProductStrategies()
        val svc = iAudioService
        if (svc != null) {
            try {
                val m = svc.javaClass.methods.firstOrNull {
                    it.name == "getAudioProductStrategies" && it.parameterTypes.isEmpty()
                }
                if (m != null) {
                    @Suppress("UNCHECKED_CAST")
                    val list = m.invoke(svc) as? List<Any>
                    if (!list.isNullOrEmpty()) return list to "IAudioService"
                    errors += "svc=empty"
                } else {
                    errors += "svc=missing"
                }
            } catch (t: Throwable) {
                errors += "svc=${describeThrowable(t)}"
            }
        }

        // 3. Legacy AudioProductStrategy.getAudioProductStrategies()
        try {
            val strategyClass = Class.forName("android.media.audiopolicy.AudioProductStrategy")
            val m = strategyClass.methods.firstOrNull {
                it.name == "getAudioProductStrategies" && it.parameterTypes.isEmpty()
            }
            if (m != null) {
                @Suppress("UNCHECKED_CAST")
                val list = m.invoke(null) as? List<Any>
                if (!list.isNullOrEmpty()) return list to "AudioProductStrategy"
                errors += "cls=empty"
            } else {
                errors += "cls=missing"
            }
        } catch (t: Throwable) {
            errors += "cls=${describeThrowable(t)}"
        }

        return null to errors.joinToString(", ")
    }

    private fun applySpeakerStrategies(
        am: AudioManager,
        phoneAddress: String,
        forceAlertsToPhone: Boolean,
    ): Pair<Boolean, String> {
        return try {
            val (strategies, sourceOrErr) = getProductStrategies(am)
            if (strategies.isNullOrEmpty()) {
                return false to sourceOrErr
            }

            val attrClass = Class.forName("android.media.AudioDeviceAttributes")
            val speakerAttr = attrClass.getConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).newInstance(2 /* ROLE_OUTPUT */, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, phoneAddress)

            val targetUsages = buildSet {
                add(AudioAttributes.USAGE_MEDIA)
                add(AudioAttributes.USAGE_GAME)
                if (forceAlertsToPhone) {
                    add(AudioAttributes.USAGE_NOTIFICATION)
                    add(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    add(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    add(AudioAttributes.USAGE_ALARM)
                }
            }

            val strategyClass = Class.forName("android.media.audiopolicy.AudioProductStrategy")
            val amSetPref = am.javaClass.methods.firstOrNull {
                (it.name == "setPreferredDevicesForStrategy" || it.name == "setPreferredDeviceForStrategy") &&
                    it.parameterTypes.size == 2
            }

            var appliedCount = 0
            for (strategy in strategies) {
                val matches = targetUsages.any { usage ->
                    val attrs = AudioAttributes.Builder().setUsage(usage).build()
                    runCatching {
                        strategyClass.getMethod("supportsAudioAttributes", AudioAttributes::class.java)
                            .invoke(strategy, attrs) as? Boolean == true
                    }.getOrDefault(false)
                }
                if (!matches) continue

                // Prefer AudioManager.setPreferredDevicesForStrategy(AudioProductStrategy, List<AudioDeviceAttributes>)
                var setOk = false
                if (amSetPref != null && amSetPref.parameterTypes[0].isInstance(strategy)) {
                    val res = runCatching {
                        if (amSetPref.parameterTypes[1] == List::class.java) {
                            amSetPref.invoke(am, strategy, listOf(speakerAttr))
                        } else {
                            amSetPref.invoke(am, strategy, speakerAttr)
                        }
                    }.getOrNull()
                    setOk = res == 0 || res == true
                }

                // Fallback: IAudioService.setPreferredDevicesForStrategy(int strategyId, List<AudioDeviceAttributes>)
                if (!setOk && iAudioService != null) {
                    val strategyId = runCatching {
                        strategyClass.getMethod("getId").invoke(strategy) as? Int
                    }.getOrNull()
                    val svcSetPref = iAudioService!!.javaClass.methods.firstOrNull {
                        it.name == "setPreferredDevicesForStrategy" || it.name == "setPreferredDeviceForStrategy"
                    }
                    if (strategyId != null && svcSetPref != null) {
                        val res = runCatching {
                            if (svcSetPref.parameterTypes[1] == List::class.java) {
                                svcSetPref.invoke(iAudioService, strategyId, listOf(speakerAttr))
                            } else {
                                svcSetPref.invoke(iAudioService, strategyId, speakerAttr)
                            }
                        }.getOrNull()
                        setOk = res == 0 || res == true
                    }
                }
                if (setOk) appliedCount++
            }

            if (appliedCount > 0) {
                true to "Pinned $appliedCount strategy slot(s) ($sourceOrErr)"
            } else {
                false to "0/${strategies.size} strategies accepted speaker pin ($sourceOrErr)"
            }
        } catch (t: Throwable) {
            false to describeThrowable(t)
        }
    }

    private fun clearSpeakerStrategies(am: AudioManager) {
        val (strategies, _) = getProductStrategies(am)
        if (strategies.isNullOrEmpty()) return
        val strategyClass = runCatching {
            Class.forName("android.media.audiopolicy.AudioProductStrategy")
        }.getOrNull() ?: return

        val amClear = am.javaClass.methods.firstOrNull {
            (it.name == "removePreferredDevicesForStrategy" || it.name == "removePreferredDeviceForStrategy") &&
                it.parameterTypes.size == 1
        }
        val svcClear = iAudioService?.javaClass?.methods?.firstOrNull {
            it.name == "removePreferredDevicesForStrategy" || it.name == "removePreferredDeviceForStrategy"
        }

        for (strategy in strategies) {
            if (amClear != null && amClear.parameterTypes[0].isInstance(strategy)) {
                runCatching { amClear.invoke(am, strategy) }
            } else if (svcClear != null && iAudioService != null) {
                val id = runCatching { strategyClass.getMethod("getId").invoke(strategy) as? Int }.getOrNull()
                if (id != null) runCatching { svcClear.invoke(iAudioService, id) }
            }
        }
    }

    private fun applyPhoneMicrophonePreference(am: AudioManager): Pair<Boolean, String> {
        return try {
            val builtInMic = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                ?: return false to "no built-in mic"
            val attrClass = Class.forName("android.media.AudioDeviceAttributes")
            val micAttr = attrClass.getConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).newInstance(1 /* ROLE_INPUT */, AudioDeviceInfo.TYPE_BUILTIN_MIC, builtInMic.address)

            val m = am.javaClass.methods.firstOrNull {
                it.name == "setPreferredDevicesForCapturePreset" && it.parameterTypes.size == 2
            } ?: iAudioService?.javaClass?.methods?.firstOrNull {
                it.name == "setPreferredDevicesForCapturePreset" && it.parameterTypes.size == 2
            } ?: return false to "method not found"

            val targetObj = if (m.declaringClass == am.javaClass) am else iAudioService
            val res = m.invoke(targetObj, 1 /* MIC */, listOf(micAttr))
            val ok = res == 0 || res == true
            ok to if (ok) "ok" else "status=$res"
        } catch (t: Throwable) {
            false to describeThrowable(t)
        }
    }

    /**
     * Enables simultaneous dual-app audio playback without pausing or ducking:
     *
     * 1. **Layer 1 (Primary):** Registers a separate mix-less external audio focus `AudioPolicy`
     *    (`hasFocusListener = true`, `isFocusPolicy = true`) whose callback immediately answers
     *    every incoming `notifyAudioFocusRequest` with `AUDIOFOCUS_REQUEST_GRANTED` via
     *    `IAudioService.setFocusRequestResultFromExtPolicy`. Because `MediaFocusControl` does not
     *    auto-evict existing holders when an external focus policy is active, both the Bluetooth
     *    music app and phone-speaker apps (TikTok, Reels, Shorts, calls, alarms) receive GRANTED
     *    and never pause or duck each other.
     *
     * 2. **Layer 2 (Fallback):** If the ROM rejects external focus policies, falls back to
     *    `appops set <pkg> TAKE_AUDIO_FOCUS ignore` for the routed app(s), tracking every modified
     *    package so [clearAudioFocusOverride] restores it cleanly to `default` on stop/destroy.
     */
    private fun applySimultaneousFocusOverride(
        ctx: Context,
        uids: IntArray,
    ): Pair<Boolean, String> {
        focusInterceptCount.set(0)
        focusGrantCallCount.set(0)
        lastFocusPackage.set("")
        lastFocusError.set("")
        recentFocusEvents.clear()

        // Layer 1 (PRIMARY — Android 17+ native per-UID Focus Isolation):
        // Places routed app UID(s) in an independent MediaFocusControl environment so
        // Bluetooth music and phone-speaker apps (TikTok/Reels/calls) have completely
        // separate focus stacks and NEVER pause, duck, or abandon each other.
        val (isoOk, isoDiag) = applyFocusIsolation(uids)
        lastFocusIsolationDiag = isoDiag
        if (isoOk) {
            usingFocusIsolation = true
            usingAppOpsFocusFallback = false
            lastFocusPolicyDiag = "bypassed (native FocusIsolation active)"
            return true to isoDiag
        }
        usingFocusIsolation = false

        // Layer 2 (Fallback for Android 12–16 or if FocusIsolation is unavailable):
        // Attempt AOSP Multi-Audio Focus + register External Audio Focus Policy.
        val (multiOk, multiDiag) = enableMultiAudioFocus()
        lastMultiFocusDiag = multiDiag

        val (policyOk, policyDiag) = registerExternalFocusPolicy(ctx)
        lastFocusPolicyDiag = policyDiag
        if (policyOk) {
            usingAppOpsFocusFallback = false
            return true to "$policyDiag | $multiDiag | iso=$isoDiag"
        }

        // Layer 3 (Last-resort fallback): AppOps TAKE_AUDIO_FOCUS ignore on routed packages
        val (appOpsOk, appOpsDiag) = applyAppOpsFocusFallback(ctx, uids)
        if (appOpsOk) {
            usingAppOpsFocusFallback = true
            return true to "$appOpsDiag | $multiDiag | iso=$isoDiag | policyErr=$policyDiag"
        }

        return multiOk to "FocusOverride: iso=$isoDiag | multi=$multiDiag | policyErr=$policyDiag | appopsErr=$appOpsDiag"
    }

    /**
     * Uses Android 17 `IAudioService.createFocusEnvironment(IBinder)` +
     * `enterFocusIsolation(int uid, IBinder token)` to move routed UID(s) into a
     * dedicated `MediaFocusControl` focus stack completely isolated from the phone speaker stack.
     *
     * Note: We intentionally reuse a single persistent [focusEnvToken] across routing toggles
     * and only call `destroyFocusEnvironment` when the UserService process exits, avoiding
     * AOSP's known HandlerThread leak when focus environments are repeatedly created/destroyed.
     */
    private fun applyFocusIsolation(uids: IntArray): Pair<Boolean, String> {
        val svc = iAudioService ?: return false to "iAudioService null"
        return try {
            val createMethod = svc.javaClass.methods.firstOrNull {
                it.name == "createFocusEnvironment" &&
                    it.parameterTypes.size == 1 &&
                    IBinder::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: return false to "createFocusEnvironment missing"

            val enterMethod = svc.javaClass.methods.firstOrNull {
                it.name == "enterFocusIsolation" &&
                    it.parameterTypes.size == 2 &&
                    (it.parameterTypes[0] == Int::class.javaPrimitiveType || it.parameterTypes[0] == Int::class.java) &&
                    IBinder::class.java.isAssignableFrom(it.parameterTypes[1])
            } ?: return false to "enterFocusIsolation missing"

            val token = focusEnvToken ?: Binder().also { focusEnvToken = it }

            if (!focusEnvCreated) {
                val created = createMethod.invoke(svc, token) as? Boolean ?: false
                if (!created) {
                    return false to "createFocusEnvironment returned false"
                }
                focusEnvCreated = true
            }

            val exitMethod = svc.javaClass.methods.firstOrNull {
                it.name == "exitFocusIsolation" &&
                    it.parameterTypes.size == 2 &&
                    IBinder::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                    (it.parameterTypes[1] == Int::class.javaPrimitiveType || it.parameterTypes[1] == Int::class.java)
            }

            val succeeded = mutableListOf<Int>()
            val alreadyIsolated = mutableListOf<Int>()
            val failures = mutableListOf<String>()
            for (uid in uids) {
                var entered = runCatching {
                    enterMethod.invoke(svc, uid, token) as? Boolean ?: false
                }.onFailure { err ->
                    failures += "UID $uid:${describeThrowable(err)}"
                }.getOrDefault(false)

                // If false, the UID may still be isolated from an earlier cycle; try exiting with our token and re-entering
                if (!entered && exitMethod != null && failures.none { it.startsWith("UID $uid:") }) {
                    val exited = runCatching {
                        exitMethod.invoke(svc, token, uid) as? Boolean ?: false
                    }.getOrDefault(false)
                    if (exited) {
                        entered = runCatching {
                            enterMethod.invoke(svc, uid, token) as? Boolean ?: false
                        }.getOrDefault(false)
                    } else {
                        // Already held in isolation inside MediaFocusControl (do NOT fall back to ExternalFocusPolicy!)
                        alreadyIsolated += uid
                    }
                }

                if (entered) {
                    isolatedFocusUids += uid
                    succeeded += uid
                } else if (uid in alreadyIsolated) {
                    isolatedFocusUids += uid
                } else if (failures.none { it.startsWith("UID $uid:") }) {
                    failures += "UID $uid:false"
                }
            }

            if (succeeded.isNotEmpty() || alreadyIsolated.isNotEmpty()) {
                val activeList = (succeeded + alreadyIsolated).distinct().joinToString(",")
                val stateLabel = if (alreadyIsolated.isNotEmpty() && succeeded.isEmpty()) "ALREADY_ACTIVE" else "ACTIVE"
                val note = if (failures.isNotEmpty()) " (failed: ${failures.joinToString(",")})" else ""
                true to "FocusIsolation=$stateLabel(UIDs=$activeList)$note"
            } else {
                false to "enterFocusIsolation failed (${failures.joinToString(",")})"
            }
        } catch (t: Throwable) {
            false to "FocusIsolation:${describeThrowable(t)}"
        }
    }

    private fun updateFocusIsolationForUid(uid: Int, isolate: Boolean) {
        val svc = iAudioService ?: return
        val token = focusEnvToken ?: return
        if (!focusEnvCreated) return
        if (isolate) {
            val enterMethod = svc.javaClass.methods.firstOrNull {
                it.name == "enterFocusIsolation" &&
                    it.parameterTypes.size == 2 &&
                    (it.parameterTypes[0] == Int::class.javaPrimitiveType || it.parameterTypes[0] == Int::class.java) &&
                    IBinder::class.java.isAssignableFrom(it.parameterTypes[1])
            } ?: return
            val ok = runCatching { enterMethod.invoke(svc, uid, token) as? Boolean ?: false }.getOrDefault(false)
            if (ok) isolatedFocusUids += uid
        } else {
            val exitMethod = svc.javaClass.methods.firstOrNull {
                it.name == "exitFocusIsolation" &&
                    it.parameterTypes.size == 2 &&
                    IBinder::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                    (it.parameterTypes[1] == Int::class.javaPrimitiveType || it.parameterTypes[1] == Int::class.java)
            } ?: return
            runCatching { exitMethod.invoke(svc, token, uid) }
            isolatedFocusUids -= uid
        }
    }

    private fun exitAllIsolatedUids(): String {
        if (isolatedFocusUids.isEmpty()) return "no isolated UIDs"
        val svc = iAudioService
        val token = focusEnvToken
        val count = isolatedFocusUids.size
        if (svc != null && token != null) {
            val exitMethod = svc.javaClass.methods.firstOrNull {
                it.name == "exitFocusIsolation" &&
                    it.parameterTypes.size == 2 &&
                    IBinder::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                    (it.parameterTypes[1] == Int::class.javaPrimitiveType || it.parameterTypes[1] == Int::class.java)
            }
            if (exitMethod != null) {
                isolatedFocusUids.toList().forEach { uid ->
                    runCatching { exitMethod.invoke(svc, token, uid) }
                }
            }
        }
        isolatedFocusUids.clear()
        usingFocusIsolation = false
        return "exited FocusIsolation($count UID(s))"
    }

    private fun destroyFocusEnvironmentIfCreated() {
        exitAllIsolatedUids()
        val svc = iAudioService ?: return
        val token = focusEnvToken ?: return
        if (!focusEnvCreated) return
        val destroyMethod = svc.javaClass.methods.firstOrNull {
            it.name == "destroyFocusEnvironment" &&
                it.parameterTypes.size == 1 &&
                IBinder::class.java.isAssignableFrom(it.parameterTypes[0])
        }
        if (destroyMethod != null) {
            runCatching { destroyMethod.invoke(svc, token) }
        }
        focusEnvCreated = false
        focusEnvToken = null
    }

    private fun enableMultiAudioFocus(): Pair<Boolean, String> {
        val svc = iAudioService
        val notes = mutableListOf<String>()
        var anyOk = false

        // Remember existing setting value so stopRouting() restores it cleanly
        if (previousMultiFocusSetting == null) {
            previousMultiFocusSetting = readSystemSetting("multi_audio_focus_enabled")
        }

        if (svc != null) {
            val m = svc.javaClass.methods.firstOrNull {
                it.name == "setMultiAudioFocusEnabled" && it.parameterTypes.size == 1 &&
                    (it.parameterTypes[0] == Boolean::class.javaPrimitiveType || it.parameterTypes[0] == Boolean::class.java)
            }
            if (m != null) {
                runCatching { m.invoke(svc, true) }
                    .onSuccess {
                        didEnableMultiFocus = true
                        anyOk = true
                        notes += "IAudioService=on"
                    }
                    .onFailure {
                        notes += "IAudioService=${describeThrowable(it)}"
                    }
            } else {
                notes += "IAudioService=missing"
            }
        }

        val (setOk, setErr) = writeSystemSetting("multi_audio_focus_enabled", "1")
        if (setOk) {
            didEnableMultiFocus = true
            anyOk = true
            notes += "sysSetting=1"
        } else {
            notes += "sysSetting=$setErr"
        }

        return anyOk to "MultiFocus(${notes.joinToString(",")})"
    }

    private fun restoreMultiAudioFocus(): String {
        if (!didEnableMultiFocus) return "multiFocus untouched"
        val prev = previousMultiFocusSetting
        val restoreBool = prev == "1" || prev.equals("true", ignoreCase = true)
        val svc = iAudioService
        if (svc != null) {
            val m = svc.javaClass.methods.firstOrNull {
                it.name == "setMultiAudioFocusEnabled" && it.parameterTypes.size == 1
            }
            if (m != null) runCatching { m.invoke(svc, restoreBool) }
        }
        if (prev.isNullOrBlank() || prev == "null") {
            writeSystemSetting("multi_audio_focus_enabled", "0")
        } else {
            writeSystemSetting("multi_audio_focus_enabled", prev)
        }
        didEnableMultiFocus = false
        previousMultiFocusSetting = null
        return "multiFocus restored(${prev ?: "0"})"
    }

    private fun readSystemSetting(key: String): String? {
        if (!key.matches(Regex("[a-z0-9_]+"))) return null
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("settings", "get", "system", key))
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            if (out.isBlank() || out == "null") null else out
        }.getOrNull()
    }

    private fun writeSystemSetting(key: String, value: String): Pair<Boolean, String> {
        if (!key.matches(Regex("[a-z0-9_]+")) || !value.matches(Regex("[A-Za-z0-9._-]+"))) {
            return false to "invalid"
        }
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("settings", "put", "system", key, value))
            val err = proc.errorStream.bufferedReader().readText().trim().take(80)
            val exit = proc.waitFor()
            if (exit == 0) true to "ok" else false to "exit=$exit $err".trim()
        } catch (t: Throwable) {
            false to describeThrowable(t)
        }
    }

    private fun registerExternalFocusPolicy(ctx: Context): Pair<Boolean, String> {
        val svc = iAudioService ?: return false to "iAudioService null"
        return try {
            val cbDescriptor = "android.media.audiopolicy.IAudioPolicyCallback"
            val stubClass = Class.forName("$cbDescriptor\$Stub")
            val afiClass = Class.forName("android.media.AudioFocusInfo")

            val txRequest = runCatching {
                stubClass.getDeclaredField("TRANSACTION_notifyAudioFocusRequest")
                    .apply { isAccessible = true }
                    .getInt(null)
            }.getOrElse {
                return false to "txCode missing: ${describeThrowable(it)}"
            }

            // Cache optional oneway transaction codes so we can observe & consume them cleanly
            val txGrant = runCatching {
                stubClass.getDeclaredField("TRANSACTION_notifyAudioFocusGrant")
                    .apply { isAccessible = true }.getInt(null)
            }.getOrDefault(-1)
            val txLoss = runCatching {
                stubClass.getDeclaredField("TRANSACTION_notifyAudioFocusLoss")
                    .apply { isAccessible = true }.getInt(null)
            }.getOrDefault(-1)
            val txAbandon = runCatching {
                stubClass.getDeclaredField("TRANSACTION_notifyAudioFocusAbandon")
                    .apply { isAccessible = true }.getInt(null)
            }.getOrDefault(-1)
            val ignoredTxCodes = buildSet {
                listOf(
                    "TRANSACTION_notifyMixStateUpdate",
                    "TRANSACTION_notifyVolumeAdjust",
                ).forEach { name ->
                    runCatching {
                        add(stubClass.getDeclaredField(name).apply { isAccessible = true }.getInt(null))
                    }
                }
            }

            @Suppress("UNCHECKED_CAST")
            val afiCreator = afiClass.getField("CREATOR").get(null) as android.os.Parcelable.Creator<Any>
            val getPkgMethod = runCatching { afiClass.getMethod("getPackageName") }.getOrNull()
            val getGainMethod = runCatching { afiClass.getMethod("getGainRequest") }.getOrNull()
            val getAttrsMethod = runCatching { afiClass.getMethod("getAttributes") }.getOrNull()

            // Resolve reply method BEFORE registering so we can never stall focus requests
            val replyMethod = svc.javaClass.methods.firstOrNull { method ->
                (method.name == "setFocusRequestResultFromExtPolicy" || method.name == "setFocusRequestResult") &&
                    method.parameterTypes.size == 3 &&
                    method.parameterTypes[0].isAssignableFrom(afiClass) &&
                    (method.parameterTypes[1] == Int::class.javaPrimitiveType || method.parameterTypes[1] == Int::class.java)
            } ?: return false to "setFocusRequestResultFromExtPolicy missing"

            setFocusResultMethod = replyMethod

            // Build a lightweight mix-less AudioPolicyConfig so it never disturbs our UID AudioMix
            val builderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val builder = builderClass.getConstructor(Context::class.java).newInstance(ctx)
            runCatching {
                builderClass.getMethod("setLooper", Looper::class.java)
                    .invoke(builder, Looper.getMainLooper())
            }
            val basePolicy = builderClass.getMethod("build").invoke(builder)
                ?: return false to "base focus AudioPolicy null"
            val config = extractPolicyConfig(basePolicy)
                ?: return false to "focus AudioPolicyConfig null"

            val stubRef = java.util.concurrent.atomic.AtomicReference<Any?>(null)
            val callbackBinder = object : Binder() {
                init {
                    attachInterface(null, cbDescriptor)
                }

                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == txRequest) {
                        focusInterceptCount.incrementAndGet()
                        try {
                            data.enforceInterface(cbDescriptor)
                            val afi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                data.readTypedObject(afiCreator)
                            } else {
                                if (data.readInt() != 0) afiCreator.createFromParcel(data) else null
                            }
                            val inResult = data.readInt()

                            val pkg = runCatching {
                                if (afi != null && getPkgMethod != null) {
                                    getPkgMethod.invoke(afi) as? String ?: "?"
                                } else {
                                    "null"
                                }
                            }.getOrDefault("?")
                            val gain = runCatching {
                                if (afi != null && getGainMethod != null) {
                                    getGainMethod.invoke(afi) as? Int ?: -1
                                } else {
                                    -1
                                }
                            }.getOrDefault(-1)
                            val usage = runCatching {
                                val attrs = if (afi != null && getAttrsMethod != null) {
                                    getAttrsMethod.invoke(afi) as? AudioAttributes
                                } else {
                                    null
                                }
                                attrs?.usage ?: -1
                            }.getOrDefault(-1)
                            lastFocusPackage.set(pkg)

                            val targetStub = stubRef.get()
                            var outcome = "skip"
                            if (afi != null && targetStub != null) {
                                // Grant immediately without evicting any existing focus holder
                                runCatching {
                                    replyMethod.invoke(
                                        svc,
                                        afi,
                                        AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
                                        targetStub,
                                    )
                                }.onSuccess {
                                    focusGrantCallCount.incrementAndGet()
                                    outcome = "GRANTED"
                                }.onFailure { err ->
                                    val msg = "reply:${describeThrowable(err)}"
                                    lastFocusError.set(msg)
                                    outcome = msg
                                }
                            } else {
                                val msg = "afiNull=${afi == null} stubNull=${targetStub == null}"
                                lastFocusError.set(msg)
                                outcome = msg
                            }
                            recentFocusEvents.addLast("REQ:$pkg(u=$usage,g=$gain,in=$inResult->$outcome)")
                            while (recentFocusEvents.size > 12) {
                                recentFocusEvents.pollFirst()
                            }
                        } catch (t: Throwable) {
                            val msg = "onTransact:${describeThrowable(t)}"
                            lastFocusError.set(msg)
                            recentFocusEvents.addLast(msg)
                            while (recentFocusEvents.size > 12) {
                                recentFocusEvents.pollFirst()
                            }
                        }
                        if ((flags and FLAG_ONEWAY) == 0) {
                            reply?.writeNoException()
                        }
                        return true
                    }

                    if (code == txGrant || code == txLoss || code == txAbandon) {
                        runCatching {
                            data.enforceInterface(cbDescriptor)
                            val afi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                data.readTypedObject(afiCreator)
                            } else {
                                if (data.readInt() != 0) afiCreator.createFromParcel(data) else null
                            }
                            val pkg = runCatching {
                                if (afi != null && getPkgMethod != null) {
                                    getPkgMethod.invoke(afi) as? String ?: "?"
                                } else {
                                    "null"
                                }
                            }.getOrDefault("?")
                            val entry = when (code) {
                                txGrant -> "GRANT:$pkg(r=${runCatching { data.readInt() }.getOrDefault(-1)})"
                                txLoss -> "LOSS:$pkg(n=${runCatching { data.readInt() != 0 }.getOrDefault(false)})"
                                else -> "ABANDON:$pkg"
                            }
                            recentFocusEvents.addLast(entry)
                            while (recentFocusEvents.size > 12) {
                                recentFocusEvents.pollFirst()
                            }
                        }
                        if ((flags and FLAG_ONEWAY) == 0) {
                            reply?.writeNoException()
                        }
                        return true
                    }

                    if (code in ignoredTxCodes) {
                        if ((flags and FLAG_ONEWAY) == 0) {
                            reply?.writeNoException()
                        }
                        return true
                    }

                    return super.onTransact(code, data, reply, flags)
                }
            }

            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val stubProxy = asInterface.invoke(null, callbackBinder)
                ?: return false to "IAudioPolicyCallback.asInterface returned null"
            stubRef.set(stubProxy)

            // Register with hasFocusListener=true, isFocusPolicy=true, isTestFocusPolicy=false, isVolumeController=false
            val candidates = svc.javaClass.methods.filter {
                it.name == "registerAudioPolicy" && it.parameterTypes.size >= 4
            }.sortedByDescending { it.parameterTypes.size }

            if (candidates.isEmpty()) {
                return false to "IAudioService.registerAudioPolicy missing"
            }

            val attempts = mutableListOf<String>()
            for (method in candidates) {
                try {
                    val args = arrayOfNulls<Any?>(method.parameterTypes.size)
                    args[0] = config
                    args[1] = stubProxy
                    var boolIdx = 0
                    for (i in 2 until args.size) {
                        val pType = method.parameterTypes[i]
                        args[i] = when {
                            pType == Boolean::class.javaPrimitiveType || pType == Boolean::class.java -> {
                                val value = boolIdx == 0 || boolIdx == 1 // hasFocusListener, isFocusPolicy
                                boolIdx++
                                value
                            }
                            pType == Int::class.javaPrimitiveType || pType == Int::class.java -> 0
                            pType == String::class.java -> ctx.packageName
                            pType.name == "android.content.AttributionSource" -> {
                                runCatching { ctx.attributionSource }.getOrNull()
                            }
                            else -> null
                        }
                    }

                    val regId = method.invoke(svc, *args) as? String
                    if (!regId.isNullOrBlank()) {
                        focusPolicyCallbackBinder = callbackBinder
                        focusPolicyCallbackStub = stubProxy
                        focusPolicyRegId = regId
                        return true to "ExternalFocusPolicy=OK(id=${regId.take(18)}, p${args.size})"
                    }
                    val sig = method.parameterTypes.joinToString(",") { it.simpleName }
                    attempts += "p${args.size}($sig)=null"
                } catch (t: Throwable) {
                    val sig = method.parameterTypes.joinToString(",") { it.simpleName }
                    attempts += "p${method.parameterTypes.size}($sig):${describeThrowable(t)}"
                }
            }
            false to attempts.joinToString("; ")
        } catch (t: Throwable) {
            false to describeThrowable(t)
        }
    }

    /**
     * SplitAudio-inspired **Speaker-Mix** strategy for HyperOS / Xiaomi / POCO / Redmi:
     *
     * Instead of calling `FORCE_SPEAKER` or pinning media product strategies to the phone speaker
     * (which collides with Bluetooth A2DP on HyperOS MediaTek HALs and drags BOTH apps onto the
     * phone speaker), this keeps **Bluetooth A2DP as Android's untouched native default** and
     * registers a single `ROUTE_FLAG_RENDER` `AudioMix` targeting `TYPE_BUILTIN_SPEAKER` for
     * every app EXCEPT the selected music UIDs.
     */
    private fun applySpeakerMixRouting(
        ctx: Context,
        am: AudioManager,
        selectedMusicUids: IntArray,
        phoneAddress: String,
        forceAlerts: Boolean,
        preferPhoneMic: Boolean,
        allowSimultaneousPlayback: Boolean,
        otherAppUids: IntArray,
        selfAppUid: Int,
        diagnostics: MutableList<String>,
    ): ServiceApplyResult {
        // Explicitly clear any lingering FORCE_SPEAKER or speaker strategy pins so Bluetooth stays default!
        clearSpeakerStrategies(am)
        val (_, clearForceDiag) = setForceUseForMedia(forceSpeaker = false)
        diagnostics += "Speaker-Mix mode: Bluetooth stays default ($clearForceDiag)"

        val speakerDevice = findOutputDevice(am, -1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, phoneAddress)
            ?: return ServiceApplyResult(
                success = false,
                appliedUids = emptySet(),
                mechanism = "Speaker-Mix (HyperOS)",
                detail = "Built-in phone speaker AudioDeviceInfo not found. ${diagnostics.joinToString(" • ")}",
            )

        val (mixOk, ruleKind, mixDiag) = ensureSpeakerMixRegistered(
            ctx = ctx,
            am = am,
            speakerDevice = speakerDevice,
            excludedMusicUids = selectedMusicUids,
            otherAppUids = otherAppUids,
            selfAppUid = selfAppUid,
            forceAlerts = forceAlerts,
        )
        diagnostics += mixDiag

        if (!mixOk) {
            activeUsingSpeakerMix = false
            activeSpeakerMixRuleKind = "failed"
            return ServiceApplyResult(
                success = false,
                appliedUids = emptySet(),
                mechanism = "Speaker-Mix (HyperOS)",
                detail = "Speaker-Mix failed: ${diagnostics.joinToString(" • ")}",
            )
        }

        activeUsingSpeakerMix = true
        activeMixHasUidRule = true
        activeSpeakerMixRuleKind = ruleKind
        val applied = selectedMusicUids.toSet()
        activeUids += applied

        // Simultaneous playback focus isolation (prevents phone-speaker apps like TikTok
        // from pausing or ducking Bluetooth music via exclusive AUDIOFOCUS_GAIN).
        simultaneousPlaybackEnabled = allowSimultaneousPlayback
        if (allowSimultaneousPlayback && applied.isNotEmpty()) {
            val (focusOk, focusDiag) = applySimultaneousFocusOverride(ctx, applied.toIntArray())
            diagnostics += focusDiag
            if (!focusOk) {
                diagnostics += "WARNING: apps may still pause each other on focus change"
            }
        } else if (!allowSimultaneousPlayback) {
            diagnostics += "Simultaneous focus: disabled"
        }

        if (preferPhoneMic) {
            val (micOk, micDiag) = applyPhoneMicrophonePreference(am)
            diagnostics += if (micOk) "Beta mic lock active" else "Beta mic: $micDiag"
        }

        val mechanism = "Speaker-Mix ($ruleKind)"
        return ServiceApplyResult(
            success = true,
            appliedUids = applied,
            mechanism = mechanism,
            detail = "Kept ${applied.size} music UID(s) on default Bluetooth via $mechanism. ${diagnostics.joinToString(" • ")}",
        )
    }

    private fun ensureSpeakerMixRegistered(
        ctx: Context,
        am: AudioManager,
        speakerDevice: AudioDeviceInfo,
        excludedMusicUids: IntArray,
        otherAppUids: IntArray,
        selfAppUid: Int,
        forceAlerts: Boolean,
    ): Triple<Boolean, String, String> {
        val attempts = mutableListOf<String>()
        val formatConfigs = listOf(48000 to "48k", 44100 to "44.1k", 0 to "auto")

        // Attempt A: USAGE rules + excludeMixRule(RULE_MATCH_UID) for selected music apps (cleanest, no UID limit!)
        for ((sampleRate, label) in formatConfigs) {
            val (rule, ruleErr) = buildSpeakerUsageExcludeRule(excludedMusicUids, selfAppUid, forceAlerts)
            if (rule == null) {
                attempts += "excludeRule=$ruleErr"
                break
            }
            val (ok, err) = buildAndRegisterPolicyWithRule(
                ctx = ctx,
                am = am,
                targetDevice = speakerDevice,
                mixingRule = rule,
                sampleRate = sampleRate,
            )
            if (ok) {
                return Triple(
                    true,
                    "USAGE_EXCLUDE_UID",
                    "Speaker AudioMix registered (exclude ${excludedMusicUids.size} music UID(s), $label → Speaker)",
                )
            }
            attempts += "exclude[$label]=$err"
        }

        // Attempt B: SplitAudio-style explicit RULE_MATCH_UID for all installed non-selected app UIDs
        val candidateUids = collectNonSelectedAppUids(
            ctx = ctx,
            excludedMusicUids = excludedMusicUids,
            otherAppUids = otherAppUids,
            selfAppUid = selfAppUid,
        )
        if (candidateUids.isEmpty()) {
            return Triple(false, "none", "No non-selected app UIDs found (${attempts.joinToString(" | ")})")
        }

        // Try safe caps in case the ROM limits AudioMixingRule criteria count (e.g., 100 in older AOSP)
        val caps = listOf(candidateUids.size.coerceAtMost(240), 120, 80).distinct().filter { it > 0 }
        for (cap in caps) {
            val subset = candidateUids.take(cap).toIntArray()
            val (rule, ruleErr) = buildUidOnlyMixingRule(subset)
            if (rule == null) {
                attempts += "matchRule=$ruleErr"
                break
            }
            for ((sampleRate, label) in formatConfigs) {
                val (ok, err) = buildAndRegisterPolicyWithRule(
                    ctx = ctx,
                    am = am,
                    targetDevice = speakerDevice,
                    mixingRule = rule,
                    sampleRate = sampleRate,
                )
                if (ok) {
                    return Triple(
                        true,
                        "RULE_MATCH_UID",
                        "Speaker AudioMix registered (${subset.size} other UID(s), $label → Speaker; excluded ${excludedMusicUids.size} music UID(s))",
                    )
                }
                attempts += "match[$cap,$label]=$err"
            }
        }

        return Triple(false, "none", attempts.take(6).joinToString(" | "))
    }

    private fun buildSpeakerUsageExcludeRule(
        excludedMusicUids: IntArray,
        selfAppUid: Int,
        forceAlerts: Boolean,
    ): Pair<Any?, String> {
        return try {
            val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()

            val mixRolePlayers = runCatching {
                Class.forName("android.media.audiopolicy.AudioMix")
                    .getField("MIX_ROLE_PLAYERS")
                    .getInt(null)
            }.getOrDefault(0)
            runCatching {
                ruleBuilderClass.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                    .invoke(ruleBuilder, mixRolePlayers)
            }

            val ruleMatchUsage = runCatching {
                ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            }.getOrDefault(0x1)
            val ruleMatchUid = runCatching {
                ruleClass.getField("RULE_MATCH_UID").getInt(null)
            }.getOrDefault(0x4)

            val addRuleMethod = ruleBuilderClass.getMethod(
                "addRule",
                AudioAttributes::class.java,
                Int::class.javaPrimitiveType,
            )
            val usages = buildList {
                add(AudioAttributes.USAGE_MEDIA)
                add(AudioAttributes.USAGE_GAME)
                add(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                if (forceAlerts) {
                    add(AudioAttributes.USAGE_NOTIFICATION)
                    add(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    add(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    add(AudioAttributes.USAGE_ALARM)
                }
            }
            for (usage in usages) {
                val attrs = AudioAttributes.Builder().setUsage(usage).build()
                addRuleMethod.invoke(ruleBuilder, attrs, ruleMatchUsage)
            }

            val excludeMixRuleMethod = ruleBuilderClass.methods.firstOrNull {
                it.name == "excludeMixRule" && it.parameterTypes.size == 2
            } ?: return null to "excludeMixRule missing"

            val excluded = buildSet {
                excludedMusicUids.forEach { if (it > 0) add(it) }
                if (selfAppUid > 0) add(selfAppUid)
            }
            for (uid in excluded) {
                excludeMixRuleMethod.invoke(ruleBuilder, ruleMatchUid, uid)
            }

            val built = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)
            built to "ok"
        } catch (t: Throwable) {
            null to describeThrowable(t)
        }
    }

    private fun collectNonSelectedAppUids(
        ctx: Context,
        excludedMusicUids: IntArray,
        otherAppUids: IntArray,
        selfAppUid: Int,
    ): List<Int> {
        val excluded = excludedMusicUids.toMutableSet()
        if (selfAppUid > 0) excluded += selfAppUid

        val prioritized = LinkedHashSet<Int>()
        // Prioritize user-visible / launcher apps passed from AppRepository first
        otherAppUids.forEach { uid ->
            if (uid >= 10000 && uid !in excluded) {
                prioritized += uid
            }
        }
        // Supplement with all installed apps visible to UID 2000 shell
        runCatching {
            val apps = ctx.packageManager.getInstalledApplications(0)
            for (ai in apps) {
                val pkg = ai.packageName.orEmpty()
                if (pkg == "com.android.bluetooth" ||
                    pkg == "com.android.systemui" ||
                    pkg == "com.android.phone" ||
                    pkg == "com.android.server.telecom"
                ) {
                    continue
                }
                if (ai.uid >= 10000 && ai.uid !in excluded) {
                    prioritized += ai.uid
                }
            }
        }
        return prioritized.toList()
    }

    private fun buildAndRegisterPolicyWithRule(
        ctx: Context,
        am: AudioManager,
        targetDevice: AudioDeviceInfo,
        mixingRule: Any,
        sampleRate: Int,
    ): Pair<Boolean, String> {
        return try {
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val builderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val builder = builderClass.getConstructor(Context::class.java).newInstance(ctx)

            runCatching {
                builderClass.getMethod("setLooper", Looper::class.java)
                    .invoke(builder, Looper.getMainLooper())
            }

            val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val mixBuilder = mixBuilderClass.getConstructor(mixRuleClass).newInstance(mixingRule)

            if (sampleRate > 0) {
                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
                mixBuilderClass.getMethod("setFormat", AudioFormat::class.java)
                    .invoke(mixBuilder, format)
            }

            val routeFlagRender = runCatching {
                Class.forName("android.media.audiopolicy.AudioMix")
                    .getField("ROUTE_FLAG_RENDER")
                    .getInt(null)
            }.getOrDefault(0x1)

            mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
                .invoke(mixBuilder, routeFlagRender)
            mixBuilderClass.getMethod("setDevice", AudioDeviceInfo::class.java)
                .invoke(mixBuilder, targetDevice)

            val audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder)
            val audioMixClass = Class.forName("android.media.audiopolicy.AudioMix")
            builderClass.getMethod("addMix", audioMixClass).invoke(builder, audioMix)

            val policy = builderClass.getMethod("build").invoke(builder)
                ?: return false to "Builder.build() returned null"

            val regMethod = am.javaClass.getMethod("registerAudioPolicy", policyClass)
            val resultCode = regMethod.invoke(am, policy) as? Int ?: -1
            if (resultCode == 0) {
                activeAudioPolicy = policy
                activePolicyCallback = extractPolicyCallback(policy)
                return true to "ok"
            }

            val cfg = extractPolicyConfig(policy)
            val cb = extractPolicyCallback(policy)
            if (cfg != null && cb != null && iAudioService != null) {
                val (directOk, directInfo) = invokeDirectRegisterWithAttribution(cfg, cb, ctx)
                if (directOk) {
                    runCatching {
                        policy.javaClass.getDeclaredField("mRegistrationId").apply { isAccessible = true }
                            .set(policy, directInfo)
                        policy.javaClass.getDeclaredField("mStatus").apply { isAccessible = true }
                            .setInt(policy, 2)
                    }
                    activeAudioPolicy = policy
                    activePolicyCallback = cb
                    return true to "ok(direct:$directInfo)"
                }
                return false to "amStatus=$resultCode, direct=$directInfo"
            }
            false to "amStatus=$resultCode"
        } catch (t: Throwable) {
            false to describeThrowable(t)
        }
    }

    private fun handleSetDeviceVolume(
        deviceType: Int,
        deviceAddress: String,
        percent: Int,
    ): Triple<Boolean, Int, String> {
        val initErr = ensureInitialized()
        if (initErr != null) return Triple(false, -1, initErr)
        val am = audioManager!!
        val ctx = shellContext!!
        val clamped = percent.coerceIn(0, 100)
        val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val targetIdx = Math.round((clamped / 100f) * maxIdx).coerceIn(0, maxIdx)
        val internalDevice = convertDeviceTypeToInternal(deviceType)
        val resolvedAddr = if (deviceType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
            deviceAddress
        } else {
            findOutputDevice(am, -1, deviceType, deviceAddress)?.address ?: deviceAddress
        }

        val notes = mutableListOf<String>()
        var anyOk = false

        // Layer A: IAudioService.setDeviceVolume / AudioManager.setDeviceVolume (syncs AudioService + BT AVRCP)
        try {
            val volInfoBuilderClass = Class.forName("android.media.VolumeInfo\$Builder")
            val volInfoBuilder = volInfoBuilderClass.getConstructor(Int::class.javaPrimitiveType)
                .newInstance(AudioManager.STREAM_MUSIC)
            volInfoBuilderClass.getMethod("setVolumeIndex", Int::class.javaPrimitiveType)
                .invoke(volInfoBuilder, targetIdx)
            val volInfo = volInfoBuilderClass.getMethod("build").invoke(volInfoBuilder)

            val attrClass = Class.forName("android.media.AudioDeviceAttributes")
            val devAttr = attrClass.getConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).newInstance(2 /* ROLE_OUTPUT */, deviceType, resolvedAddr)

            val amMethod = am.javaClass.methods.firstOrNull {
                it.name == "setDeviceVolume" && it.parameterTypes.size == 2
            }
            if (amMethod != null) {
                amMethod.invoke(am, volInfo, devAttr)
                anyOk = true
                notes += "AudioManager.setDeviceVolume"
            } else {
                val svc = iAudioService
                val svcMethod = svc?.javaClass?.methods?.firstOrNull {
                    it.name == "setDeviceVolume" && it.parameterTypes.size == 3
                }
                if (svc != null && svcMethod != null) {
                    svcMethod.invoke(svc, volInfo, devAttr, ctx.packageName)
                    anyOk = true
                    notes += "IAudioService.setDeviceVolume"
                }
            }
        } catch (t: Throwable) {
            notes += "devVol:${describeThrowable(t)}"
        }

        // Layer B: AudioSystem.setStreamVolumeIndex(STREAM_MUSIC, index, internalDevice)
        if (!anyOk) {
            try {
                val audioSystemClass = Class.forName("android.media.AudioSystem")
                val setIdx = audioSystemClass.getMethod(
                    "setStreamVolumeIndex",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                val status = setIdx.invoke(null, AudioManager.STREAM_MUSIC, targetIdx, internalDevice) as? Int ?: -1
                if (status == 0) {
                    anyOk = true
                    notes += "AudioSystem.setStreamVolumeIndex"
                } else {
                    notes += "AudioSystem=$status"
                }
            } catch (t: Throwable) {
                notes += "AudioSystem:${describeThrowable(t)}"
            }
        }

        // Layer C: Fallback to AudioManager.setStreamVolume when target matches current active output
        if (!anyOk) {
            runCatching {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
                anyOk = true
                notes += "STREAM_MUSIC fallback"
            }.onFailure {
                notes += "stream:${describeThrowable(it)}"
            }
        }

        val readBackIdx = readDeviceVolumeIndex(am, deviceType, resolvedAddr, internalDevice, maxIdx)
        val actualPercent = if (readBackIdx >= 0) {
            Math.round((readBackIdx.toFloat() / maxIdx.toFloat()) * 100f).coerceIn(0, 100)
        } else {
            clamped
        }
        val summary = "${notes.joinToString("+")} (idx=$targetIdx/$maxIdx, readBack=$readBackIdx)"
        lastVolumeMethodNote = summary
        return Triple(anyOk, actualPercent, summary)
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun handleGetDeviceVolumes(
        externalType: Int,
        externalAddress: String,
        phoneAddress: String,
    ): Quadruple<Boolean, Int, Int, String> {
        val initErr = ensureInitialized()
        if (initErr != null) return Quadruple(false, -1, -1, initErr)
        val am = audioManager!!
        val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        val extResolvedAddr = findOutputDevice(am, -1, externalType, externalAddress)?.address ?: externalAddress
        val extInternal = convertDeviceTypeToInternal(externalType)
        val spkInternal = convertDeviceTypeToInternal(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

        val extIdx = readDeviceVolumeIndex(am, externalType, extResolvedAddr, extInternal, maxIdx)
        val spkIdx = readDeviceVolumeIndex(am, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, phoneAddress, spkInternal, maxIdx)

        val extPct = if (extIdx >= 0) Math.round((extIdx.toFloat() / maxIdx) * 100f).coerceIn(0, 100) else -1
        val spkPct = if (spkIdx >= 0) Math.round((spkIdx.toFloat() / maxIdx) * 100f).coerceIn(0, 100) else -1
        return Quadruple(extPct >= 0 || spkPct >= 0, extPct, spkPct, "ext=$extIdx/$maxIdx spk=$spkIdx/$maxIdx")
    }

    private fun readDeviceVolumeIndex(
        am: AudioManager,
        deviceType: Int,
        deviceAddress: String,
        internalDevice: Int,
        maxIdx: Int,
    ): Int {
        // 1. Try AudioManager / IAudioService getDeviceVolume(VolumeInfo, AudioDeviceAttributes)
        runCatching {
            val attrClass = Class.forName("android.media.AudioDeviceAttributes")
            val devAttr = attrClass.getConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).newInstance(2 /* ROLE_OUTPUT */, deviceType, deviceAddress)

            val volInfoBuilderClass = Class.forName("android.media.VolumeInfo\$Builder")
            val volInfoBuilder = volInfoBuilderClass.getConstructor(Int::class.javaPrimitiveType)
                .newInstance(AudioManager.STREAM_MUSIC)
            val volInfo = volInfoBuilderClass.getMethod("build").invoke(volInfoBuilder)

            val getDevVol = am.javaClass.methods.firstOrNull {
                it.name == "getDeviceVolume" && it.parameterTypes.size == 2
            }
            val result = if (getDevVol != null) {
                getDevVol.invoke(am, volInfo, devAttr)
            } else {
                val svc = iAudioService
                val svcGet = svc?.javaClass?.methods?.firstOrNull {
                    it.name == "getDeviceVolume" && it.parameterTypes.size == 3
                }
                if (svc != null && svcGet != null) {
                    svcGet.invoke(svc, volInfo, devAttr, shellContext?.packageName ?: "com.android.shell")
                } else {
                    null
                }
            }
            if (result != null) {
                val idx = result.javaClass.getMethod("getVolumeIndex").invoke(result) as? Int
                if (idx != null && idx >= 0) return idx.coerceIn(0, maxIdx)
            }
        }

        // 2. Try AudioSystem.getStreamVolumeIndex(STREAM_MUSIC, internalDevice)
        runCatching {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val m = audioSystemClass.getMethod(
                "getStreamVolumeIndex",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            val idx = m.invoke(null, AudioManager.STREAM_MUSIC, internalDevice) as? Int
            if (idx != null && idx >= 0) return idx.coerceIn(0, maxIdx)
        }

        return -1
    }

    private fun handleCheckHealth(expectSpeakerMix: Boolean): Pair<Boolean, String> {
        val err = ensureInitialized()
        if (err != null) return false to "initErr=$err"
        if (activeAudioPolicy == null) return false to "AudioPolicy not registered"
        if (activeUsingSpeakerMix != expectSpeakerMix) {
            return false to "Engine mismatch (activeSpeakerMix=$activeUsingSpeakerMix expected=$expectSpeakerMix)"
        }
        val liveForceMedia = runCatching {
            Class.forName("android.media.AudioSystem")
                .getMethod("getForceUse", Int::class.javaPrimitiveType)
                .invoke(null, 1) as? Int
        }.getOrNull()

        return if (expectSpeakerMix) {
            if (liveForceMedia == 1) {
                setForceUseForMedia(forceSpeaker = false)
                true to "Cleared lingering FORCE_SPEAKER in Speaker-Mix mode"
            } else {
                true to "Speaker-Mix healthy"
            }
        } else {
            if (liveForceMedia != null && liveForceMedia != 1) {
                setForceUseForMedia(forceSpeaker = true)
                true to "Re-applied FORCE_SPEAKER (was reset to $liveForceMedia)"
            } else {
                true to "Bluetooth-Mix healthy"
            }
        }
    }

    private fun handleSendMediaPlay(targetPackages: Array<String>): Boolean {
        val err = ensureInitialized()
        if (err != null) return false

        // 1. Try shell media_session dispatch play (cleanest on Android 12–17)
        val okShell = runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("cmd", "media_session", "dispatch", "play"))
            proc.waitFor() == 0
        }.getOrDefault(false)
        if (okShell) return true

        // 2. Fallback: AudioManager.dispatchMediaKeyEvent(KEYCODE_MEDIA_PLAY)
        val am = audioManager ?: return false
        return runCatching {
            val down = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
            val up = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
            am.dispatchMediaKeyEvent(down)
            am.dispatchMediaKeyEvent(up)
            targetPackages.isNotEmpty() || true
        }.getOrDefault(false)
    }

    private fun handleGetDiagnostics(): String {
        val err = ensureInitialized()
        if (err != null) return "UserService init err: $err"

        val lines = mutableListOf<String>()
        val liveMulti = runCatching {
            iAudioService?.javaClass?.methods?.firstOrNull {
                it.name == "isMultiAudioFocusEnabled" && it.parameterTypes.isEmpty()
            }?.invoke(iAudioService) as? Boolean
        }.getOrNull()
        val liveForceMedia = runCatching {
            Class.forName("android.media.AudioSystem")
                .getMethod("getForceUse", Int::class.javaPrimitiveType)
                .invoke(null, 1) as? Int
        }.getOrNull()
        lines += "EngineMode: ${if (activeUsingSpeakerMix) "SPEAKER_MIX($activeSpeakerMixRuleKind)" else "BLUETOOTH_MIX"} | ActiveUids: $activeUids"
        lines += "LastVolumeOp: $lastVolumeMethodNote"
        lines += "FocusIsolation: ${if (usingFocusIsolation) "ACTIVE" else "INACTIVE"} (envCreated=$focusEnvCreated, uids=$isolatedFocusUids, diag=$lastFocusIsolationDiag)"
        lines += "ForceUseMedia(live): $liveForceMedia"
        lines += "FocusPolicy: ${if (focusPolicyCallbackStub != null) "REGISTERED" else "INACTIVE"} ($lastFocusPolicyDiag)"
        if (focusPolicyCallbackStub != null || focusInterceptCount.get() > 0) {
            lines += "FocusCounters: intercepts=${focusInterceptCount.get()} grants=${focusGrantCallCount.get()} lastPkg=${lastFocusPackage.get().ifBlank { "none" }} lastErr=${lastFocusError.get().ifBlank { "none" }}"
        }
        if (recentFocusEvents.isNotEmpty()) {
            lines += "FocusEvents: ${recentFocusEvents.joinToString(" | ")}"
        }
        lines += "MultiFocus: $lastMultiFocusDiag (live=$liveMulti, setting=${readSystemSetting("multi_audio_focus_enabled") ?: "null"})"
        lines += "AppOpsFallback: ${if (appOpsModifiedPackages.isEmpty()) "none" else appOpsModifiedPackages.joinToString(",")}"

        // Query live system_server AudioService focus & playback state (UID 2000 shell)
        val dumpSnippet = runCatching {
            val pb = ProcessBuilder("dumpsys", "audio").redirectErrorStream(true)
            val proc = pb.start()
            val allLines = mutableListOf<String>()
            proc.inputStream.bufferedReader().useLines { seq ->
                seq.forEach { raw -> allLines += raw.trim() }
            }
            proc.waitFor()

            val out = mutableListOf<String>()
            var i = 0
            while (i < allLines.size) {
                val line = allLines[i]
                val lower = line.lowercase()
                when {
                    lower.startsWith("audio focus stack entries") -> {
                        out += line.take(120)
                        var j = i + 1
                        while (j < allLines.size && j <= i + 6 && allLines[j].startsWith("source:")) {
                            out += "  ${allLines[j].take(140)}"
                            j++
                        }
                    }
                    lower.startsWith("external focus policy:") -> {
                        out += line.take(140)
                        var j = i + 1
                        while (j < allLines.size && j <= i + 4 && allLines[j].isNotEmpty() &&
                            !allLines[j].lowercase().startsWith("notify on duck") &&
                            !allLines[j].lowercase().startsWith("focus commands")
                        ) {
                            out += "  ${allLines[j].take(140)}"
                            j++
                        }
                    }
                    lower.contains("focus commands as seen by mediafocuscontrol") -> {
                        out += line.take(120)
                        val cmds = mutableListOf<String>()
                        var j = i + 1
                        while (j < allLines.size && allLines[j].isNotEmpty() &&
                            !allLines[j].lowercase().startsWith("multi audio focus") &&
                            !allLines[j].lowercase().startsWith("audio event log") &&
                            !allLines[j].lowercase().startsWith("mediafocuscontrol") &&
                            !allLines[j].lowercase().startsWith("notify on") &&
                            cmds.size < 300
                        ) {
                            cmds += "  ${allLines[j].take(160)}"
                            j++
                        }
                        if (cmds.size > 6) {
                            out += "  ... (${cmds.size - 6} older lines omitted)"
                        }
                        out.addAll(cmds.takeLast(6))
                    }
                    lower.contains("audio event log: playback activity") -> {
                        out += line.take(120)
                        val evts = mutableListOf<String>()
                        var j = i + 1
                        while (j < allLines.size && allLines[j].isNotEmpty() &&
                            !allLines[j].lowercase().startsWith("audio event log:") &&
                            !allLines[j].lowercase().startsWith("ducked players") &&
                            evts.size < 300
                        ) {
                            val el = allLines[j].lowercase()
                            if (el.contains("fade") || el.contains("pause") || el.contains("mute") ||
                                el.contains("duck") || el.contains("10443") || el.contains("10417") ||
                                el.contains("state:started") || el.contains("state:paused")
                            ) {
                                evts += "  ${allLines[j].take(160)}"
                            }
                            j++
                        }
                        out.addAll(evts.takeLast(6))
                    }
                    lower.startsWith("players:") -> {
                        out += "players:"
                        var j = i + 1
                        var added = 0
                        while (j < allLines.size && added < 10 && allLines[j].isNotEmpty() &&
                            !allLines[j].lowercase().startsWith("ducked players") &&
                            !allLines[j].lowercase().startsWith("muted players")
                        ) {
                            if (allLines[j].contains("piid:") || allLines[j].contains("state:") || allLines[j].contains("com.")) {
                                out += "  ${allLines[j].take(160)}"
                                added++
                            }
                            j++
                        }
                    }
                    lower.contains("multi audio focus") ||
                        lower.contains("has focus policy") ||
                        lower.contains("ducked players") ||
                        lower.contains("muted players") ||
                        lower.contains("muted for fade") -> {
                        out += line.take(140)
                    }
                }
                i++
            }
            out.take(40)
        }.getOrDefault(emptyList())

        // Map numeric deviceIds (e.g. 3, 2508) to actual AudioDeviceInfo types & names
        val am = audioManager
        if (am != null) {
            val devList = runCatching {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString(" | ") { d ->
                    "id=${d.id}:t=${d.type}:${d.productName}(${d.address})"
                }
            }.getOrDefault("err")
            lines += "Devices: $devList"
        }

        if (dumpSnippet.isNotEmpty()) {
            lines += "dumpsys audio:"
            lines += dumpSnippet
        } else {
            lines += "dumpsys audio: (no focus lines returned)"
        }

        // Inspect ALL AudioFlinger output threads & live tracks (skipping AT:: history spam)
        val flingerLines = runCatching {
            val proc = ProcessBuilder("dumpsys", "media.audio_flinger").redirectErrorStream(true).start()
            val all = proc.inputStream.bufferedReader().readLines()
            proc.waitFor()
            val out = mutableListOf<String>()
            var currentThreadHeader = ""
            var headerEmitted = false
            var trksInThread = 0
            var patchCount = 0
            var lastPatch = ""
            fun flushPatchCount() {
                if (patchCount > 0) {
                    out += "  PATCHES: count=$patchCount last=${lastPatch.take(120)}"
                    patchCount = 0
                    lastPatch = ""
                }
            }
            for (raw in all) {
                val t = raw.trim()
                val tl = t.lowercase()
                when {
                    t.startsWith("Output thread ") -> {
                        flushPatchCount()
                        currentThreadHeader = t.take(120)
                        headerEmitted = false
                        trksInThread = 0
                    }
                    currentThreadHeader.isNotEmpty() && t.contains("CFG_EVENT_CREATE_AUDIO_PATCH") -> {
                        if (!headerEmitted) {
                            out += currentThreadHeader
                            headerEmitted = true
                        }
                        patchCount++
                        lastPatch = t
                    }
                    currentThreadHeader.isNotEmpty() && (
                        tl.startsWith("standby:") ||
                            tl.startsWith("sample rate:") ||
                            tl.startsWith("hal format:") ||
                            tl.startsWith("thread type:") ||
                            tl.startsWith("muted:") ||
                            tl.startsWith("output device") ||
                            tl.startsWith("mdevice")
                        ) -> {
                        if (!headerEmitted) {
                            out += currentThreadHeader
                            headerEmitted = true
                        }
                        out += "  ${t.take(150)}"
                    }
                    currentThreadHeader.isNotEmpty() &&
                        trksInThread < 8 &&
                        !t.contains("AT::add") &&
                        !t.contains("AT::remove") &&
                        !t.contains("removeTrack_l") &&
                        (t.contains("10443") || t.contains("10417") || t.contains("tag=AudioMix") || t.startsWith("Id ")) -> {
                        if (!headerEmitted) {
                            out += currentThreadHeader
                            headerEmitted = true
                        }
                        out += "  TRK: ${t.take(150)}"
                        trksInThread++
                    }
                }
            }
            flushPatchCount()
            out.take(45)
        }.getOrDefault(emptyList())
        if (flingerLines.isNotEmpty()) {
            lines += "dumpsys media.audio_flinger:"
            lines += flingerLines
        }

        // Inspect AudioPolicy force-use, dynamic mixes, output descriptors, preferred devices, and A2DP state
        val policyLines = runCatching {
            val proc = ProcessBuilder("dumpsys", "media.audio_policy").redirectErrorStream(true).start()
            val all = proc.inputStream.bufferedReader().readLines()
            proc.waitFor()
            val out = mutableListOf<String>()
            var inMixOrOutput = false
            for (raw in all) {
                val t = raw.trim()
                val tl = t.lowercase()
                if (tl.startsWith("- output ") || tl.startsWith("mix ") || tl.startsWith("audio mixes:") ||
                    tl.startsWith("preferred device") || tl.startsWith("dynamic policy")
                ) {
                    inMixOrOutput = true
                    out += "  ${t.take(150)}"
                    continue
                }
                if (tl.startsWith("force use") ||
                    tl.contains("a2dp suspend") ||
                    tl.contains("a2dpsuspended") ||
                    tl.contains("rule_match") ||
                    tl.contains("criterion") ||
                    tl.contains("10443") && !tl.startsWith("audiopaydump") && !tl.startsWith("audioplaydump") ||
                    tl.contains("10417") && !tl.startsWith("audiopaydump") && !tl.startsWith("audioplaydump") ||
                    tl.contains("preferred device") ||
                    tl.contains("selected devices") ||
                    tl.contains("routed devices") ||
                    tl.contains("output devices") ||
                    tl.contains("supported devices") && tl.contains("a2dp") ||
                    (inMixOrOutput && (tl.startsWith("device:") || tl.startsWith("devices:") || tl.startsWith("type:") ||
                        tl.startsWith("address:") || tl.startsWith("sampling rate:") || tl.startsWith("name:") ||
                        tl.startsWith("id:") || tl.startsWith("flags:")))
                ) {
                    out += "  ${t.take(150)}"
                } else if (t.isEmpty()) {
                    inMixOrOutput = false
                }
            }
            out.take(45)
        }.getOrDefault(emptyList())
        if (policyLines.isNotEmpty()) {
            lines += "dumpsys media.audio_policy:"
            lines += policyLines
        }

        return lines.joinToString("\n")
    }

    private fun applyAppOpsFocusFallback(
        ctx: Context,
        uids: IntArray,
    ): Pair<Boolean, String> {
        val packages = uids.flatMap { uid ->
            runCatching { ctx.packageManager.getPackagesForUid(uid)?.toList().orEmpty() }.getOrDefault(emptyList())
        }.distinct()

        if (packages.isEmpty()) {
            return false to "no packages resolved for UID(s)"
        }

        var succeeded = 0
        var lastErr = ""
        for (pkg in packages) {
            val (ok, err) = setTakeAudioFocusOp(pkg, "ignore")
            if (ok) {
                appOpsModifiedPackages += pkg
                succeeded++
            } else {
                lastErr = "$pkg: $err"
            }
        }

        return if (succeeded > 0) {
            true to "AppOps TAKE_AUDIO_FOCUS=ignore (${appOpsModifiedPackages.joinToString(",")})"
        } else {
            false to lastErr.ifBlank { "appops rejected" }
        }
    }

    private fun updateAppOpsForUid(ctx: Context, uid: Int, ignore: Boolean) {
        val packages = runCatching {
            ctx.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        for (pkg in packages) {
            val mode = if (ignore) "ignore" else "default"
            val (ok, _) = setTakeAudioFocusOp(pkg, mode)
            if (ok) {
                if (ignore) appOpsModifiedPackages += pkg else appOpsModifiedPackages -= pkg
            }
        }
    }

    private fun setTakeAudioFocusOp(packageName: String, mode: String): Pair<Boolean, String> {
        // Validate strict package/mode tokens to keep shell tool invocation completely safe
        if (!packageName.matches(Regex("[A-Za-z0-9._]+"))) {
            return false to "invalid package"
        }
        val safeMode = if (mode == "ignore") "ignore" else "default"
        val commands = listOf(
            arrayOf("appops", "set", packageName, "TAKE_AUDIO_FOCUS", safeMode),
            arrayOf("cmd", "appops", "set", packageName, "TAKE_AUDIO_FOCUS", safeMode),
        )
        var lastErr = ""
        for (cmd in commands) {
            try {
                val proc = Runtime.getRuntime().exec(cmd)
                val errText = proc.errorStream.bufferedReader().readText().trim().take(120)
                val exit = proc.waitFor()
                if (exit == 0) return true to "ok"
                lastErr = "exit=$exit $errText".trim()
            } catch (t: Throwable) {
                lastErr = describeThrowable(t)
            }
        }
        return false to lastErr
    }

    private fun clearAudioFocusOverride(): String {
        val notes = mutableListOf<String>()

        // 0. Exit any isolated UIDs (keeps persistent FocusEnvironment alive to prevent HandlerThread leaks)
        notes += exitAllIsolatedUids()

        // 1. Restore Multi-Audio Focus if we modified it
        notes += restoreMultiAudioFocus()

        // 2. Unregister External Audio Focus Policy (if Layer 2 fallback was used)
        val stub = focusPolicyCallbackStub
        val svc = iAudioService
        if (stub != null && svc != null) {
            val unregMethod = svc.javaClass.methods.firstOrNull {
                (it.name == "unregisterAudioPolicyAsync" || it.name == "unregisterAudioPolicy") &&
                    it.parameterTypes.size == 1
            }
            if (unregMethod != null) {
                runCatching { unregMethod.invoke(svc, stub) }
                    .onSuccess { notes += "focusPolicy unregistered" }
                    .onFailure { notes += "focusPolicy unreg err: ${describeThrowable(it)}" }
            }
        }
        focusPolicyCallbackBinder = null
        focusPolicyCallbackStub = null
        focusPolicyRegId = null
        setFocusResultMethod = null

        // 2. Restore any AppOps TAKE_AUDIO_FOCUS overrides back to default
        if (appOpsModifiedPackages.isNotEmpty()) {
            val count = appOpsModifiedPackages.size
            appOpsModifiedPackages.toList().forEach { pkg ->
                setTakeAudioFocusOp(pkg, "default")
            }
            appOpsModifiedPackages.clear()
            notes += "restored $count AppOps entry(s)"
        }
        usingAppOpsFocusFallback = false

        return if (notes.isEmpty()) "no focus override" else notes.joinToString(", ")
    }

    private fun invokePolicySetUidDeviceAffinity(
        policy: Any,
        uid: Int,
        devices: List<AudioDeviceInfo>,
    ): Pair<Boolean, String> {
        return try {
            val method: Method = policy.javaClass.getMethod(
                "setUidDeviceAffinity",
                Int::class.javaPrimitiveType,
                List::class.java,
            )
            val ok = (method.invoke(policy, uid, devices) as? Boolean) ?: false
            ok to if (ok) "ok" else "returned false"
        } catch (t: Throwable) {
            false to describeThrowable(t)
        }
    }

    private fun invokePolicyRemoveUidDeviceAffinity(policy: Any, uid: Int): Boolean {
        return runCatching {
            policy.javaClass.getMethod("removeUidDeviceAffinity", Int::class.javaPrimitiveType)
                .invoke(policy, uid) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun invokeServiceSetUidDeviceAffinity(
        callback: Any,
        uid: Int,
        deviceTypes: IntArray,
        deviceAddresses: Array<String>,
    ): Pair<Boolean, String> {
        val svc = iAudioService ?: return false to "iAudioService null"
        return try {
            val method = svc.javaClass.methods.firstOrNull {
                it.name == "setUidDeviceAffinity" && it.parameterTypes.size >= 3
            } ?: return false to "setUidDeviceAffinity missing"
            val res = when (method.parameterTypes.size) {
                4 -> method.invoke(svc, callback, uid, deviceTypes, deviceAddresses)
                3 -> method.invoke(svc, uid, deviceTypes, deviceAddresses)
                else -> return false to "arity ${method.parameterTypes.size}"
            }
            when (res) {
                is Boolean -> res to "returned $res"
                is Int -> (res == 0) to "status=$res"
                else -> false to "result=$res"
            }
        } catch (t: Throwable) {
            false to describeThrowable(t)
        }
    }

    private fun invokeServiceRemoveUidDeviceAffinity(callback: Any, uid: Int): Boolean {
        val svc = iAudioService ?: return false
        return runCatching {
            val method = svc.javaClass.methods.firstOrNull { it.name == "removeUidDeviceAffinity" }
                ?: return false
            val res = when (method.parameterTypes.size) {
                2 -> method.invoke(svc, callback, uid)
                1 -> method.invoke(svc, uid)
                else -> return false
            }
            res == 0 || res == true
        }.getOrDefault(false)
    }

    private fun extractPolicyCallback(policy: Any): Any? {
        return runCatching {
            policy.javaClass.getDeclaredMethod("cb").apply { isAccessible = true }.invoke(policy)
        }.getOrNull() ?: runCatching {
            policy.javaClass.getDeclaredField("mPolicyCb").apply { isAccessible = true }.get(policy)
        }.getOrNull()
    }

    private fun extractPolicyConfig(policy: Any): Any? {
        return runCatching {
            policy.javaClass.getDeclaredMethod("getConfig").apply { isAccessible = true }.invoke(policy)
        }.getOrNull() ?: runCatching {
            policy.javaClass.getDeclaredField("mConfig").apply { isAccessible = true }.get(policy)
        }.getOrNull()
    }

    private fun findOutputDevice(
        am: AudioManager,
        systemDeviceId: Int,
        fallbackType: Int,
        fallbackAddress: String,
    ): AudioDeviceInfo? {
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.firstOrNull { it.id == systemDeviceId }
            ?: outputs.firstOrNull {
                it.type == fallbackType && (fallbackAddress.isBlank() || it.address == fallbackAddress)
            }
            ?: outputs.firstOrNull { it.type == fallbackType }
    }

    private fun convertDeviceTypeToInternal(publicType: Int): Int {
        val reflected = runCatching {
            AudioDeviceInfo::class.java
                .getMethod("convertDeviceTypeToInternalDevice", Int::class.javaPrimitiveType)
                .invoke(null, publicType) as? Int
        }.getOrNull()
        if (reflected != null && reflected != 0) return reflected

        return when (publicType) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 0x2
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> 0x4
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 0x8
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 0x10
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 0x80
            AudioDeviceInfo.TYPE_USB_DEVICE -> 0x4000
            AudioDeviceInfo.TYPE_USB_HEADSET -> 0x4000000
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            -> 0x20000000
            AudioDeviceInfo.TYPE_AUX_LINE -> 0x200000
            else -> 0x80
        }
    }

    private fun describeThrowable(t: Throwable): String {
        val root = if (t is InvocationTargetException && t.targetException != null) {
            t.targetException
        } else {
            t
        }
        val msg = root.message?.take(140)?.trim().orEmpty()
        return if (msg.isNotEmpty()) "${root.javaClass.simpleName}: $msg" else root.javaClass.simpleName
    }
}
