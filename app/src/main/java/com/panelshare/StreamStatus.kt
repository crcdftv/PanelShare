package com.panelshare

object StreamStatus {

    enum class State {
        IDLE,
        CONNECTING,
        CONNECTED,
        STREAMING,
        ERROR,
        STOPPED
    }

    fun interface Listener {
        fun onStatusChanged(state: State, message: String)
    }

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var message: String = ""
        private set

    @Volatile
    private var listener: Listener? = null

    fun setListener(newListener: Listener?) {
        listener = newListener
        newListener?.onStatusChanged(state, message)
    }

    fun update(newState: State, newMessage: String) {
        state = newState
        message = newMessage
        listener?.onStatusChanged(newState, newMessage)
    }

    fun reset() {
        update(State.IDLE, "")
    }
}
