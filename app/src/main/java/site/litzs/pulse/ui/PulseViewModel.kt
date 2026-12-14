package site.litzs.pulse.ui

import android.app.Application
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.RemoteWidget
import site.litzs.pulse.widget.SourceSchedule
import kotlinx.coroutines.flow.collect

data class PulseUi(
    val fleetError: String? = null,
    val feedError: String? = null,
    val index: FeedIndex? = null,
    val sending: Boolean = false,
    val submitted: String? = null,
    val fresh: Boolean = false,
)

class PulseViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = SettingsRepository(app)
    private val state = MutableStateFlow(PulseUi(index = PulseService.cachedFeeds(app)))
    val ui = state.asStateFlow()
    private val fleetLock = Mutex()
    private val feedsLock = Mutex()

    private fun message(e: Exception) = connectionMessage(e)

    fun useSavedFeeds(){
        val cached=PulseService.cachedFeeds(getApplication())?:return
        state.update{if(it.sending||it.index?.busy==true) it else it.copy(index=cached)}
    }

    internal suspend fun followScheduledFeeds() {
        SourceSchedule.updates.collect { (scope, index) ->
            if (scope != SourceSchedule.scope() || !Part.RSS.enabled(getApplication())) return@collect
            state.update {
                if (it.sending || feedsLock.isLocked) it
                else it.copy(index = index, feedError = null,
                    submitted = if (!index.busy && index.report != null) null else it.submitted)
            }
        }
    }

    private suspend fun watchFeedJob(profile:Pairing){
        // Only follow a bounded, already running job. No periodic polling in manual mode.
        repeat(40){
            if(state.value.index?.busy!=true || state.value.feedError!=null)return
            kotlinx.coroutines.delay(2400)
            if(!Part.RSS.enabled(getApplication())||repo.current().pairing!=profile)return
            loadFeeds(profile)
        }
    }

    fun reloadFeeds(profile: Pairing) {
        viewModelScope.launch { loadFeeds(profile); watchFeedJob(profile) }
    }

    fun markCached() {
        state.update { it.copy(fresh = false) }
    }

    suspend fun loadNodes(profile: Pairing) =
        fleetLock.withLock {
            try {
                if (!Part.DEVICES.enabled(getApplication())) return@withLock
                val raw = PulseService.nodes(profile)
                if (!Part.DEVICES.enabled(getApplication())) return@withLock
                Fleet.parse(raw)
                repo.saveFleet(profile, raw)
                state.update { it.copy(fleetError = null, fresh = true) }
                RemoteWidget().updateAll(getApplication<Application>())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.update { it.copy(fleetError = message(e), fresh = false) }
            }
        }

    suspend fun loadFeeds(profile: Pairing) =
        feedsLock.withLock {
            try {
                if (!Part.RSS.enabled(getApplication())) return@withLock
                val list = PulseService.feeds(profile, getApplication())
                if (!Part.RSS.enabled(getApplication())) return@withLock
                Highlights.rss(getApplication(), list)
                state.update {
                    it.copy(
                        index = list,
                        feedError = null,
                        submitted = if (!list.busy && list.report != null) null else it.submitted,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.update { it.copy(feedError = message(e)) }
            }
        }

    fun refreshFeeds(profile: Pairing, feed: FeedAction) {
        if (
            !Part.RSS.enabled(getApplication()) ||
                state.value.sending ||
                state.value.index?.busy == true ||
                state.value.index?.feedUnavailable == true
        )
            return
        state.update { it.copy(sending = true, submitted = null) }
        viewModelScope.launch {
            try {
                PulseService.refresh(profile, feed.path, feed.title)
                state.update { it.copy(submitted = feed.label + " · 已提交", feedError = null) }
                loadFeeds(profile)
                state.update{it.copy(sending=false)}
                watchFeedJob(profile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.update { it.copy(feedError = message(e)) }
            } finally {
                state.update { it.copy(sending = false) }
            }
        }
    }
}
