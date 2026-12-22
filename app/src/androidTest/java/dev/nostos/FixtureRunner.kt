package dev.nostos

import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import dev.nostos.core.uid
import dev.nostos.data.History
import dev.nostos.voice.AudioDevice
import dev.nostos.voice.VoiceDevice
import okhttp3.HttpUrl
import org.json.JSONObject
import org.junit.rules.ExternalResource

typealias FixtureLookup = suspend (HttpUrl, JSONObject?) -> JSONObject

/** Never load existing conversations, endpoint addresses or credentials in UI tests. */
class FixtureApplication : Nostos() {
    private val stores = mutableMapOf<String, History>()
    @Volatile private var active: Workspace? = null
    override val workspace get() = active ?: prepare()

    @Synchronized
    fun prepare(seed: (History) -> Unit = {}, sound: (() -> VoiceDevice)? = null, lookup: FixtureLookup? = null): Workspace {
        val name = "fixture-${uid()}.db"
        val db = History(this, name)
        stores[name] = db
        seed(db)
        return Workspace(this, db, sound ?: { AudioDevice(this) }, lookupRequest = lookup).also { active = it }
    }

    fun cleanUp() {
        for ((name, store) in stores) {
            store.close()
            deleteDatabase(name)
            noBackupFilesDir.resolve("speech-$name").deleteRecursively()
        }
        stores.clear()
    }
}

/** Place this outside the activity rule so rotations and overlay launches share only this test's state. */
class FixtureState(
    private val sound: (() -> VoiceDevice)? = null,
    private val lookup: FixtureLookup? = null,
    private val seed: (History) -> Unit = {},
) : ExternalResource() {
    lateinit var db: History
        private set
    lateinit var w: Workspace
        private set
    override fun before() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FixtureApplication
        w = app.prepare({ db = it; seed(it) }, sound, lookup)
    }
}

class FixtureRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application =
        super.newApplication(cl, FixtureApplication::class.java.name, context)

    // Android may terminate the instrumentation process without calling onDestroy.
    // Close only stores created by this invocation, before handing its result to Android.
    override fun finish(resultCode: Int, results: Bundle?) {
        try {
            (targetContext.applicationContext as? FixtureApplication)?.cleanUp()
        } finally {
            super.finish(resultCode, results)
        }
    }
}
