package app.family.igguard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LauncherIconTest {
    @Test fun theAppHasItsOwnIcon() {
        val ctx = RuntimeEnvironment.getApplication()
        val icon = ctx.packageManager.getApplicationInfo(ctx.packageName, 0).icon
        assertNotEquals("the system's stand-in icon", 0, icon)
        assertEquals("ic_launcher", ctx.resources.getResourceEntryName(icon))
        assertNotNull(ctx.getDrawable(icon))
    }
}
