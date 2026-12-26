package site.litzs.pulse.data

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal class SignedExchangeRejected : IOException()

/** A signed call is valid for one network exchange. OkHttp may otherwise follow a
 * 503 with Retry-After: 0 even when connection retries are disabled. */
internal class SignedExchange(private val original: Request) : Interceptor {
    private val sent = AtomicBoolean()

    override fun intercept(chain: Interceptor.Chain): Response {
        val wire = chain.request()
        if (!wire.url.isHttps || wire.url != original.url || wire.method != original.method ||
            wire.header("Authorization") != null || !sent.compareAndSet(false, true))
            throw SignedExchangeRejected()
        val response = chain.proceed(wire)
        return if (response.code == 503 || response.code == 408)
            response.newBuilder().header("Retry-After", "1").build() else response
    }
}

internal fun OkHttpClient.signedCall(request: Request): Call = newBuilder()
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).cache(null)
    .addNetworkInterceptor(SignedExchange(request)).build().newCall(request)
