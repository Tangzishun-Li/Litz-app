package site.litzs.pulse.ops

import android.content.Context
import kotlinx.coroutines.flow.StateFlow
import site.litzs.pulse.data.AlertRecord

/**
 * Phone data entry for the ops batch. UI and the desktop widget only use these five methods;
 * [observe]/[current] never start network work.
 */
internal object OpsCenter {
    fun observe(context: Context): StateFlow<OpsView> = OpsRuntime.observe(context)

    fun current(context: Context): OpsView = OpsRuntime.current(context)

    suspend fun configure(context: Context, prefs: OpsPrefs) = OpsRuntime.configure(context, prefs)

    suspend fun refresh(context: Context) = OpsRuntime.refresh(context)

    suspend fun history(context: Context, id: String): List<OpsPoint> = OpsRuntime.history(context, id)

    suspend fun records(context: Context): List<AlertRecord> = OpsRuntime.records(context)
}
