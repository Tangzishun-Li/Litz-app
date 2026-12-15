package site.litzs.pulse.data

import okhttp3.OkHttpClient

// Built only for emulator tests. The release has no transport override.
internal object PlaybackTransport {
    @Volatile var fixture:OkHttpClient?=null
    fun use(client:OkHttpClient)=fixture?:client
    fun home(wifi:Boolean)=fixture!=null || wifi
}
