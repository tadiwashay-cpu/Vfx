package com.vvfx

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ActivityScenario
import com.vvfx.core.model.AnimatableProperty
import com.vvfx.core.model.Bookmark
import com.vvfx.core.model.Canvas as FrameCanvas
import com.vvfx.core.model.Effect
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.EffectType
import com.vvfx.core.model.Ids
import com.vvfx.core.model.Keyframe
import com.vvfx.core.model.Layer
import com.vvfx.core.model.LayerType
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.NullClip
import com.vvfx.core.model.Project
import com.vvfx.core.model.ProjectRepository
import com.vvfx.core.model.TextClip
import com.vvfx.feature.editor.EditorActivity
import com.vvfx.home.HomeActivity
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.os.Looper
import java.io.File

/**
 * Renders the real screens to PNGs for design review: home, and the editor with its tool bar and
 * panels. Runs only when VVFX_SHOTS names an output folder; normal test runs skip it.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = HiltTestApplication::class, sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
class ScreenshotTest {
    @get:Rule val hilt = HiltAndroidRule(this)

    @javax.inject.Inject lateinit var repository: ProjectRepository

    private val out: File? = System.getenv("VVFX_SHOTS")?.let(::File)

    @Before
    fun setUp() {
        assumeTrue("Set VVFX_SHOTS to render screenshots", out != null)
        hilt.inject()
        out!!.mkdirs()
    }

    private fun sample(name: String, canvas: FrameCanvas = FrameCanvas.PORTRAIT_9_16): Project {
        val main = MediaClip(
            id = Ids.new(), uri = "file:///missing/beach.mp4", name = "beach_run.mp4",
            startUs = 0, sourceDurationUs = 6_000_000,
            effects = listOf(
                Effect("e1", EffectType.V_SHAKE).withProperty(
                    "amplitude",
                    AnimatableProperty(2f, listOf(Keyframe(0, 2f), Keyframe(600_000, 0.3f))),
                ),
                Effect("e2", EffectType.GLOW),
            ),
        )
        val second = MediaClip(id = Ids.new(), uri = "file:///missing/city.mp4", name = "city_night.mp4", startUs = 6_000_000, sourceDurationUs = 4_000_000)
        return Project(
            id = Ids.new(), name = name, canvas = canvas, createdAt = 1, updatedAt = System.currentTimeMillis(),
            layers = listOf(
                Layer(Ids.new(), "Title", LayerType.TEXT, clips = listOf(TextClip(Ids.new(), 500_000, 3_000_000, text = "SUMMER"))),
                Layer(Ids.new(), "Shake", LayerType.EFFECT, clips = listOf(EffectClip(Ids.new(), 0, 1_200_000, name = "Preset"))),
                Layer(Ids.new(), "Null 1", LayerType.NULL, clips = listOf(NullClip(Ids.new(), 0, 10_000_000))),
                Layer(Ids.new(), "Main", LayerType.VIDEO, clips = listOf(main, second), isMain = true),
            ),
            bookmarks = listOf(Bookmark(Ids.new(), 2_000_000, "Drop")),
        )
    }

    private fun idle() {
        repeat(5) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(40)
        }
    }

    private fun shot(activity: Activity, name: String) {
        idle()
        val root: View = activity.window.decorView
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun click(activity: Activity, description: String) {
        val found = ArrayList<View>()
        activity.window.decorView.findViewsWithText(found, description, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        found.firstOrNull { it.isShown }?.performClick() ?: error("No view described as $description")
        idle()
    }

    @Test
    fun home() {
        runBlocking {
            repository.save(sample("Beach cut"))
            repository.save(sample("Night drive", FrameCanvas.LANDSCAPE_16_9))
            repository.save(sample("Shake test"))
        }
        ActivityScenario.launch(HomeActivity::class.java).onActivity { shot(it, "home") }
    }

    @Test
    fun homeEmpty() {
        ActivityScenario.launch(HomeActivity::class.java).onActivity { shot(it, "home-empty") }
    }

    @Test
    fun editor() {
        val p = sample("Beach cut")
        runBlocking { repository.save(p) }
        val intent = EditorActivity.intent(androidx.test.core.app.ApplicationProvider.getApplicationContext(), p.id)
        ActivityScenario.launch<EditorActivity>(intent).onActivity { a ->
            shot(a, "editor")
            click(a, "Effects")
            shot(a, "editor-effects")
            click(a, "Done")
            click(a, "Color")
            shot(a, "editor-color")
            click(a, "Done")
            click(a, "Audio")
            shot(a, "editor-audio")
        }
    }
}
