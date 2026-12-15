package site.litzs.pulse.data

import okhttp3.OkHttpClient

internal object PlaybackTransport {
    fun use(client:OkHttpClient)=client
    fun home(wifi:Boolean)=wifi
}
