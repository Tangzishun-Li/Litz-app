package site.litzs.pulse.data

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlin.math.abs

/** Retry temporary transport faults at most once on the same connection.
 * A bad session, Wi-Fi policy, missing file or mismatched recording needs user action. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackRetry : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo:LoadErrorHandlingPolicy.LoadErrorInfo):Long {
        if(loadErrorInfo.errorCount>1)return C.TIME_UNSET
        for (e in generateSequence<Throwable>(loadErrorInfo.exception){it.cause}) {
            if(e is RecordingConflict || e is StreamRestricted || e is NasError ||
                e is javax.net.ssl.SSLException || e is java.security.cert.CertificateException ||
                e is java.io.FileNotFoundException || e is SecurityException)return C.TIME_UNSET
            if(e is HttpDataSource.InvalidResponseCodeException &&
                (e.responseCode in 400..499 || e.responseCode in 502..504))return C.TIME_UNSET
        }
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}

internal data class ResumePoint(val entry:String,val position:Long,val autoplay:Boolean) {
    fun confirmed(mediaId:String?,actual:Long,seekable:Boolean)=mediaId==entry &&
        (position==0L || seekable && abs(actual-position)<=2000)
}
