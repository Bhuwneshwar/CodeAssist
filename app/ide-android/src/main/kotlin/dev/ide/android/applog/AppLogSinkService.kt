package dev.ide.android.applog

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import dev.ide.android.AppLogSinkRegistry
import dev.ide.core.applog.AppLogWire
import dev.ide.core.inspector.InspectorWire

/**
 * The exported Binder service the log bridge injected into a running debug app binds to (resolved by the
 * [AppLogWire.SINK_ACTION] intent) and pushes its log frames over. A `LocalSocket` can't cross the
 * untrusted-app boundary — SELinux denies one untrusted app connecting to another's abstract socket
 * (`avc: denied { connectto }`) — so Binder is the sanctioned channel. Each [AppLogWire.TXN_SUBMIT]
 * transaction carries a `String[]` of wire payloads, routed to the active [dev.ide.android.AppLogChannelImpl]
 * via [AppLogSinkRegistry] (both live in the IDE process).
 *
 * Exported with no permission (the built app is signed with a different key, so a signature permission can't
 * gate it); safe because the channel drops every frame whose HELLO package isn't the currently-launched app —
 * a stray bind from another app contributes nothing. This matches the prior socket transport's trust model.
 */
class AppLogSinkService : Service() {

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == AppLogWire.TXN_SUBMIT) {
                data.enforceInterface(AppLogWire.BINDER_DESCRIPTOR)
                val frames = data.createStringArray()?.filterNotNull().orEmpty()
                // Feed the UI-process channel directly. Capture is configured on project open (independent of
                // the build daemon), so there is no cross-process relay to route through.
                if (frames.isNotEmpty()) AppLogSinkRegistry.active?.acceptFrames(frames)
                return true // oneway transaction — no reply
            }
            if (code == AppLogWire.TXN_SUBMIT_CRASH) {
                data.enforceInterface(AppLogWire.BINDER_DESCRIPTOR)
                val pkg = data.readString().orEmpty()
                val jsonPayload = data.readString().orEmpty()
                val accepted = AppLogSinkRegistry.active?.acceptCrashFrame(pkg, jsonPayload) == true
                reply?.writeNoException()
                reply?.writeInt(if (accepted) 1 else 0)
                return true
            }
            if (code == InspectorWire.TXN_REGISTER_AGENT) {
                data.enforceInterface(AppLogWire.BINDER_DESCRIPTOR)
                val pkg = data.readString().orEmpty()
                val pid = data.readInt()
                val agentBinder = data.readStrongBinder()
                val channel = AppLogSinkRegistry.active
                val accepted = channel != null && pkg in channel.acceptedPackages()
                val enabled = accepted && AppLogSinkRegistry.inspectorEnabledProvider()
                if (enabled && agentBinder != null) {
                    AppLogSinkRegistry.onInspectorAgentConnected?.invoke(pkg, pid, agentBinder)
                }
                reply?.writeNoException()
                reply?.writeInt(if (enabled) 1 else 0)
                reply?.writeInt(if (AppLogSinkRegistry.crashScreenEnabledProvider()) 1 else 0)
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        // Only the bridge binds by the sink action. The IDE's own keep-alive binding (AppLogSinkKeepAlive) names
        // the component instead, and its release is not an app disconnecting.
        if (intent?.action == AppLogWire.SINK_ACTION) {
            AppLogSinkRegistry.active?.onClientDisconnected()
            AppLogSinkRegistry.onInspectorAgentConnected?.invoke("", 0, null)
        }
        return false
    }
}
