package com.tian.kele

import android.os.Handler
import android.os.Looper

/**
 * Process-wide view of the VPN connection state, shared between
 * [KeleVpnService] (writer) and the UI (reader). The service runs in the
 * same process as the activity, so a simple observable singleton is enough.
 */
object VpnState {

    enum class Status { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

    @Volatile
    var status: Status = Status.STOPPED
        private set

    @Volatile
    var message: String = ""
        private set

    @Volatile
    var activeNodeName: String = ""
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    fun update(status: Status, message: String = "", activeNodeName: String = this.activeNodeName) {
        this.status = status
        this.message = message
        this.activeNodeName = if (status == Status.STOPPED || status == Status.ERROR) "" else activeNodeName
        val snapshot: List<() -> Unit>
        synchronized(listeners) { snapshot = ArrayList(listeners) }
        mainHandler.post { snapshot.forEach { it() } }
    }
}
