package app.family.igguard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScoresMethodLabelTest {
    @Test fun theChooserRecommendsManualUploadOnly() {
        assertTrue(UiSupport.english { ScoresUi.chooserLabel(ScoresMethod.UPLOAD) }.contains("recommended"))
        assertTrue(ScoresUi.chooserLabel(ScoresMethod.UPLOAD).contains("建議"))
        assertFalse(ScoresUi.chooserLabel(ScoresMethod.CAPTURE).contains("建議"))
        assertFalse("status lines keep the plain name", ScoresUi.methodName(ScoresMethod.UPLOAD).contains("建議"))
    }
}
