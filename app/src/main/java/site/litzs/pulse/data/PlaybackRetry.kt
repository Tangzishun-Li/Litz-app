package site.litzs.pulse.data

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlin.math.abs

/** Retry a dropped read at its byte offset while the player can still consume
 * buffered audio. Permanent and route-level failures go directly to the service. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackRetry : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo:LoadErrorHandlingPolicy.LoadErrorInfo):Long {
        if(loadErrorInfo.errorCount>2)return C.TIME_UNSET
        for (e in generateSequence<Throwable>(loadErrorInfo.exception){it.cause}) {
            if (e is MatchedUnavailable || e is MatchedInterrupted) return C.TIME_UNSET
            if(e is AudioRouteChanged || e is RecordingConflict || e is StreamRestricted || e is NasError ||
                e is javax.net.ssl.SSLException || e is java.security.cert.CertificateException ||
                e is java.io.FileNotFoundException || e is SecurityException)return C.TIME_UNSET
            if(e is HttpDataSource.InvalidResponseCodeException &&
                (e.responseCode in 400..499 || e.responseCode in 502..504))return C.TIME_UNSET
        }
        val delay = super.getRetryDelayMsFor(loadErrorInfo)
        if (delay == C.TIME_UNSET) return delay
        return if (loadErrorInfo.errorCount == 1) 250L else 1_250L
    }
}

/** One small retry budget per queue occurrence. A successful open alone cannot
 * reset it, otherwise a server dropping just after the header would loop forever. */
internal class PlaybackRecovery {
    private var entry: String? = null
    private var attempts = 0
    private var time = 0L
    private val backoff = longArrayOf(850, 2_500, 6_000)
    fun reset() { entry = null; attempts = 0 }
    fun next(item: String, now: Long): Long? {
        if (entry != item || now - time >= 60_000L) reset()
        entry = item
        time = now
        return backoff.getOrNull(attempts)?.also { attempts++ }
    }
}

internal data class ResumePoint(val entry:String,val position:Long,val autoplay:Boolean) {
    fun confirmed(mediaId:String?,actual:Long,seekable:Boolean)=mediaId==entry &&
        (position==0L || seekable && abs(actual-position)<=2000)
}
