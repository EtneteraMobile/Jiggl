import api.JiraApi
import api.TogglApi
import background.Background
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import options.Options
import popup.Popup

fun main() = App().run()

class App {

    fun run() {
        val path = js("self.location.pathname") as String
        if (path == "/html/popup.html") {
            Popup().main()
            return
        }
        GlobalScope.launch(Dispatchers.Main) {
            initializeApis()

            when (path) {
                "/_generated_background_page.html" -> Background().main()
                "/html/options.html" -> Options().main()
            }
        }
    }
}

suspend fun initializeApis(): Preferences {
    val prefs = AppPreferences.getPreferences()
    JiraApi.init(prefs.jiraUrl)
    TogglApi.init(prefs.togglApiToken)
    return prefs
}
