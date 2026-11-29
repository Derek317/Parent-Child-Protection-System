package app.family.igguard

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TeenHelpTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        ctx.deleteDatabase("family_evidence.db"); LocalVault.preferences(ctx).edit().clear().commit()
        ctx.getSharedPreferences("ig_guard_scores_consent", Context.MODE_PRIVATE).edit().clear().commit()
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "child")
    }

    @Test fun theOverviewOpensAHelpPageWithOnly999And18222() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "overview")
            UiSupport.all(c.get().window.decorView).single { it.tag == "help_overview_row" }.performClick()
            val view = c.get().window.decorView
            val lines = UiSupport.all(view).filter { it.tag == "help_line" }
            assertEquals(5, lines.size)
            val text = UiSupport.everything(view).joinToString("\n")
            assertTrue(text.contains("999")); assertTrue(text.contains("18222"))
            assertEquals(listOf("999", "18222"), Regex("[0-9]{3,}").findAll(text).map { it.value }.distinct().toList())
            assertEquals(listOf("18222"), Regex("[0-9]{4,}").findAll(text).map { it.value }.distinct().toList())
            for (needle in listOf("block and report", "封鎖並舉報", "do not pay", "can be wrong", "可能出錯")) assertTrue(needle, text.contains(needle))
        } finally { c.pause().stop().destroy() }
    }
}
