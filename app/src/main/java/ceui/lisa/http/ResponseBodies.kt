package ceui.lisa.http

import androidx.annotation.WorkerThread
import ceui.pixiv.api.Client
import ceui.pixiv.shaftapi.WorkHarvestResponseObserver
import com.google.gson.Gson
import java.io.IOException
import java.io.Reader
import kotlinx.coroutines.CancellationException
import okhttp3.ResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Blocking [ResponseBody] parsers. Call on a background thread / `Dispatchers.IO`.
 * The body is closed on both success and failure.
 *
 * Gson uses [ResponseBody.charStream], which honors the HTTP charset and skips a BOM.
 * Jsoup uses the Content-Type charset when present, otherwise detects BOM / HTML meta.
 */
object ResponseBodies {

    @WorkerThread
    @JvmStatic
    @Throws(IOException::class)
    fun <T> fromJson(body: ResponseBody, gson: Gson, type: Class<T>): T? {
        var reader: RecordingReader? = null
        try {
            val parsed = body.use { owned ->
                RecordingReader(owned.charStream()).use { tracked ->
                    reader = tracked
                    gson.fromJson(tracked, type)
                }
            }
            // Gson swallows EOFException on the first token (treating it as an empty document);
            // surface any transport-level read failure instead of returning null.
            reader?.ioFailure?.let { throw it }
            if (parsed != null && WorkHarvestResponseObserver.isObservedType(type)) {
                Client.observeWorkHarvest(parsed)
            }
            return parsed
        } catch (e: Exception) {
            // CancellationException extends IllegalStateException, so Gson wraps it in
            // JsonSyntaxException when thrown from the reader. Check cancellation first.
            generateSequence(e as Throwable?) { it.cause }
                .filterIsInstance<CancellationException>()
                .firstOrNull()
                ?.let { throw it }
            // Only unwrap genuine stream/transport read failures, never Gson's own
            // MalformedJsonException or JSON-level EOFException (both extend IOException).
            reader?.ioFailure?.let { throw it }
            throw e
        }
    }

    @WorkerThread
    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun parseHtml(body: ResponseBody, baseUri: String = ""): Document {
        body.use { owned ->
            val charsetName = owned.contentType()?.charset()?.name()
            return Jsoup.parse(owned.byteStream(), charsetName, baseUri)
        }
    }
}

@WorkerThread
@Throws(IOException::class)
fun <T> ResponseBody.fromJson(gson: Gson, type: Class<T>): T? =
    ResponseBodies.fromJson(this, gson, type)

@WorkerThread
@Throws(IOException::class)
fun ResponseBody.parseHtml(baseUri: String = ""): Document =
    ResponseBodies.parseHtml(this, baseUri)

private class RecordingReader(private val delegate: Reader) : Reader() {
    var ioFailure: IOException? = null
        private set

    override fun read(cbuf: CharArray, off: Int, len: Int): Int =
        try {
            delegate.read(cbuf, off, len)
        } catch (e: IOException) {
            ioFailure = e
            throw e
        }

    override fun close() = delegate.close()
}
