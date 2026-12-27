package wtf.mahdi.glassesconnect.protocol

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import wtf.mahdi.glassesconnect.R

/**
 * Structured gallery sync progress (r10): the UI resolves [res] and [args] through string
 * resources, so failure detection is a type check ([Failed]) instead of a text prefix.
 */
sealed interface SyncState {
    /** No sync has run yet / nothing to show. */
    data object Idle : SyncState

    /** Sync in progress. */
    data class Working(@StringRes val res: Int, val args: List<Any> = emptyList()) : SyncState

    /** Sync finished (also used for early "cannot sync" notices). */
    data class Done(@StringRes val res: Int, val args: List<Any> = emptyList()) : SyncState

    /** Sync failed; [detail] is the raw error text shown after the localized "Failed:" prefix. */
    data class Failed(val detail: String) : SyncState
}

/** Builds a [SyncState.Working] from a string resource and format arguments. */
fun syncWorking(@StringRes res: Int, vararg args: Any): SyncState.Working = SyncState.Working(res, args.toList())

/** Builds a [SyncState.Done] from a string resource and format arguments. */
fun syncDone(@StringRes res: Int, vararg args: Any): SyncState.Done = SyncState.Done(res, args.toList())

/** Text for a sync state, or null when there is nothing to show ([SyncState.Idle]). */
fun formatSyncState(context: Context, state: SyncState): String? = when (state) {
    SyncState.Idle -> null
    is SyncState.Working -> context.getString(state.res, *state.args.toTypedArray())
    is SyncState.Done -> context.getString(state.res, *state.args.toTypedArray())
    is SyncState.Failed -> context.getString(R.string.sync_failed, state.detail)
}

/** Compose variant of [formatSyncState]. */
@Composable
fun syncStateText(state: SyncState): String? = when (state) {
    SyncState.Idle -> null
    is SyncState.Working -> stringResource(state.res, *state.args.toTypedArray())
    is SyncState.Done -> stringResource(state.res, *state.args.toTypedArray())
    is SyncState.Failed -> stringResource(R.string.sync_failed, state.detail)
}
