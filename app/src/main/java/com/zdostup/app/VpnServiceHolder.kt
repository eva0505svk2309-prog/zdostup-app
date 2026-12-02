package com.zdostup.app

object VpnServiceHolder {
    sealed class State {
        data class Disconnected(val error: String? = null) : State()
        object Connecting : State()
        data class Connected(val server: String) : State()
    }
    @Volatile private var _state: State = State.Disconnected()
    @Volatile private var _lastError: String? = null
    @Volatile private var _connectedAt: Long = 0L
    fun state(): State = _state
    fun lastError(): String? = _lastError
    fun connectedAt(): Long = _connectedAt
    internal fun set(s: State) {
        _state = s
        when (s) {
            is State.Connected -> { _connectedAt = System.currentTimeMillis(); _lastError = null }
            is State.Disconnected -> if (!s.error.isNullOrBlank()) _lastError = s.error
            else -> Unit
        }
    }
}
