package wtf.mahdi.glassesconnect.ui

import android.content.Context
import wtf.mahdi.glassesconnect.R

/**
 * Display text for [wtf.mahdi.glassesconnect.UiState.state] (r10). The raw state value stays
 * untouched (readiness checks and the MCP snapshot use it); only the visible label is localized.
 */
fun connectionStateText(context: Context, state: String): String {
    val reconnect = Regex("""Waiting to reconnect \((\d+) s\)""").matchEntire(state)
    if (reconnect != null) return context.getString(R.string.conn_waiting_reconnect, reconnect.groupValues[1].toInt())
    if (state == "Disconnected") return context.getString(R.string.conn_disconnected)
    if (state == "Connect failed") return context.getString(R.string.conn_connect_failed)
    if (state.startsWith("Connecting RFCOMM")) return context.getString(R.string.conn_connecting_rfcomm)
    val prefix = state.substringBefore(":")
    if (prefix != state) {
        val res = when (prefix.trim()) {
            "Negotiating" -> R.string.conn_state_negotiating
            "Authenticating" -> R.string.conn_state_authenticating
            "Unauthenticated" -> R.string.conn_state_unauthenticated
            "Ready" -> R.string.conn_state_ready
            "Failed" -> R.string.conn_state_failed
            "Closed" -> R.string.conn_state_closed
            else -> 0
        }
        if (res != 0) return context.getString(res) + state.removePrefix(prefix)
    }
    return state
}
