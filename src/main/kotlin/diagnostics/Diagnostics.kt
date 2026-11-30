package diagnostics

import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.HttpResponse
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLAnchorElement
import kotlin.js.Date

private external fun encodeURIComponent(value: String): String

/** Current popup only. Callers supply operation names and numeric metadata, never request data. */
object Diagnostics {
    private val events = ArrayDeque<String>()
    private var sequence = 0

    class Attempt(id: Int, operation: String) {
        private val label = "#$id $operation"
        private val started = Date.now()

        init { record("started") }

        suspend inline fun <reified T> read(response: HttpResponse): T {
            record("read response HTTP ${response.status.value}")
            return response.body()
        }

        fun record(event: String) {
            if (events.size >= 500) events.removeFirst()
            events.addLast("${Date().toISOString()}  ${(Date.now() - started).toLong()}ms  $label  $event")
        }
    }

    suspend fun <T> request(operation: String, block: suspend (Attempt) -> T): T {
        val attempt = Attempt(++sequence, operation)
        try {
            return withTimeout(30_000L) { block(attempt) }.also { attempt.record("completed") }
        } catch (e: TimeoutCancellationException) {
            attempt.record("timeout")
            throw e
        } catch (e: CancellationException) {
            attempt.record("cancelled")
            throw e
        } catch (e: dynamic) {
            attempt.record(if (e is ResponseException) "failed HTTP ${e.response.status.value}" else "failed")
            throw e
        }
    }

    internal fun report(version: String, userAgent: String): String {
        val browserVersion = Regex("""(?:Firefox|Edg|Chrome)/[0-9.]+""")
            .findAll(userAgent).lastOrNull()?.value ?: "unknown"
        return "Jiggl $version\nBrowser engine/version: $browserVersion\n" + events.joinToString("\n")
    }

    fun download() {
        val version = js("browser.runtime.getManifest().version") as String
        val link = document.createElement("a") as HTMLAnchorElement
        link.href = "data:text/plain;charset=utf-8," + encodeURIComponent(report(version, window.navigator.userAgent))
        link.download = "jiggl-diagnostics-$version.txt"
        document.body?.appendChild(link)
        link.click()
        link.remove()
    }
}
