package diagnostics

import kotlinx.coroutines.MainScope
import kotlinx.coroutines.promise
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFails
import kotlin.test.assertFalse

class DiagnosticsTest {
    @Test
    fun reportOmitsRawErrorsAndBrowserDetails() = MainScope().promise {
        assertFails {
            Diagnostics.request("submit worklog") { attempt ->
                attempt.record("send via tab index=7")
                error("https://private.example/rest/PRIVATE-123?token=private-token")
            }
        }
        val report = Diagnostics.report("0.5.2", "private-device Chrome/120.0.1 private-account")
        assertContains(report, "Chrome/120.0.1")
        assertContains(report, "submit worklog  send via tab index=7")
        assertContains(report, "submit worklog  failed")
        assertFalse(report.contains("private", ignoreCase = true))
    }
}
