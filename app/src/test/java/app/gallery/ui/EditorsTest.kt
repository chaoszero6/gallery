package app.gallery.ui

import app.gallery.ui.actions.Editors
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class EditorsTest {
    @Test fun `Samsung's editor comes first and others are left to the chooser`() {
        val installed = listOf("com.google.android.apps.photos", "com.samsung.app.newtrim", "com.sec.android.app.vepreload")
        assertThat(Editors.samsungFirst(installed, isVideo = true)).containsExactly("com.sec.android.app.vepreload", "com.samsung.app.newtrim").inOrder()
        assertThat(Editors.samsungFirst(listOf("com.google.android.apps.photos"), isVideo = false)).isEmpty()
    }
}
