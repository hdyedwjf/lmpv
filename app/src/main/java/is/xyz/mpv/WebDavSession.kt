package `is`.xyz.mpv

import android.util.Log
import android.util.Xml
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.io.Reader
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Small WebDAV client built on OkHttp. Directory listings and media playback both talk to the
 * server directly; mpv is given the WebDAV URL plus the Authorization header value in
 * [authorizationHeader], so no loopback proxy is needed.
 */
class WebDavSession private constructor(
    private val baseUrl: HttpUrl,
    private val client: OkHttpClient,
    /** Value for the HTTP `Authorization` header, or null for anonymous servers. */
    val authorizationHeader: String?,
) {
    data class Entry(
        val name: String,
        val url: HttpUrl,
        val isDirectory: Boolean,
        val size: Long,
    )

    data class Listing(
        val entries: List<Entry>,
        val protocol: String,
    )

    /**
     * List a WebDAV collection. The returned protocol is the protocol negotiated for the request
     * (usually HTTP/2 for HTTPS servers that support it).
     */
    fun list(url: HttpUrl): Listing {
        val body = PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE)
        val request = requestBuilder(url)
            .method("PROPFIND", body)
            .header("Depth", "1")
            .build()

        client.newCall(request).execute().use { response ->
            Log.v(TAG, "WebDAV PROPFIND $url -> ${response.code} ${response.protocol}")
            if (response.code == 401 || response.code == 403)
                throw WebDavException.Auth(response.code)
            if (!response.isSuccessful)
                throw WebDavException.Http(response.code, response.message)

            val contentType = response.header("Content-Type").orEmpty()
            if (response.code != 207 && !contentType.contains("xml", ignoreCase = true))
                throw WebDavException.NotWebDav

            val reader = response.body?.charStream() ?: throw WebDavException.Empty
            val entries = try {
                reader.use { parseMultiStatus(url, it) }
            } catch (e: XmlPullParserException) {
                throw WebDavException.NotWebDav
            }
            return Listing(entries, protocolName(response.protocol))
        }
    }

    private fun requestBuilder(url: HttpUrl): Request.Builder {
        val builder = Request.Builder().url(url)
        // Only send the credential to the server the session was created for.
        if (authorizationHeader != null && url.host == baseUrl.host && url.port == baseUrl.port)
            builder.header("Authorization", authorizationHeader)
        return builder
    }

    private fun parseMultiStatus(base: HttpUrl, reader: Reader): List<Entry> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(reader)

        val result = ArrayList<Entry>()
        var inResponse = false
        var href: String? = null
        var isDirectory = false
        var size = 0L
        var displayName: String? = null
        var textTarget: String? = null
        val text = StringBuilder()

        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT)
                break

            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "response" -> {
                        inResponse = true
                        href = null
                        isDirectory = false
                        size = 0L
                        displayName = null
                    }
                    "collection" -> if (inResponse) isDirectory = true
                    "href", "getcontentlength", "displayname" -> if (inResponse) {
                        textTarget = parser.name
                        text.setLength(0)
                    }
                }

                XmlPullParser.TEXT -> if (textTarget != null) {
                    text.append(parser.text)
                }

                XmlPullParser.END_TAG -> {
                    val name = parser.name
                    if (inResponse && name == textTarget) {
                        val value = text.toString()
                        when (name) {
                            "href" -> href = value
                            "getcontentlength" -> size = value.trim().toLongOrNull() ?: 0L
                            "displayname" -> displayName = value
                        }
                        textTarget = null
                    }

                    if (name == "response" && inResponse) {
                        inResponse = false
                        val rawHref = href?.trim()
                        if (!rawHref.isNullOrEmpty()) {
                            val resolved = try {
                                base.resolve(rawHref)
                            } catch (e: Exception) {
                                null
                            }
                            if (resolved != null && !isSameCollection(base, resolved)) {
                                var entryUrl = resolved
                                if (isDirectory && !entryUrl.toString().endsWith("/"))
                                    entryUrl = entryUrl.newBuilder().addPathSegment("").build()

                                val nameFromUrl = entryUrl.pathSegments.lastOrNull { it.isNotEmpty() }.orEmpty()
                                val name = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: nameFromUrl
                                if (isDirectory || isPlayable(nameFromUrl)) {
                                    result += Entry(name, entryUrl, isDirectory, size)
                                }
                            }
                        }
                    }
                }
            }
        }

        result.sortWith(
            compareByDescending<Entry> { it.isDirectory }
                .thenBy { it.name.lowercase() }
        )
        return result
    }

    private fun isSameCollection(base: HttpUrl, other: HttpUrl): Boolean {
        return base.host == other.host &&
                base.port == other.port &&
                base.encodedPath.trimEnd('/') == other.encodedPath.trimEnd('/')
    }

    private fun isPlayable(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in Utils.MEDIA_EXTENSIONS && ext !in Utils.PLAYLIST_EXTENSIONS
    }

    companion object {
        private const val TAG = "mpv"
        private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()
        private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:">
  <d:prop>
    <d:displayname/>
    <d:resourcetype/>
    <d:getcontentlength/>
  </d:prop>
</d:propfind>"""

        /**
         * Normalize the URL entered by the user. If the scheme is omitted, HTTPS is assumed.
         * WebDAV collections are addressed with a trailing slash.
         */
        fun normalizeBaseUrl(input: String): HttpUrl? {
            var value = input.trim()
            if (value.isEmpty())
                return null
            if (!value.startsWith("http://", ignoreCase = true) &&
                !value.startsWith("https://", ignoreCase = true)
            ) {
                value = "https://$value"
            }
            val url = value.toHttpUrlOrNull() ?: return null
            return if (url.toString().endsWith("/"))
                url
            else
                url.newBuilder().addPathSegment("").build()
        }

        fun create(
            baseUrl: HttpUrl,
            user: String,
            password: String,
            allowSelfSigned: Boolean,
        ): WebDavSession {
            val builder = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)

            if (allowSelfSigned) {
                val trustManager = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf(trustManager), SecureRandom())
                builder.sslSocketFactory(sslContext.socketFactory, trustManager)
                builder.hostnameVerifier { _, _ -> true }
            }

            val authorization = if (user.isNotEmpty() || password.isNotEmpty())
                Credentials.basic(user, password, Charsets.UTF_8)
            else
                null

            return WebDavSession(baseUrl, builder.build(), authorization)
        }

        private fun protocolName(protocol: Protocol): String = when (protocol) {
            Protocol.HTTP_2 -> "HTTP/2"
            Protocol.HTTP_1_1 -> "HTTP/1.1"
            else -> protocol.toString()
        }
    }
}

sealed class WebDavException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class Auth(val code: Int) : WebDavException("Authentication failed ($code)")
    class Http(val code: Int, val reason: String) : WebDavException("HTTP $code $reason")
    object NotWebDav : WebDavException("Server did not return a WebDAV listing")
    object Empty : WebDavException("Empty WebDAV response")
}
