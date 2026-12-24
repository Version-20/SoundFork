package com.example.routing

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import com.example.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

data class DeviceVolumeResult(
    val success: Boolean,
    val actualPercent: Int,
    val note: String,
)

data class DualVolumeSnapshot(
    val success: Boolean,
    val externalPercent: Int,
    val phonePercent: Int,
    val note: String,
)

data class RoutingHealthResult(
    val healthy: Boolean,
    val reason: String,
)

/**
 * Manages binding and typed Parcel RPC calls to [PrivilegedAudioUserService] running inside
 * Shizuku's privileged shell process (UID 2000).
 */
class ShizukuAudioServiceClient(private val context: Context) {

    private val bindMutex = Mutex()
    @Volatile
    private var remoteBinder: IBinder? = null
    private var pendingConnection: CompletableDeferred<IBinder?>? = null

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, PrivilegedAudioUserService::class.java.name),
    )
        .daemon(false)
        .processNameSuffix("audio_router")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE + 24)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            remoteBinder = service
            pendingConnection?.complete(service)
            pendingConnection = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteBinder = null
        }
    }

    /**
     * Ensures [PrivilegedAudioUserService] is bound and alive, waiting up to 6 seconds for Shizuku
     * to spawn the shell process on first connection.
     */
    suspend fun ensureBound(): Pair<IBinder?, String?> = bindMutex.withLock {
        val current = remoteBinder
        if (current != null && current.isBinderAlive && current.pingBinder()) {
            return current to null
        }
        remoteBinder = null

        val deferred = CompletableDeferred<IBinder?>()
        pendingConnection = deferred

        val bindError = withContext(Dispatchers.Main) {
            try {
                Shizuku.bindUserService(userServiceArgs, serviceConnection)
                null
            } catch (t: Throwable) {
                pendingConnection = null
                t.message ?: t.javaClass.simpleName
            }
        }
        if (bindError != null) {
            return null to "Shizuku.bindUserService failed: $bindError"
        }

        val binder = withTimeoutOrNull(6_000L) { deferred.await() }
        if (binder == null || !binder.isBinderAlive) {
            pendingConnection = null
            return null to "Timed out waiting for Shizuku UserService to start"
        }
        remoteBinder = binder
        binder to null
    }

    suspend fun applyRouting(
        uids: IntArray,
        externalType: Int,
        externalAddress: String,
        externalSystemDeviceId: Int,
        phoneAddress: String,
        forceAlertsToPhone: Boolean,
        preferPhoneMicBeta: Boolean,
        allowSimultaneousPlayback: Boolean = true,
        useSpeakerMix: Boolean = false,
        otherAppUids: IntArray = IntArray(0),
        selfAppUid: Int = android.os.Process.myUid(),
    ): EngineApplyResult = withContext(Dispatchers.IO) {
        val (binder, err) = ensureBound()
        if (binder == null) {
            return@withContext EngineApplyResult(
                success = false,
                appliedUids = emptySet(),
                failedUids = uids.toSet(),
                mechanismUsed = "Shizuku UserService",
                detailMessage = err ?: "Could not connect to Shizuku UserService",
            )
        }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PrivilegedAudioUserService.DESCRIPTOR)
            data.writeIntArray(uids)
            data.writeInt(externalType)
            data.writeString(externalAddress)
            data.writeInt(externalSystemDeviceId)
            data.writeString(phoneAddress)
            data.writeInt(if (forceAlertsToPhone) 1 else 0)
            data.writeInt(if (preferPhoneMicBeta) 1 else 0)
            data.writeInt(if (allowSimultaneousPlayback) 1 else 0)
            data.writeInt(if (useSpeakerMix) 1 else 0)
            data.writeIntArray(otherAppUids)
            data.writeInt(selfAppUid)

            val ok = binder.transact(PrivilegedAudioUserService.TX_APPLY_ROUTING, data, reply, 0)
            if (!ok) {
                return@withContext EngineApplyResult(
                    success = false,
                    appliedUids = emptySet(),
                    failedUids = uids.toSet(),
                    mechanismUsed = "Shizuku UserService",
                    detailMessage = "Binder transaction rejected by UserService",
                )
            }
            reply.readException()
            val success = reply.readInt() != 0
            val applied = (reply.createIntArray() ?: IntArray(0)).toSet()
            val mechanism = reply.readString().orEmpty().ifBlank { "Shizuku UserService" }
            val detail = reply.readString().orEmpty()
            val failed = uids.toSet() - applied

            EngineApplyResult(
                success = success,
                appliedUids = applied,
                failedUids = failed,
                mechanismUsed = mechanism,
                detailMessage = detail,
            )
        } catch (t: Throwable) {
            remoteBinder = null
            EngineApplyResult(
                success = false,
                appliedUids = emptySet(),
                failedUids = uids.toSet(),
                mechanismUsed = "Shizuku UserService",
                detailMessage = "UserService RPC error: ${t.javaClass.simpleName}: ${t.message}",
            )
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun updateSingleUid(
        uid: Int,
        add: Boolean,
        externalType: Int,
        externalAddress: String,
        externalSystemDeviceId: Int,
        otherAppUids: IntArray = IntArray(0),
    ): Boolean = withContext(Dispatchers.IO) {
        val (binder, _) = ensureBound()
        if (binder == null) return@withContext false

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PrivilegedAudioUserService.DESCRIPTOR)
            data.writeInt(uid)
            data.writeInt(if (add) 1 else 0)
            data.writeInt(externalType)
            data.writeString(externalAddress)
            data.writeInt(externalSystemDeviceId)
            data.writeIntArray(otherAppUids)

            if (!binder.transact(PrivilegedAudioUserService.TX_UPDATE_UID, data, reply, 0)) {
                return@withContext false
            }
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun clearRouting(uids: IntArray) = withContext(Dispatchers.IO) {
        val binder = remoteBinder ?: return@withContext
        if (!binder.isBinderAlive) return@withContext

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PrivilegedAudioUserService.DESCRIPTOR)
            data.writeIntArray(uids)
            binder.transact(PrivilegedAudioUserService.TX_CLEAR_ROUTING, data, reply, 0)
            reply.readException()
        } catch (_: Throwable) {
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun getFocusDiagnostics(): String = withContext(Dispatchers.IO) {
        val (binder, err) = ensureBound()
        if (binder == null) return@withContext "UserService unavailable: ${err ?: "not connected"}"

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PrivilegedAudioUserService.DESCRIPTOR)
            val ok = binder.transact(PrivilegedAudioUserService.TX_GET_DIAGNOSTICS, data, reply, 0)
            if (!ok) return@withContext "Diagnostics RPC rejected by UserService"
            reply.readException()
            reply.readString().orEmpty().ifBlank { "No diagnostics returned" }
        } catch (t: Throwable) {
            "Diagnostics RPC error: ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun setDeviceVolume(
        deviceType: Int,
        deviceAddress: String,
        percent: Int,
    ): DeviceVolumeResult = withContext(Dispatchers.IO) {
        val (binder, err) = ensureBound()
        if (binder == null) {
            return@withContext DeviceVolumeResult(false, -1, err ?: "UserService unavailable")
        }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PrivilegedAudioUserService.DESCRIPTOR)
            data.writeInt(deviceType)
            data.writeString(deviceAddress)
            data.writeInt(percent.coerceIn(0, 100))
            val ok = binder.transact(PrivilegedAudioUserService.TX_SET_DEVICE_VOLUME, data, reply, 0)
            if (!ok) return@withContext DeviceVolumeResult(false, -1, "RPC rejected")
            reply.readException()
            val success = reply.readInt() != 0
            val actualPercent = reply.readInt()
            val note = reply.readString().orEmpty()
            DeviceVolumeResult(success, actualPercent, note)
        } catch (t: Throwable) {
            DeviceVolumeResult(false, -1, "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun getDeviceVolumes(
        externalType: Int,
        externalAddress: String,
        phoneAddress: String,
    ): DualVolumeSnapshot = withContext(Dispatchers.IO) {
        val (binder, err) = ensureBound()
        if (binder == null) {
            return@withContext DualVolumeSnapshot(false, -1, -1, err ?: "UserService unavailable")
        }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PrivilegedAudioUserService.DESCRIPTOR)
            data.writeInt(externalType)
            data.writeString(externalAddress)
            data.writeString(phoneAddress)
            val ok = binder.transact(PrivilegedAudioUserService.TX_GET_DEVICE_VOLUMES, data, reply, 0)
            if (!ok) return@withContext DualVolumeSnapshot(false, -1, -1, "RPC rejected")
            reply.readException()
            val success = reply.readInt() != 0
            val extPct = reply.readInt()
            val phonePct = reply.readInt()
            val note = reply.readString().orEmpty()
            DualVolumeSnapshot(success, extPct, phonePct, note)
        } catch (t: Throwable) {
            DualVolumeSnapshot(false, -1, -1, "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun checkHealth(expectSpeakerMix: Boolean): RoutingHealthResult = withContext(Dispatchers.IO) {
        val binder = remoteBinder
        if (binder == null || !binder.isBinderAlive) {
            return@withContext RoutingHealthResult(false, "UserService disconnected")
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PrivilegedAudioUserService.DESCRIPTOR)
            data.writeInt(if (expectSpeakerMix) 1 else 0)
            val ok = binder.transact(PrivilegedAudioUserService.TX_CHECK_HEALTH, data, reply, 0)
            if (!ok) return@withContext RoutingHealthResult(false, "Health RPC rejected")
            reply.readException()
            val healthy = reply.readInt() != 0
            val reason = reply.readString().orEmpty()
            RoutingHealthResult(healthy, reason)
        } catch (t: Throwable) {
            RoutingHealthResult(false, "Health check error: ${t.javaClass.simpleName}")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun sendMediaPlay(targetPackages: Array<String>): Boolean = withContext(Dispatchers.IO) {
        val (binder, _) = ensureBound()
        if (binder == null) return@withContext false

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PrivilegedAudioUserService.DESCRIPTOR)
            data.writeStringArray(targetPackages)
            val ok = binder.transact(PrivilegedAudioUserService.TX_SEND_MEDIA_PLAY, data, reply, 0)
            if (!ok) return@withContext false
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun unbind() {
        try {
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
        } catch (_: Throwable) {
        }
        remoteBinder = null
    }
}
