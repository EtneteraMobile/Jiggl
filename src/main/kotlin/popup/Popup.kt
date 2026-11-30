package popup

import Preferences
import diagnostics.Diagnostics
import initializeApis
import api.JiraApi
import api.TogglApi
import api.models.LogWorkInput
import io.ktor.client.plugins.*
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.*
import kotlinx.html.*
import kotlinx.html.dom.append
import kotlinx.html.dom.create
import kotlinx.html.js.tr
import org.w3c.dom.*
import popup.models.WorkLog
import utils.extensions.*
import utils.resolveJiraUrl
import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.dom.addClass
import kotlinx.dom.removeClass
import kotlin.js.Date
import kotlin.math.*

class Popup {

    private val startPicker by lazy { document.getElementById("start-picker") as HTMLInputElement }
    private val endPicker by lazy { document.getElementById("end-picker") as HTMLInputElement }
    private val submit by lazy { document.getElementById("submit") as HTMLButtonElement }
    private val checkAll by lazy { document.getElementById("check-all") as HTMLInputElement }
    private val searchBox by lazy { document.querySelector("#search-box input") as HTMLInputElement }
    private val searchBoxIcon by lazy { document.querySelector("#search-box i") as HTMLElement }

    private lateinit var settings: Preferences

    private val myEmailAddresses = hashMapOf<String, String>() // jira url to mail
    private var loadJob: Job? = null
    private var renderJob: Job? = null
    private var submitting = false
    private val logs = mutableListOf<WorkLog>()
    private var issuesCheckboxes: List<Element>? = null

    fun main() {
        (document.getElementById("diagnostics") as HTMLButtonElement).onclick = { Diagnostics.download() }
        GlobalScope.launch {
            settings = try {
                Diagnostics.request("load settings") { initializeApis() }
            } catch (e: dynamic) {
                showError(readError("load settings", e))
                return@launch
            }
            val lastStart = localStorage.getItem("jiggl.last-date")
            val startDate = if (settings.jumpToToday || lastStart.isNullOrEmpty()) Date() else Date(lastStart)
            startPicker.valueAsDate = startDate

            val lastEnd = localStorage.getItem("jiggl.last-end-date")
            val endDate = if (settings.jumpToToday || lastEnd.isNullOrEmpty()) {
                Date(Date.now() + (3600 * 24 * 1000))
            } else {
                Date(lastEnd)
            }
            endPicker.valueAsDate = endDate

            startPicker.onchange = {
                fetchEntries()
            }
            endPicker.onchange = startPicker.onchange
            // Make clicking the input open the native date picker where supported
            startPicker.onclick = { openDatePicker(startPicker) }
            endPicker.onclick = { openDatePicker(endPicker) }
            submit.onclick = {
                submitEntries()
            }

            checkAll.onchange = {
                checkAll(checkAll.checked)
            }

            searchBox.onchange = {
                filterEntries(searchBox.value)
            }
            searchBoxIcon.onclick = searchBox.onchange

            setUserData()
            fetchEntries()
        }
    }

    private fun openDatePicker(input: HTMLInputElement) {
        try {
            val dyn = input.asDynamic()
            if (dyn.showPicker != undefined) {
                dyn.showPicker()
                return
            }
        } catch (_: dynamic) { }
        // Fallback: focus then click to trigger native picker
        input.focus()
        input.click()
    }

    private suspend fun setUserData() {
        val statusDiv = document.getElementById("jira-status") as HTMLDivElement
        val urls = (listOf(settings.jiraUrl) + settings.jiraServers.map { it.second }).distinct()
        coroutineScope {
            urls.forEachIndexed { index, jiraUrl ->
                val row = document.createElement("div")
                statusDiv.appendChild(row)
                launch {
                    val account = try {
                        val user = Diagnostics.request("Jira account ${index + 1}") { JiraApi.getUserData(jiraUrl, it) }
                        myEmailAddresses[jiraUrl] = user.emailAddress
                        "${user.displayName} (${user.emailAddress})"
                    } catch (e: dynamic) {
                        readError("load Jira account", e)
                    }
                    row.append {
                        span(classes = "jira-host") { text(jiraUrl.toHost()) }
                        span { text(" $account") }
                    }
                }
            }
        }
    }

    private fun showError(message: String) {
        document.getElementById("error")?.apply {
            textContent = message
            addClass("error")
        }
    }

    private fun readError(action: String, e: dynamic): String = when (e) {
        is TimeoutCancellationException -> "Could not $action within 30 seconds."
        is ResponseException -> "Could not $action (HTTP ${e.response.status.value})."
        else -> "Could not $action."
    }

    private fun fetchEntries() {
        loadJob?.cancel()
        renderJob?.cancel()
        submit.disabled = true
        logs.clear()
        document.getElementById("toggl-entries")?.textContent = ""
        issuesCheckboxes = null
        val startDate = startPicker.valueAsDate as? Date ?: return
        var endDate = endPicker.valueAsDate as? Date ?: return
        localStorage.setItem("jiggl.last-date", startDate.toISOString())
        localStorage.setItem("jiggl.last-end-date", endDate.toISOString())
        document.getElementById("error")?.apply {
            textContent = ""
            removeClass("error")
        }

        // to get also the end date from Toggl
        endDate = endDate.addDays(1)

        loadJob = GlobalScope.launch {
            // Toggl returns entries in UTC timezone so we need to filter them to match user`s timezone.
            val entries = try {
                Diagnostics.request("Toggl entries") { TogglApi.getTimeEntries(startDate, endDate, it) }
            } catch (e: dynamic) {
                if (isActive) showError(readError("load Toggl entries", e))
                return@launch
            }
            entries.filter { it.start.isBefore(endDate) && !it.start.isBefore(startDate) }.reversed().forEach { entry ->
                val tmpLog = WorkLog.fromTemplate(entry.description, settings.togglTemplate)

                var log = logs.find {
                    when (settings.mergeEntriesBy) {
                        "issue-and-date" -> {
                            it.issue.isNotEmpty() && it.issue == tmpLog?.issue.orEmpty() && it.dateKey == entry.start.toDateString()
                        }
                        "issue-and-date-and-desc" -> {
                            it.issue == tmpLog?.issue.orEmpty() && it.dateKey == entry.start.toDateString() && it.description == tmpLog?.description ?: entry.description
                        }
                        else -> {
                            it.issue.isNotEmpty() && it.issue == tmpLog?.issue.orEmpty()
                        }
                    }
                }

                if (log != null && settings.mergeEntriesBy != "no-merge") {
                    log.timeSpentInt += entry.duration
                    log.timeSpent =
                        if (log.timeSpentInt > 0) log.timeSpentInt.toString().toHH_MM() else "still running..."
                } else {
                    log = WorkLog(
                        id = entry.id,
                        issue = tmpLog?.issue.orEmpty(),
                        description = tmpLog?.description ?: entry.description,
                        submit = entry.duration > 0,
                        timeSpentInt = if (entry.duration > 0) entry.duration else 0,
                        timeSpent = if (entry.duration > 0) entry.duration.toString().toHH_MM() else "still running...",
                        comment = tmpLog?.description ?: entry.description,
                        started = entry.start,
                        dateKey = entry.start.toDateString(),
                    )
                    logs.add(log)
                }
            }

            if (settings.roundType != "no-round") {
                val roundDelegate = { timeSpentInt: Int ->
                    if (settings.roundType == "round-up") {
                        roundUp(timeSpentInt, settings.roundValue)
                    } else {
                        naturalRound(timeSpentInt, settings.roundValue)
                    }
                }

                logs.forEach {
                    it.timeSpentInt = roundDelegate(it.timeSpentInt)
                    it.timeSpent = it.timeSpentInt.toString().toHH_MM()
                }
            }

            if (logs.isEmpty()) renderEntries() else filterEntries(searchBox.value)
        }
    }

    private fun submitEntries() {
        if (submitting) return
        submitting = true
        submit.disabled = true
        val alert = document.getElementById("error")
        alert?.textContent = ""
        alert?.removeClass("error")
        GlobalScope.launch {
            try {
                for (log in logs.toList()) {
                    if (!log.submit || log.hidden) continue
                    val result = document.getElementById("result-${log.id}")
                    val comment = document.getElementById("comment-${log.id}") as? HTMLInputElement
                    result?.textContent = "Pending..."
                    result?.addClass("info")

                    val failure = try {
                        val input = LogWorkInput(
                            comment = comment?.value.let { if (it.isNullOrBlank()) settings.defaultComment else it },
                            timeSpentSeconds = log.timeSpentInt,
                            started = log.started
                        )
                        val status = Diagnostics.request("submit worklog") { attempt ->
                            JiraApi.logWork(getJiraForIssue(log.issue), log.issue, input, attempt).also {
                                attempt.record("HTTP ${it.value}")
                            }
                        }
                        when {
                            status == HttpStatusCode.NotFound -> "Jira could not find this issue (404)."
                            !status.isSuccess() -> "Jira returned ${status.value} ${status.description}."
                            else -> null
                        }
                    } catch (e: TimeoutCancellationException) {
                        "No confirmation after 30 seconds. Check the Jira worklog before retrying."
                    } catch (e: dynamic) {
                        "Could not confirm the worklog. ${e?.message ?: "Request failed."} Check Jira before retrying."
                    }
                    result?.removeClass("info")
                    if (failure != null) {
                        result?.textContent = "See error"
                        alert?.textContent = "${log.issue}: $failure"
                        alert?.addClass("error")
                        break
                    }

                    log.submit = false
                    result?.textContent = "OK"
                    result?.addClass("success")
                    comment?.disabled = true
                    (document.getElementById(log.id.toString()) as? HTMLInputElement)?.apply {
                        checked = false
                        disabled = true
                    }
                }
            } finally {
                submitting = false
                submit.disabled = false
            }
        }
    }

    /**
     * Round duration up to next `minutes`.
     * No rounding will be applied if minutes is zero.
     *
     * Example: round to next quarter:
     *  roundUp(22, 15) = 30 // rounded to the next quarter
     *  roundUp(35, 60) = 60 // round to full hour
     *  roundUp(11, 0) = 11 // ignored rounding
     *
     * @param initialDuration Initial duration in seconds.
     *
     * @returns Rounded duration in seconds.
     */
    private fun roundUp(initialDuration: Int, roundingMinutes: Int): Int {
        val minutesDuration = initialDuration / 60
        return if (minutesDuration == 0 || roundingMinutes == 0) {
            initialDuration
        } else {
            val roundedDuration = ceil(minutesDuration / roundingMinutes.toFloat()) * roundingMinutes
            (roundedDuration * 60).toInt()
        }
    }

    /**
     * Naturally round duration by rounding_minutes.
     * No rounding will be applied if minutes is zero.
     *
     * @param initialDuration Initial duration in seconds.
     */
    private fun naturalRound(initialDuration: Int, roundingMinutes: Int): Int {
        val minutesDuration = initialDuration / 60
        return if (minutesDuration == 0 || roundingMinutes == 0) {
            initialDuration
        } else {
            val roundedDuration = (minutesDuration / roundingMinutes.toFloat()).roundToInt() * roundingMinutes
            if (roundedDuration == 0) roundingMinutes * 60 else roundedDuration * 60
        }
    }

    /**
     * TODO
     */
    private fun smartRound() {

    }

    private suspend fun renderEntries() = coroutineScope {
        submit.disabled = true
        val table = document.create.tbody()

        logs.forEach {
            if (!it.hidden) {
                table.append.tr {
                    td {
                        if (it.timeSpentInt > 0) {
                            input {
                                type = InputType.checkBox
                                checked = true
                                id = it.id.toString()
                                classes = setOf("issue-checkbox")
                            }
                        }
                    }
                    td {
                        val jiraUrl = getJiraForIssue(it.issue)
                        a {
                            href = "$jiraUrl/browse/${it.issue}"
                            target = "_blank"
                            text(it.issue)
                        }
                        if (showJiraHosts && it.issue.isNotEmpty()) {
                            div(classes = "jira-host") { text(jiraUrl.toHost()) }
                        }
                    }
                    td {
                        text(it.description.ellipsize(35))
                    }
                    td {
                        text(it.started.toDDMM())
                    }
                    if (it.timeSpentInt > 0) {
                        td {
                            text(it.timeSpent)
                        }
                        td {
                            input {
                                type = InputType.text
                                value = it.comment
                                id = "comment-${it.id}"
                            }
                        }
                        td { id = "result-${it.id}" }
                    } else {
                        td {
                            colSpan = "3"
                            style = "text-align:center;"
                            text("still running...")
                        }
                    }
                }
            }
        }

        val totalTime = logs.fold(0, { acc, log -> acc + log.timeSpentInt })
        table.append.tr {
            td(); td(); td()
            td { b { text("TOTAL") } }
            td { text(totalTime.toString().toHHMM()) }
        }

        document.getElementById("toggl-entries")?.innerHTML = table.innerHTML

        issuesCheckboxes = document.getElementsByClassName("issue-checkbox").asList().apply {
            forEach {
                (it as HTMLInputElement).onchange = { _ ->
                    onIssueCheckChanged(it)
                }
            }
        }

        val jobs: MutableList<Job> = mutableListOf()
        logs.forEach { log ->
            val resultCell = (document.getElementById("result-${log.id}") as? HTMLElement)
            resultCell?.classList?.add("loading")
            if (!log.hidden) {
                val job = launch {
                    val jiraUrl = getJiraForIssue(log.issue)
                    try {
                        val existing = Diagnostics.request("check Jira worklogs") { JiraApi.getWorklog(jiraUrl, log.issue, it) }
                        val myEmail = myEmailAddresses[jiraUrl]
                        existing.worklogs.forEach { worklog ->
                            if (myEmail != null && myEmail == worklog.author.emailAddress) {
                                val diff = abs(floor(worklog.timeSpentSeconds / 60f) - floor(log.timeSpentInt / 60f))
                                if (worklog.started.toDDMMYY() == log.started.toDDMMYY() && diff == 0f && worklog.comment == log.comment) {
                                    (document.getElementById("result-${log.id}") as HTMLElement).apply {
                                        textContent = "OK"
                                        classList.add("success")
                                        classList.remove("info")
                                        classList.remove("loading")
                                    }
                                    (document.getElementById(log.id.toString()) as HTMLInputElement).apply {
                                        checked = false
                                        disabled = true
                                    }
                                    (document.getElementById("comment-${log.id}") as HTMLInputElement).apply {
                                        disabled = true
                                    }
                                    log.submit = false
                                }
                            }
                        }
                    } catch (e: dynamic) {
                        if (isActive) {
                            resultCell?.textContent = "Unchecked"
                            if (e is ResponseException && e.response.status == HttpStatusCode.NotFound) {
                                resultCell?.parentElement?.classList?.add("red")
                            }
                            showError(readError("check existing worklogs for ${log.issue}", e))
                        }
                    }
                }
                job.invokeOnCompletion {
                    resultCell?.classList?.remove("loading")
                }
                jobs.add(job)
            }
        }
        jobs.joinAll()
        submit.disabled = submitting || logs.isEmpty()
    }

    private fun onIssueCheckChanged(element: HTMLInputElement) {
        logs.find { l -> element.id == l.id.toString() }
            ?.apply {
                submit = element.checked
            }
    }

    private fun checkAll(check: Boolean) {
        issuesCheckboxes?.forEach {
            if (!(it as HTMLInputElement).disabled) {
                it.checked = check
                onIssueCheckChanged(it)
            }
        }
    }

    private fun filterEntries(input: String) {
        val regex = input.toRegex(RegexOption.IGNORE_CASE)
        logs.forEach {
            it.hidden = !regex.containsMatchIn(it.issue)
        }

        renderJob?.cancel()
        if (logs.isEmpty()) return
        renderJob = GlobalScope.launch {
            renderEntries()
        }
    }

    private fun getJiraForIssue(issue: String): String =
        resolveJiraUrl(issue, settings.jiraServers, settings.jiraUrl)

    /** Show the target host per issue only when logs can go to more than one server. */
    private val showJiraHosts: Boolean
        get() = settings.jiraServers.any { it.second != settings.jiraUrl }

    private fun String.toHost(): String =
        removePrefix("https://").removePrefix("http://").substringBefore('/')
}
