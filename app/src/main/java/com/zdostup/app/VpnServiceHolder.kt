package com.zdostup.app

object VpnServiceHolder {
    sealed class State {
        data class Disconnected(val error: String? = null) : State()
        object Connecting : State()
        data class Connected(val server: String) : State()
    }
    @Volatile private var _state: State = State.Disconnected()
    fun state(): State = _state
    internal fun set(s: State) { _state = s }
}
