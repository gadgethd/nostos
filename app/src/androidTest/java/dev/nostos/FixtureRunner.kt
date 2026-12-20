package dev.nostos

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import dev.nostos.core.uid
import dev.nostos.data.History

/** Never load existing conversations, endpoint addresses or credentials in UI tests. */
class FixtureApplication : Nostos() {
    private val name = "fixture-${uid()}.db"
    override val workspace by lazy { Workspace(this, History(this, name)) }
    fun cleanUp() { deleteDatabase(name) }
}

class FixtureRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application =
        super.newApplication(cl, FixtureApplication::class.java.name, context)

    override fun onDestroy() {
        (targetContext.applicationContext as? FixtureApplication)?.cleanUp()
        super.onDestroy()
    }
}
