package com.posthog.android.replay

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.TransitionDrawable
import android.graphics.drawable.VectorDrawable
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.Animation
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.PostHog
import com.posthog.PostHogBeforeSend
import com.posthog.PostHogEncryption
import com.posthog.PostHogEvent
import com.posthog.PostHogEventName
import com.posthog.PostHogFake
import com.posthog.PostHogIntegration
import com.posthog.PostHogInterface
import com.posthog.PostHogMaskCapturedNetworkRequest
import com.posthog.PostHogOkHttpInterceptor
import com.posthog.android.FakeLifecycle
import com.posthog.android.PROJECT_TOKEN
import com.posthog.android.PostHogAndroidConfig
import com.posthog.android.createPostHogFake
import com.posthog.android.internal.MainHandler
import com.posthog.android.internal.PostHogLifecycleObserverIntegration
import com.posthog.android.internal.webpBase64
import com.posthog.android.replay.PostHogMaskModifier.postHogMask
import com.posthog.android.replay.PostHogMaskModifier.postHogUnmask
import com.posthog.android.replay.internal.DialogSceneFixture
import com.posthog.android.replay.internal.NextDrawListener
import com.posthog.android.replay.internal.PixelCopyBitmapBuffer
import com.posthog.android.replay.internal.ViewTreeSnapshotStatus
import com.posthog.android.replay.internal.WindowDrawState
import com.posthog.internal.EndpointSpec
import com.posthog.internal.PostHogApi
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogDeviceDateProvider
import com.posthog.internal.PostHogLogger
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogNetworkStatus
import com.posthog.internal.PostHogOnRemoteConfigLoaded
import com.posthog.internal.PostHogQueue
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.PostHogRemoteConfig
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.PostHogThreadFactory
import com.posthog.internal.replay.PostHogReplayNetworkMirrorState
import com.posthog.internal.replay.PostHogWrapperNetworkStartState
import com.posthog.internal.replay.RREvent
import com.posthog.internal.replay.RREventType
import com.posthog.internal.replay.RRFullSnapshotEvent
import com.posthog.internal.replay.RRIncrementalMouseInteractionData
import com.posthog.internal.replay.RRIncrementalMouseInteractionEvent
import com.posthog.internal.replay.RRIncrementalMutationData
import com.posthog.internal.replay.RRMetaEvent
import com.posthog.internal.replay.RRMouseInteraction
import com.posthog.internal.replay.RRPluginEvent
import com.posthog.internal.replay.RRWireframe
import com.posthog.internal.replay.capture
import curtains.Curtains
import curtains.DispatchState
import curtains.OnRootViewsChangedListener
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLegacyBitmap
import org.robolectric.shadows.ShadowPixelCopy
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.time.Duration
import java.util.Collections
import java.util.Date
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.jvm.functions.Function0
import kotlin.math.ceil
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(sdk = [26]) // PostHogReplayIntegration.isSupported() requires API >= O.
internal class PostHogReplayIntegrationTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    private val context = mock<Context>()
    private val replayExecutors = mutableListOf<ExecutorService>()
    private val activityControllers = mutableListOf<ActivityController<Activity>>()

    private class FakeQueue : PostHogQueueInterface<PostHogEvent> {
        override val size: Int = 0

        override fun add(record: PostHogEvent) {
        }

        override fun flush() {
        }

        override fun start() {
        }

        override fun stop() {
        }

        override fun clear() {
        }
    }

    private class NoOpBufferDelegate : PostHogReplayBufferDelegate {
        override val isBuffering: Boolean = true
        override val isActive: Boolean = true

        override fun onReplayBufferSnapshot(replayQueue: PostHogReplayQueue) {
        }
    }

    private class RecordingLogger : PostHogLogger {
        private val latch = CountDownLatch(1)

        @Volatile
        var migrationThreadName: String? = null
            private set

        override fun log(message: String) {
            if (message.startsWith("Replay buffer migration skipped") || message.startsWith("Migrated")) {
                migrationThreadName = Thread.currentThread().name
                latch.countDown()
            }
        }

        override fun isEnabled(): Boolean = true

        fun awaitMigration(): Boolean = latch.await(2, TimeUnit.SECONDS)
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `screenshot capture reads view geometry and masks on main`() {
        for (mode in listOf("legacy", "verified")) {
            val (fx, fake) = screenshotFixture(mode == "verified")
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val reads = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())

            fun record(name: String) {
                reads.add(name to (Looper.myLooper() == Looper.getMainLooper()))
            }
            val root =
                object : FrameLayout(activity) {
                    override fun getGlobalVisibleRect(
                        rect: Rect,
                        point: Point?,
                    ): Boolean {
                        record("root visibility")
                        return super.getGlobalVisibleRect(rect, point)
                    }

                    override fun getLocationOnScreen(location: IntArray) {
                        record("root position")
                        super.getLocationOnScreen(location)
                    }
                }
            val child =
                object : TextView(activity) {
                    override fun getGlobalVisibleRect(
                        rect: Rect,
                        point: Point?,
                    ): Boolean {
                        record("child mask or visibility")
                        return super.getGlobalVisibleRect(rect, point)
                    }

                    override fun getLocationOnScreen(location: IntArray) {
                        record("child position")
                        super.getLocationOnScreen(location)
                    }
                }.apply {
                    text = "sensitive"
                    tag = "ph-no-capture"
                }
            root.addView(child)
            activity.setContentView(root)
            shadowOf(Looper.getMainLooper()).idle()
            makeWindowVisible(activity.window.decorView)
            root.layout(0, 0, 100, 100)
            child.layout(0, 0, 100, 20)
            fx.sut.decorViews[root] = ViewTreeSnapshotStatus(mock<NextDrawListener>())
            reads.clear()
            try {
                val future =
                    createReplayExecutor().submit(
                        Callable { fx.sut.captureSnapshot(WeakReference(root), WeakReference(activity.window)) },
                    )
                assertTrue(awaitDraining(future, 4000), mode)
                assertTrue(fake.captures > 0, mode)
                assertTrue(reads.any { it.first == "root position" }, mode)
                assertTrue(reads.any { it.first == "child mask or visibility" }, mode)
                assertTrue(reads.all { it.second }, "$mode read geometry off main: $reads")
            } finally {
                fx.sut.uninstall()
            }
        }
    }

    @Test
    fun `password inputs stay masked with text masking off, whatever their class or flags`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val config = PostHogAndroidConfig(PROJECT_TOKEN).apply { sessionReplayConfig.maskAllTextInputs = false }
        val sut = PostHogReplayIntegration(activity, config, MainHandler())

        fun ruleFor(type: Int) =
            with(sut) {
                EditText(activity).apply {
                    inputType = type
                    setText("1234")
                }.maskRule()
            }

        val text = InputType.TYPE_CLASS_TEXT
        val number = InputType.TYPE_CLASS_NUMBER
        val noSuggestions = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        listOf(
            text or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            text or InputType.TYPE_TEXT_VARIATION_PASSWORD or noSuggestions,
            text or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or noSuggestions,
            text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            number or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            text or InputType.TYPE_TEXT_VARIATION_URI,
        ).forEach {
            assertEquals(PostHogReplayIntegration.MaskRule.MASK_TEXT, ruleFor(it), "inputType 0x${it.toString(16)}")
        }
        listOf(
            number,
        ).forEach {
            assertEquals(PostHogReplayIntegration.MaskRule.NONE, ruleFor(it), "inputType 0x${it.toString(16)}")
        }
    }

    @Test
    fun `fields tagged as personal data stay masked with text masking off`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val config = PostHogAndroidConfig(PROJECT_TOKEN).apply { sessionReplayConfig.maskAllTextInputs = false }
        val sut = PostHogReplayIntegration(activity, config, MainHandler())

        fun ruleFor(
            type: Int,
            vararg hints: String,
            setUp: EditText.() -> Unit = {},
        ) = with(sut) {
            EditText(activity).apply {
                inputType = type
                if (hints.isNotEmpty()) setAutofillHints(*hints)
                setText("1234")
                setUp()
            }.maskRule()
        }

        val text = InputType.TYPE_CLASS_TEXT
        val number = InputType.TYPE_CLASS_NUMBER
        val noSuggestions = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        listOf(
            text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            text or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS or noSuggestions,
            text or InputType.TYPE_TEXT_VARIATION_PERSON_NAME,
            text or InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS,
            text or InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_CLASS_PHONE,
        ).forEach {
            assertEquals(PostHogReplayIntegration.MaskRule.MASK_TEXT, ruleFor(it), "inputType 0x${it.toString(16)}")
        }
        listOf(
            View.AUTOFILL_HINT_CREDIT_CARD_NUMBER,
            View.AUTOFILL_HINT_CREDIT_CARD_SECURITY_CODE,
            View.AUTOFILL_HINT_EMAIL_ADDRESS,
            View.AUTOFILL_HINT_PHONE,
            View.AUTOFILL_HINT_POSTAL_ADDRESS,
            View.AUTOFILL_HINT_NAME,
            View.AUTOFILL_HINT_USERNAME,
            // androidx.autofill HintConstants, which are plain strings
            "smsOTPCode",
            "smsOTPCode3",
            "newPassword",
            "personGivenName",
            "birthDateFull",
            "CREDITCARDNUMBER",
            // added in androidx.autofill 1.2.0 and 1.3.0
            "emailOTPCode",
            "2faAppOTPCode",
            "wifiPassword",
            "aptNumber",
            "dependentLocality",
            "giftCardNumber",
            "giftCardPIN",
            "upiVirtualPaymentAddress",
        ).forEach {
            assertEquals(PostHogReplayIntegration.MaskRule.MASK_TEXT, ruleFor(number, it), "autofill hint $it")
        }
        assertEquals(
            PostHogReplayIntegration.MaskRule.MASK_TEXT,
            ruleFor(text, "notApplicable", View.AUTOFILL_HINT_CREDIT_CARD_NUMBER),
            "one sensitive hint among others",
        )

        listOf(
            text,
            number,
            text or InputType.TYPE_TEXT_VARIATION_FILTER,
            InputType.TYPE_CLASS_DATETIME,
        ).forEach {
            assertEquals(PostHogReplayIntegration.MaskRule.NONE, ruleFor(it), "inputType 0x${it.toString(16)}")
        }
        assertEquals(PostHogReplayIntegration.MaskRule.NONE, ruleFor(text, "notApplicable"), "autofill hint notApplicable")
        assertEquals(PostHogReplayIntegration.MaskRule.NONE, ruleFor(text, "promoCode"), "autofill hint promoCode")

        // an explicit unmask still wins
        assertEquals(
            PostHogReplayIntegration.MaskRule.NONE,
            ruleFor(InputType.TYPE_CLASS_PHONE) { tag = "ph-no-mask" },
            "unmasked phone field",
        )
        assertEquals(
            PostHogReplayIntegration.MaskRule.NONE,
            ruleFor(number, View.AUTOFILL_HINT_CREDIT_CARD_NUMBER) { tag = "ph-no-mask" },
            "unmasked card field",
        )

        // Empty sensitive fields are masked too, as on iOS: autofill can fill them after the rects are measured.
        val empty: EditText.() -> Unit = { setText("") }
        assertEquals(
            PostHogReplayIntegration.MaskRule.MASK_TEXT,
            ruleFor(InputType.TYPE_CLASS_PHONE, setUp = empty),
            "empty phone field",
        )
        assertEquals(
            PostHogReplayIntegration.MaskRule.MASK_TEXT,
            ruleFor(number, View.AUTOFILL_HINT_CREDIT_CARD_NUMBER, setUp = empty),
            "empty card field",
        )
        assertEquals(PostHogReplayIntegration.MaskRule.NONE, ruleFor(text, setUp = empty), "empty plain field")
        assertEquals(
            PostHogReplayIntegration.MaskRule.NONE,
            ruleFor(InputType.TYPE_CLASS_PHONE) {
                tag = "ph-no-mask"
                setText("")
            },
            "empty unmasked phone field",
        )
    }

    @Test
    fun `spinners tagged as personal data stay masked with text masking off`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val config = PostHogAndroidConfig(PROJECT_TOKEN).apply { sessionReplayConfig.maskAllTextInputs = false }
        val sut = PostHogReplayIntegration(activity, config, MainHandler())

        fun ruleFor(
            vararg hints: String,
            setUp: Spinner.() -> Unit = {},
        ) = with(sut) {
            Spinner(activity).apply {
                if (hints.isNotEmpty()) setAutofillHints(*hints)
                setUp()
            }.maskRule()
        }

        val expiryYear = View.AUTOFILL_HINT_CREDIT_CARD_EXPIRATION_YEAR
        assertEquals(PostHogReplayIntegration.MaskRule.MASK_VIEW, ruleFor(expiryYear), "card expiry spinner")
        assertEquals(PostHogReplayIntegration.MaskRule.NONE, ruleFor(), "plain spinner")
        assertEquals(PostHogReplayIntegration.MaskRule.NONE, ruleFor("promoCode"), "non-sensitive hint spinner")
        assertEquals(
            PostHogReplayIntegration.MaskRule.NONE,
            ruleFor(expiryYear) { tag = "ph-no-mask" },
            "unmasked card expiry spinner",
        )
    }

    // setAutofillHints(nullableHint) compiles without a warning and stores an array holding null.
    @Test
    fun `null autofill hints are skipped without hiding later sensitive hints`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        fun ruleFor(
            maskText: Boolean,
            vararg hints: String?,
        ): PostHogReplayIntegration.MaskRule {
            val config = PostHogAndroidConfig(PROJECT_TOKEN).apply { sessionReplayConfig.maskAllTextInputs = maskText }
            val sut = PostHogReplayIntegration(activity, config, MainHandler())
            return with(sut) {
                EditText(activity).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER
                    setAutofillHints(*hints)
                    setText("1234")
                }.maskRule()
            }
        }

        assertEquals(PostHogReplayIntegration.MaskRule.MASK_TEXT, ruleFor(true, null))
        assertEquals(PostHogReplayIntegration.MaskRule.NONE, ruleFor(false, null))
        assertEquals(
            PostHogReplayIntegration.MaskRule.MASK_TEXT,
            ruleFor(false, null, View.AUTOFILL_HINT_CREDIT_CARD_NUMBER),
        )
    }

    // While the soft keyboard is open in adjustPan mode, the window content is drawn shifted
    // up by ViewRootImpl.mCurScrollY. Masks must follow the shifted pixels.
    @Test
    fun `mask rects follow the window pan applied by the soft keyboard`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val masked = View(activity).apply { tag = "ph-no-capture" }
        root.addView(masked)
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        root.layout(0, 0, 100, 400)
        masked.layout(0, 200, 100, 300)
        val sut = PostHogReplayIntegration(activity, PostHogAndroidConfig(PROJECT_TOKEN), MainHandler())

        fun maskRects() = PostHogReplayIntegration.MaskWalk().also { sut.findMaskableWidgets(root, it) }.rects

        val unpanned = maskRects()
        val viewRootImpl = activity.window.decorView.parent
        viewRootImpl.javaClass.getDeclaredField("mCurScrollY").apply {
            isAccessible = true
            setInt(viewRootImpl, 150)
        }
        val panned = maskRects()

        assertEquals(1, unpanned.size)
        assertEquals(listOf(Rect(unpanned[0]).apply { offset(0, -150) }), panned)
    }

    // An unclipped no-capture container lets its children draw outside its own rect.
    @Test
    fun `a padded text input scrolled past its parent's edge stays masked up to that edge`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val scroller = FrameLayout(activity)
        val input =
            EditText(activity).apply {
                setText("secret")
                setPadding(20, 20, 20, 20)
            }
        scroller.addView(input)
        root.addView(scroller)
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        root.layout(0, 0, 100, 400)
        scroller.layout(0, 100, 100, 200)
        // 30px of the input, including its 20px top padding, is scrolled above the parent.
        input.layout(0, -30, 100, 70)
        val sut = PostHogReplayIntegration(activity, PostHogAndroidConfig(PROJECT_TOKEN), MainHandler())

        val walk = PostHogReplayIntegration.MaskWalk().also { sut.findMaskableWidgets(root, it) }

        val visible = Rect().also { input.getGlobalVisibleRect(it) }
        // The clipped top edge stays at the parent's edge; the unclipped edges drop their padding.
        assertEquals(listOf(Rect(visible.left + 20, visible.top, visible.right - 20, visible.bottom - 20)), walk.rects)
    }

    @Test
    fun `a padded text input inside a scaled parent keeps its full drawn bounds masked`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val scaled =
            FrameLayout(activity).apply {
                scaleX = 2f
                scaleY = 2f
                pivotX = 0f
                pivotY = 0f
            }
        val input =
            EditText(activity).apply {
                setText("secret")
                setPadding(20, 20, 20, 20)
            }
        scaled.addView(input)
        root.addView(scaled)
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        root.layout(0, 0, 400, 400)
        scaled.layout(0, 0, 100, 100)
        input.layout(0, 0, 100, 100)
        val sut = PostHogReplayIntegration(activity, PostHogAndroidConfig(PROJECT_TOKEN), MainHandler())

        val walk = PostHogReplayIntegration.MaskWalk().also { sut.findMaskableWidgets(root, it) }

        // Drawn at twice its layout size; the mask covers all of it rather than a padded 100px box.
        val visible = Rect().also { input.getGlobalVisibleRect(it) }
        assertEquals(200, visible.width())
        assertEquals(listOf(visible), walk.rects)
    }

    @Test
    fun `no-capture container masks descendants that overflow its bounds`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        // getGlobalVisibleRect clips a child to its parent unless the grandparent is unclipped.
        val root = FrameLayout(activity).apply { clipChildren = false }
        val wrapper =
            FrameLayout(activity).apply {
                tag = "ph-no-capture"
                clipChildren = false
                clipToPadding = false
            }
        val text = TextView(activity).apply { text = "secret" }
        val plain = View(activity)
        val compose = FakeAndroidComposeView(activity)
        val unmasked = View(activity).apply { tag = "ph-no-mask" }
        listOf(text, plain, compose, unmasked).forEach { wrapper.addView(it) }
        root.addView(wrapper)
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        root.layout(0, 0, 100, 400)
        wrapper.layout(0, 0, 100, 20)
        text.layout(0, 30, 100, 50)
        plain.layout(0, 60, 100, 80)
        compose.layout(0, 90, 100, 110)
        unmasked.layout(0, 120, 100, 140)
        val sut = PostHogReplayIntegration(activity, PostHogAndroidConfig(PROJECT_TOKEN), MainHandler())

        fun rectOf(view: View) = Rect().also { view.getGlobalVisibleRect(it) }

        val walk = PostHogReplayIntegration.MaskWalk().also { sut.findMaskableWidgets(root, it) }
        assertFalse(walk.poisoned)
        assertEquals(listOf(wrapper, text, plain, compose).map(::rectOf), walk.rects)

        // The verified path re-walks at draw time and compares against the capture's rects.
        val verify = PostHogReplayIntegration.MaskWalk().apply { resetForCompareAgainst(walk.rects) }
        sut.findMaskableWidgets(root, verify)
        assertFalse(verify.isMisaligned())

        // Without the tag only the text keeps its own mask. The fake Compose view is removed
        // because an untagged walk would run a real semantics traversal on it.
        wrapper.removeView(compose)
        wrapper.tag = null
        val untagged = PostHogReplayIntegration.MaskWalk().also { sut.findMaskableWidgets(root, it) }
        assertEquals(listOf(rectOf(text)), untagged.rects)
    }

    @Test
    fun `no-capture tag on a Compose view masks it whole`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val compose = FakeAndroidComposeView(activity).apply { tag = "ph-no-capture" }
        val root = FrameLayout(activity).apply { addView(compose) }
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        root.layout(0, 0, 100, 100)
        compose.layout(0, 0, 100, 20)
        val sut = PostHogReplayIntegration(activity, PostHogAndroidConfig(PROJECT_TOKEN), MainHandler())

        val walk = PostHogReplayIntegration.MaskWalk().also { sut.findMaskableWidgets(root, it) }

        assertFalse(walk.poisoned)
        assertEquals(listOf(Rect().also { compose.getGlobalVisibleRect(it) }), walk.rects)
    }

    @Test
    fun `timed out view collection does not run later or emit a snapshot`() {
        val h = screenshotCaptureHarness()
        var reads = 0
        h.hookLayout.onWalkTouch = { reads++ }
        try {
            val future =
                createReplayExecutor().submit(
                    Callable { h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)) },
                )
            assertFalse(future.get(2, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, reads)
            assertEquals(0, h.fake.captures)
            assertEquals(null, h.status.drawState.beginDrawSample())
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `busy main thread during post-copy mask collection drops the frame`() {
        for (verified in listOf(false, true)) {
            val h = screenshotCaptureHarness(verified)
            val copyRequested = CountDownLatch(1)
            var walkTouches = 0
            DrawSequenceShadowPixelCopy.onRequest = { copyRequested.countDown() }
            try {
                val future =
                    createReplayExecutor().submit(
                        Callable { h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)) },
                    )
                // Serve the pre-copy hops, then stall main so the post-copy collection times out.
                assertTrue(awaitDraining(copyRequested, 2000), "verified=$verified")
                h.hookLayout.onWalkTouch = { walkTouches++ }
                assertFalse(future.get(3, TimeUnit.SECONDS), "verified=$verified")
                // The PixelCopy callback releases the capture gate only after its own hop gave up.
                val deadline = System.currentTimeMillis() + 3000
                var callbackFinished = false
                while (!callbackFinished && System.currentTimeMillis() < deadline) {
                    callbackFinished = h.status.drawState.tryScheduleCapture()
                    if (!callbackFinished) Thread.sleep(10)
                }
                assertTrue(callbackFinished, "verified=$verified")
                h.status.drawState.finishScheduledCapture()

                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, walkTouches, "verified=$verified")
                assertEquals(0, h.fake.captures, "verified=$verified")
            } finally {
                DrawSequenceShadowPixelCopy.onRequest = null
                h.fx.sut.uninstall()
            }
        }
    }

    @BeforeTest
    fun `set up`() {
        PostHogSessionManager.isReactNative = false
        PostHogSessionManager.setAppInBackground(false)
        PostHogSessionManager.endSession()
    }

    @AfterTest
    fun `tear down`() {
        activityControllers.asReversed().forEach { it.pause().stop().destroy() }
        activityControllers.clear()
        // Flush listener removals posted by uninstall before Robolectric resets the main looper.
        shadowOf(Looper.getMainLooper()).idle()
        PostHogSessionManager.isReactNative = false
        PostHogSessionManager.endSession()
        PostHogSessionManager.setAppInBackground(true)
        replayExecutors.forEach { it.shutdownNow() }
        replayExecutors.forEach { assertTrue(it.awaitTermination(2, TimeUnit.SECONDS)) }
        replayExecutors.clear()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun createActivity(): Activity {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        activityControllers.add(controller)
        return controller.get()
    }

    private fun createReplayExecutor(): ExecutorService {
        val executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "PostHogReplayQueueIntegrationTest").apply {
                    isDaemon = true
                }
            }
        replayExecutors.add(executor)
        return executor
    }

    private fun awaitReplayExecutors() {
        replayExecutors.forEach { it.submit {}.get(2, TimeUnit.SECONDS) }
    }

    private fun createReplayQueue(config: PostHogAndroidConfig): PostHogReplayQueue {
        return PostHogReplayQueue(
            config,
            FakeQueue(),
            tmpDir.newFolder().absolutePath,
            createReplayExecutor(),
        ).apply {
            bufferDelegate = NoOpBufferDelegate()
        }
    }

    private fun createTestEvent(name: String): PostHogEvent {
        return PostHogEvent(
            event = name,
            distinctId = "test-user",
            properties = mutableMapOf("test" to "value"),
            uuid = UUID.randomUUID(),
        )
    }

    private fun configWithSampling(
        flagActive: Boolean,
        samplingPasses: Boolean,
        sessionReplay: Boolean = true,
        triggers: Set<String> = emptySet(),
    ): PostHogAndroidConfig {
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { isSessionReplayFlagActive() } doReturn flagActive
                on { makeSamplingDecision(any()) } doReturn samplingPasses
                on { getEventTriggers() } doReturn triggers
                on { hasRemoteConfigFetched() } doReturn true
            }
        return PostHogAndroidConfig(PROJECT_TOKEN).apply {
            remoteConfigHolder = remoteConfig
            this.sessionReplay = sessionReplay
        }
    }

    private fun getSut(config: PostHogAndroidConfig = PostHogAndroidConfig(PROJECT_TOKEN)): PostHogReplayIntegration {
        return PostHogReplayIntegration(context, config, MainHandler())
    }

    private fun countingReplayExecutor(counter: AtomicInteger): ExecutorService {
        val delegate = createReplayExecutor()
        return object : ExecutorService by delegate {
            override fun submit(task: Runnable): Future<*> {
                counter.incrementAndGet()
                return delegate.submit(task)
            }

            override fun <T> submit(task: Callable<T>): Future<T> {
                counter.incrementAndGet()
                return delegate.submit(task)
            }
        }
    }

    private fun getSutWithExecutor(
        config: PostHogAndroidConfig,
        executor: ExecutorService,
    ): PostHogReplayIntegration {
        return PostHogReplayIntegration(context, config, MainHandler(), executor)
    }

    // Robolectric resets WindowManagerGlobal between tests, but Curtains caches its old
    // root list. Supply the actual activity explicitly rather than relying on that cache.
    private fun mockCurtainsRoot(view: View): MockedStatic<Curtains> {
        val mocked = mockStatic(Curtains::class.java)
        mocked.`when`<List<View>> { Curtains.rootViews }.thenReturn(listOf(view))
        mocked.`when`<MutableList<OnRootViewsChangedListener>> { Curtains.onRootViewsChangedListeners }
            .thenReturn(mutableListOf())
        return mocked
    }

    private class QueuedReplayExecutor(delegate: ExecutorService) : ExecutorService by delegate {
        val tasks = mutableListOf<FutureTask<*>>()
        var reject = false

        override fun submit(task: Runnable): Future<*> {
            if (reject) throw RejectedExecutionException("Test rejection")
            return FutureTask(task, null).also { tasks.add(it) }
        }
    }

    @Test
    fun `draw requests are coalesced per window while capture is queued`() {
        val executor = QueuedReplayExecutor(createReplayExecutor())
        val tasks = executor.tasks
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        config.sessionReplayConfig.throttleDelayMs = 0
        val sut = getSutWithExecutor(config, executor)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val curtains = mockCurtainsRoot(controller.get().window.decorView)
        sut.install(createPostHogFake())
        try {
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            val status = assertNotNull(sut.decorViews[controller.get().window.decorView])
            tasks.forEach { it.run() }
            tasks.clear()

            repeat(100) { status.listener.onDraw() }

            assertEquals(1, tasks.size)
            // Coalescing must not suppress the unthrottled draw/mask callback.
            assertTrue(status.drawState.isOnDrawnCalled)

            // An early bail (stopped before execution) must release the gate too.
            sut.stop()
            tasks.removeAt(0).run()
            sut.start(resumeCurrent = true)
            status.listener.onDraw()
            assertEquals(1, tasks.size)
        } finally {
            sut.uninstall()
            curtains.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `dialog belongs to its activity scene even when window tokens differ`() {
        val first = Robolectric.buildActivity(Activity::class.java).setup()
        val second = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val sut = getSut()
            val baseToken = Binder()
            val dialogParams = WindowManager.LayoutParams().apply { token = Binder() }
            assertTrue(sut.isSceneWindow(baseToken, first.get(), dialogParams, Dialog(first.get()).window!!))
            assertFalse(sut.isSceneWindow(baseToken, first.get(), dialogParams, Dialog(second.get()).window!!))
            assertFalse(sut.isSceneWindow(baseToken, null, dialogParams, Dialog(first.get()).window!!))
            dialogParams.token = baseToken
            assertTrue(sut.isSceneWindow(baseToken, null, dialogParams, Dialog(second.get()).window!!))
        } finally {
            second.pause().stop().destroy()
            first.pause().stop().destroy()
        }
    }

    @Test
    fun `running capture blocks duplicates but not other windows`() {
        val executor = createReplayExecutor()
        val sut = getSutWithExecutor(PostHogAndroidConfig(PROJECT_TOKEN), executor)
        val firstWindow = WindowDrawState()
        val secondWindow = WindowDrawState()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workerFailure = AtomicReference<Throwable>()
        try {
            assertTrue(
                sut.submitCapture(firstWindow) {
                    try {
                        entered.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS), "Capture worker was not released")
                    } catch (failure: Throwable) {
                        workerFailure.set(failure)
                    }
                },
            )
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(100) { assertFalse(sut.submitCapture(firstWindow) { error("Duplicate capture") }) }
            assertTrue(sut.submitCapture(secondWindow) {})
            assertFalse(sut.submitCapture(secondWindow) {})
        } finally {
            release.countDown()
            awaitReplayExecutors()
        }
        workerFailure.get()?.let { throw AssertionError("Capture worker failed", it) }
        assertTrue(sut.submitCapture(firstWindow) {})
        assertTrue(sut.submitCapture(secondWindow) {})
        awaitReplayExecutors()
    }

    @Test
    fun `capture gate releases after rejection and task failure`() {
        val executor = QueuedReplayExecutor(createReplayExecutor())
        val sut = getSutWithExecutor(PostHogAndroidConfig(PROJECT_TOKEN), executor)
        val drawState = WindowDrawState()
        executor.reject = true
        assertFalse(sut.submitCapture(drawState) {})
        executor.reject = false
        assertTrue(sut.submitCapture(drawState) { error("Capture failed") })
        executor.tasks.removeAt(0).run()
        assertTrue(sut.submitCapture(drawState) {})
        executor.tasks.removeAt(0).run()
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `bridge capture shares draw gate and reports once for accepted requests only`() {
        val executor = QueuedReplayExecutor(createReplayExecutor())
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        config.sessionReplayConfig.throttleDelayMs = 0
        val sut = getSutWithExecutor(config, executor)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val curtains = mockCurtainsRoot(controller.get().window.decorView)
        sut.install(createPostHogFake())
        try {
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            val status = assertNotNull(sut.decorViews[controller.get().window.decorView])
            executor.tasks.forEach { it.run() }
            executor.tasks.clear()
            val results = mutableListOf<Boolean>()

            assertTrue(sut.captureSessionReplaySnapshot(null, true, { false }) { results.add(it) })
            assertFalse(sut.captureSessionReplaySnapshot(null, true, { true }) { error("Not scheduled") })
            status.listener.onDraw()
            assertEquals(1, executor.tasks.size)
            assertTrue(results.isEmpty())
            executor.tasks.removeAt(0).run()
            assertEquals(listOf(false), results)

            status.listener.onDraw()
            assertFalse(sut.captureSessionReplaySnapshot(null, true, { true }) { error("Not scheduled") })
            // Uninstalling with work queued must still let that work self-drop and release.
            sut.uninstall()
            executor.tasks.removeAt(0).run()
            assertTrue(status.drawState.tryScheduleCapture())
            status.drawState.finishScheduledCapture()
        } finally {
            sut.uninstall()
            curtains.close()
            controller.pause().stop().destroy()
        }
    }

    // currentTimeMillis() on Android does a network-time lookup; count how often the touch path
    // invokes it so we can prove it is skipped when replay is inactive.
    private class CountingDateProvider(val calls: AtomicInteger) : PostHogDateProvider {
        private val delegate = PostHogDeviceDateProvider()

        override fun currentTimeMillis(): Long {
            calls.incrementAndGet()
            return delegate.currentTimeMillis()
        }

        override fun currentDate(): Date = delegate.currentDate()

        override fun addSecondsToCurrentDate(seconds: Int): Date = delegate.addSecondsToCurrentDate(seconds)

        override fun nanoTime(): Long = delegate.nanoTime()
    }

    @Test
    fun `touch does not submit capture work to the replay executor when inactive`() {
        val submits = AtomicInteger(0)
        val dateCalls = AtomicInteger(0)
        val config = configWithSampling(flagActive = false, samplingPasses = true)
        config.dateProvider = CountingDateProvider(dateCalls)
        val sut = getSutWithExecutor(config, countingReplayExecutor(submits))
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            assertFalse(sut.isActive())

            val event = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
            val state = sut.onTouchEventListener.intercept(event) { DispatchState.Consumed }
            event.recycle()
            awaitReplayExecutors()

            assertEquals(DispatchState.Consumed, state)
            assertEquals(0, submits.get())
            assertEquals(0, dateCalls.get())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `touch submits capture work and still dispatches when active`() {
        val submits = AtomicInteger(0)
        val dateCalls = AtomicInteger(0)
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        config.dateProvider = CountingDateProvider(dateCalls)
        val sut = getSutWithExecutor(config, countingReplayExecutor(submits))
        val fake = createPostHogFake()
        fake.sessionReplayActive = false
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())

            val event = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
            val state = sut.onTouchEventListener.intercept(event) { DispatchState.Consumed }
            event.recycle()
            awaitReplayExecutors()

            assertEquals(DispatchState.Consumed, state)
            assertTrue(submits.get() >= 1)
            assertTrue(dateCalls.get() >= 1)
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `a touch on a secure window is not recorded`() {
        val submits = AtomicInteger(0)
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        val sut = getSutWithExecutor(config, countingReplayExecutor(submits))
        val fake = createPostHogFake()
        fake.sessionReplayActive = false
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val window = controller.get().window
        val curtains = mockCurtainsRoot(window.decorView)
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            val touch = {
                val event = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
                window.callback.dispatchTouchEvent(event)
                event.recycle()
                awaitReplayExecutors()
            }

            touch()
            val submitsBeforeSecure = submits.get()
            assertTrue(submitsBeforeSecure >= 1)

            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

            touch()
            assertEquals(submitsBeforeSecure, submits.get())
        } finally {
            sut.uninstall()
            curtains.close()
            controller.pause().stop().destroy()
        }
    }

    // Coordinates are relative to the activity content, which sits below the action bar.
    private class MaskedTouchHarness(
        val window: Window,
        val submits: AtomicInteger,
        private val awaitExecutors: () -> Unit,
    ) {
        private val contentOrigin =
            Rect().also { window.decorView.findViewById<View>(android.R.id.content).getGlobalVisibleRect(it) }

        fun isRecorded(
            action: Int,
            x: Float,
            y: Float,
        ): Boolean {
            val before = submits.get()
            val event = MotionEvent.obtain(0L, 0L, action, contentOrigin.left + x, contentOrigin.top + y, 0)
            window.callback.dispatchTouchEvent(event)
            event.recycle()
            awaitExecutors()
            return submits.get() > before
        }

        fun assertDropped(
            x: Float,
            y: Float,
        ) {
            assertFalse(isRecorded(MotionEvent.ACTION_DOWN, x, y), "TouchStart at ($x, $y) must be dropped")
            assertFalse(isRecorded(MotionEvent.ACTION_UP, x, y), "TouchEnd at ($x, $y) must be dropped")
        }

        fun assertRecorded(
            x: Float,
            y: Float,
        ) {
            assertTrue(isRecorded(MotionEvent.ACTION_DOWN, x, y), "TouchStart at ($x, $y) must be recorded")
            assertTrue(isRecorded(MotionEvent.ACTION_UP, x, y), "TouchEnd at ($x, $y) must be recorded")
        }
    }

    private fun <A : Activity> withMaskedTouchHarness(
        activityClass: Class<A>,
        configure: PostHogAndroidConfig.() -> Unit = {},
        content: (A) -> Unit,
        block: (MaskedTouchHarness) -> Unit,
    ) {
        val submits = AtomicInteger(0)
        val config = configWithSampling(flagActive = true, samplingPasses = true).apply(configure)
        val sut = getSutWithExecutor(config, countingReplayExecutor(submits))
        val fake = createPostHogFake()
        fake.sessionReplayActive = false
        val controller = Robolectric.buildActivity(activityClass).setup()
        val activity = controller.get()
        content(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val curtains = mockCurtainsRoot(activity.window.decorView)
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            block(MaskedTouchHarness(activity.window, submits, ::awaitReplayExecutors))
        } finally {
            sut.uninstall()
            curtains.close()
            controller.pause().stop().destroy()
        }
    }

    private fun Activity.setContentWithTopLeftChild(child: View) {
        setContentView(
            FrameLayout(this).apply {
                addView(child, FrameLayout.LayoutParams(100, 100))
            },
        )
    }

    @Test
    fun `a touch inside a view tagged ph-no-capture is not recorded`() {
        withMaskedTouchHarness(
            Activity::class.java,
            content = { it.setContentWithTopLeftChild(View(it).apply { tag = "ph-no-capture" }) },
        ) { h ->
            h.assertDropped(50f, 50f)
            h.assertRecorded(250f, 300f)
        }
    }

    @Test
    fun `a touch inside a child of a ph-no-capture content description is not recorded`() {
        withMaskedTouchHarness(
            Activity::class.java,
            content = { activity ->
                val container =
                    FrameLayout(activity).apply {
                        contentDescription = "ph-no-capture"
                        addView(View(activity).apply { tag = "ph-no-mask" }, FrameLayout.LayoutParams(50, 50))
                    }
                activity.setContentWithTopLeftChild(container)
            },
        ) { h ->
            h.assertDropped(25f, 25f)
            h.assertDropped(75f, 75f)
            h.assertRecorded(250f, 300f)
        }
    }

    @Test
    fun `a touch on a masked view that removes itself while handling it is not recorded`() {
        withMaskedTouchHarness(
            Activity::class.java,
            content = { activity ->
                val masked =
                    object : View(activity) {
                        override fun onTouchEvent(event: MotionEvent): Boolean {
                            (parent as? ViewGroup)?.removeView(this)
                            return true
                        }
                    }.apply { tag = "ph-no-capture" }
                activity.setContentWithTopLeftChild(masked)
            },
        ) { h ->
            assertFalse(h.isRecorded(MotionEvent.ACTION_DOWN, 50f, 50f))
            assertFalse(h.isRecorded(MotionEvent.ACTION_UP, 50f, 50f), "TouchEnd must stay dropped once the view is gone")
            h.assertRecorded(50f, 50f)
        }
    }

    @Test
    fun `a gesture that starts inside a mask is not recorded where it ends`() {
        withMaskedTouchHarness(
            Activity::class.java,
            content = { it.setContentWithTopLeftChild(View(it).apply { tag = "ph-no-capture" }) },
        ) { h ->
            assertFalse(h.isRecorded(MotionEvent.ACTION_DOWN, 50f, 50f))
            assertFalse(h.isRecorded(MotionEvent.ACTION_UP, 250f, 300f))
            h.assertRecorded(250f, 300f)
        }
    }

    @Test
    fun `a touch on a masked child that overflows an unclipped container is not recorded`() {
        withMaskedTouchHarness(
            Activity::class.java,
            content = { activity ->
                val container =
                    FrameLayout(activity).apply {
                        tag = "ph-no-capture"
                        clipChildren = false
                        addView(View(activity), FrameLayout.LayoutParams(100, 20).apply { topMargin = 60 })
                    }
                activity.setContentView(
                    FrameLayout(activity).apply {
                        clipChildren = false
                        addView(container, FrameLayout.LayoutParams(100, 20))
                    },
                )
            },
        ) { h ->
            h.assertDropped(50f, 70f)
            h.assertRecorded(250f, 300f)
        }
    }

    @Test
    fun `a touch on a masked child of a scrolled container is hit-tested where it is drawn`() {
        withMaskedTouchHarness(
            Activity::class.java,
            content = { activity ->
                val scrolled =
                    FrameLayout(activity).apply {
                        addView(View(activity).apply { tag = "ph-no-capture" }, FrameLayout.LayoutParams(100, 50).apply { topMargin = 150 })
                    }
                activity.setContentView(FrameLayout(activity).apply { addView(scrolled, FrameLayout.LayoutParams(100, 300)) })
                scrolled.scrollTo(0, 100)
            },
        ) { h ->
            h.assertDropped(50f, 75f)
            h.assertRecorded(50f, 175f)
        }
    }

    @Test
    fun `a touch on a translated masked view is hit-tested where it is drawn`() {
        withMaskedTouchHarness(
            Activity::class.java,
            content = { activity ->
                activity.setContentWithTopLeftChild(
                    View(activity).apply {
                        tag = "ph-no-capture"
                        translationX = 200f
                    },
                )
            },
        ) { h ->
            h.assertDropped(250f, 50f)
            h.assertRecorded(50f, 50f)
        }
    }

    @Test
    fun `a touch on a postHogMask node drawn outside a smaller parent is not recorded`() {
        withMaskedTouchHarness(
            ComponentActivity::class.java,
            content = { activity ->
                activity.setContent {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(20.dp).testTag("parent")) {
                            Box(Modifier.offset(x = 100.dp).size(20.dp).postHogMask())
                        }
                    }
                }
            },
        ) { h ->
            val density = h.window.context.resources.displayMetrics.density
            h.assertDropped(110f * density, 10f * density)
            h.assertRecorded(250f, 300f)
        }
    }

    @Test
    fun `a touch on a text input is recorded when maskAllTextInputs is on`() {
        withMaskedTouchHarness(
            Activity::class.java,
            configure = { sessionReplayConfig.maskAllTextInputs = true },
            content = { it.setContentWithTopLeftChild(EditText(it).apply { setText("secret") }) },
        ) { h ->
            h.assertRecorded(50f, 50f)
        }
    }

    @Test
    fun `a touch inside a postHogMask compose node is not recorded`() {
        withMaskedTouchHarness(
            ComponentActivity::class.java,
            content = { activity ->
                activity.setContent {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(20.dp).postHogMask())
                        Box(Modifier.size(20.dp).offset(x = 40.dp).postHogMask().postHogUnmask())
                    }
                }
            },
        ) { h ->
            h.assertDropped(5f, 5f)
            h.assertRecorded(250f, 300f)
            val unmaskedX = 45f * h.window.context.resources.displayMetrics.density
            h.assertRecorded(unmaskedX, 5f)
        }
    }

    @Test
    fun `a touch on a postHogMask node inside a clickable row with an unmasked sibling is not recorded`() {
        withMaskedTouchHarness(
            ComponentActivity::class.java,
            content = { activity ->
                activity.setContent {
                    Row(Modifier.clickable {}) {
                        Box(Modifier.size(20.dp).postHogMask())
                        Box(Modifier.size(20.dp).postHogUnmask())
                    }
                }
            },
        ) { h ->
            h.assertDropped(5f, 5f)
            val unmaskedX = 25f * h.window.context.resources.displayMetrics.density
            h.assertRecorded(unmaskedX, 5f)
        }
    }

    private fun dispatchTouch(
        sut: PostHogReplayIntegration,
        action: Int = MotionEvent.ACTION_DOWN,
    ) {
        val event = MotionEvent.obtain(0L, 0L, action, 42f, 73f, 0)
        var dispatched = false
        try {
            val state =
                sut.onTouchEventListener.intercept(event) {
                    assertTrue(it === event)
                    dispatched = true
                    DispatchState.Consumed
                }
            assertTrue(dispatched, "Replay must dispatch the original touch to the app")
            assertEquals(DispatchState.Consumed, state)
        } finally {
            event.recycle()
        }
    }

    @Test
    fun `captureTouches enabled by default records touch start and end coordinates`() {
        withTouchBatching { h ->
            assertTrue(h.config.sessionReplayConfig.captureTouches)
            h.touch(MotionEvent.ACTION_DOWN)
            h.touch(MotionEvent.ACTION_UP)
            h.elapse(TOUCH_IDLE_MS)

            assertEquals(1, h.fake.captures)
            val touches = h.sentTouches()
            assertEquals(listOf(RRMouseInteraction.TouchStart, RRMouseInteraction.TouchEnd), touches.map { it.type })
            touches.forEach {
                assertEquals(42, it.x)
                assertEquals(73, it.y)
            }
        }
    }

    private class SteppingDateProvider(
        @Volatile var nowMs: Long,
    ) : PostHogDateProvider {
        override fun currentTimeMillis(): Long = nowMs

        override fun currentDate(): Date = Date(nowMs)

        override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMs + seconds * 1000L)

        override fun nanoTime(): Long = nowMs * 1_000_000
    }

    // Touches are recorded on a real replay executor; batch timers run on the paused main looper.
    private inner class TouchBatchHarness(
        val sut: PostHogReplayIntegration,
        val fake: PostHogFake,
        val config: PostHogAndroidConfig,
        val executor: ExecutorService,
        private val clock: SteppingDateProvider,
    ) {
        fun touch(action: Int = MotionEvent.ACTION_DOWN): Long {
            val timestamp = clock.nowMs
            dispatchTouch(sut, action)
            awaitReplayExecutors()
            return timestamp
        }

        fun elapse(ms: Long) {
            clock.nowMs += ms
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
            awaitReplayExecutors()
        }

        fun sentTouches(): List<RRIncrementalMouseInteractionData> =
            (fake.properties!!["\$snapshot_data"] as List<*>).map {
                (it as RRIncrementalMouseInteractionEvent).data as RRIncrementalMouseInteractionData
            }

        fun sentTimestamps(): List<Long> = (fake.properties!!["\$snapshot_data"] as List<*>).map { (it as RREvent).timestamp }
    }

    private class RecordingQueue : PostHogQueueInterface<PostHogEvent> {
        val records = Collections.synchronizedList(mutableListOf<PostHogEvent>())
        override val size: Int
            get() = records.size

        @Volatile
        var flushes = 0

        override fun add(record: PostHogEvent) {
            records.add(record)
        }

        override fun flush() {
            flushes++
        }

        override fun start() {}

        override fun stop() {}

        override fun clear() {
            records.clear()
        }
    }

    // [persisted] receives the $snapshot events a real PostHogReplayQueue lets through, as
    // PostHog.capture hands them to it.
    private fun withTouchBatching(
        awaitingFirstRemoteConfig: Boolean = false,
        persisted: RecordingQueue? = null,
        executor: ExecutorService = createReplayExecutor(),
        minimumDurationMs: Long? = null,
        diskQueue: Boolean = false,
        queueExecutor: ExecutorService = createReplayExecutor(),
        beforeQueueWrite: (() -> Unit)? = null,
        block: (TouchBatchHarness) -> Unit,
    ) {
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        minimumDurationMs?.let { whenever(config.remoteConfigHolder!!.getRecordingMinimumDurationMs()).thenReturn(it) }
        if (awaitingFirstRemoteConfig) {
            whenever(config.remoteConfigHolder!!.hasRemoteConfigFetched()).thenReturn(false)
        }
        val clock = SteppingDateProvider(1_000_000L)
        config.dateProvider = clock
        val replayQueue =
            if (diskQueue) {
                // Buffer migration moves files into a disk-backed PostHogQueue only. Offline, so its
                // flush uploads nothing.
                config.networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                val storagePrefix = tmpDir.newFolder().absolutePath
                val inner = PostHogQueue(config, EndpointSpec.snapshot(config, PostHogApi(config), storagePrefix), queueExecutor)
                PostHogReplayQueue(config, inner, storagePrefix, queueExecutor)
            } else {
                persisted?.let { PostHogReplayQueue(config, it, tmpDir.newFolder().absolutePath, createReplayExecutor()) }
            }
        config.replayQueueHolder = replayQueue
        val sut = PostHogReplayIntegration(ApplicationProvider.getApplicationContext(), config, MainHandler(), executor)
        val fake = createPostHogFake()
        fake.sessionReplayActive = false
        // The fake has no session; replay reads the client's to tell which session it records.
        sut.install(
            object : PostHogInterface by fake {
                override fun getSessionId(): UUID? = PostHogSessionManager.peekSessionId()

                override fun distinctId(): String = TOUCH_DISTINCT_ID

                override fun capture(
                    event: String,
                    distinctId: String?,
                    properties: Map<String, Any>?,
                    userProperties: Map<String, Any>?,
                    userPropertiesSetOnce: Map<String, Any>?,
                    groups: Map<String, String>?,
                    timestamp: Date?,
                    options: Map<String, Any?>?,
                ) {
                    fake.capture(event, distinctId, properties, userProperties, userPropertiesSetOnce, groups, timestamp, options)
                    beforeQueueWrite?.invoke()
                    replayQueue?.add(PostHogEvent(event, TOUCH_DISTINCT_ID, properties?.toMutableMap(), timestamp ?: Date()))
                }
            },
        )
        try {
            // What the core's session listener does when a session starts.
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            block(TouchBatchHarness(sut, fake, config, executor, clock))
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `touches inside the batch window are sent as one snapshot holding every record`() {
        withTouchBatching { h ->
            val timestamps =
                listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
                    .map { action -> h.touch(action).also { h.elapse(100) } }
            assertEquals(0, h.fake.captures)

            h.elapse(TOUCH_IDLE_MS)

            assertEquals(1, h.fake.captures)
            assertEquals(PostHogEventName.SNAPSHOT.event, h.fake.event)
            assertEquals("mobile", h.fake.properties!!["\$snapshot_source"])
            val sessionId = PostHogSessionManager.peekSessionId().toString()
            assertEquals(sessionId, h.fake.properties!!["\$session_id"])
            assertEquals(sessionId, h.fake.properties!!["\$window_id"])
            assertEquals(
                listOf(
                    RRMouseInteraction.TouchStart,
                    RRMouseInteraction.TouchEnd,
                    RRMouseInteraction.TouchStart,
                    RRMouseInteraction.TouchEnd,
                ),
                h.sentTouches().map { it.type },
            )
            assertEquals(timestamps, h.sentTimestamps())
        }
    }

    @Test
    fun `a touch batch is sent once touches stop for the idle delay`() {
        withTouchBatching { h ->
            h.touch()
            h.elapse(TOUCH_IDLE_MS - 1)
            assertEquals(0, h.fake.captures)

            h.elapse(1)
            assertEquals(1, h.fake.captures)
            assertEquals(1, h.sentTouches().size)
        }
    }

    @Test
    fun `continuous touches are still sent every two seconds`() {
        withTouchBatching { h ->
            // Each touch lands before the previous one's idle delay runs out.
            val first = (0 until 5).map { h.touch().also { h.elapse(400) } }
            assertEquals(1, h.fake.captures)
            assertEquals(first, h.sentTimestamps())

            val second = (0 until 5).map { h.touch().also { h.elapse(400) } }
            assertEquals(2, h.fake.captures)
            assertEquals(second, h.sentTimestamps())
        }
    }

    @Test
    fun `a session change drops the earlier session's pending touches`() {
        withTouchBatching { h ->
            h.touch()
            val newSession = UUID.randomUUID()
            PostHogSessionManager.setSessionId(newSession)
            // What the core's session listener does on a rotation.
            h.sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(h.sut.isActive())
            val newTouch = h.touch()
            assertEquals(0, h.fake.captures)

            h.elapse(TOUCH_IDLE_MS)
            assertEquals(1, h.fake.captures)
            assertEquals(newSession.toString(), h.fake.properties!!["\$session_id"])
            assertEquals(listOf(newTouch), h.sentTimestamps())
        }
    }

    @Test
    fun `stop sends the touches recorded before the stop`() {
        val persisted = RecordingQueue()
        withTouchBatching(persisted = persisted) { h ->
            val session = PostHogSessionManager.peekSessionId().toString()
            val touch = h.touch()
            h.sut.stop()
            awaitReplayExecutors()

            assertFalse(h.sut.isActive())
            val event = persisted.records.single()
            assertEquals(PostHogEventName.SNAPSHOT.event, event.event)
            assertEquals(session, event.properties!!["\$session_id"])
            assertEquals(TOUCH_DISTINCT_ID, event.properties!!["distinct_id"])
            assertEquals(listOf(touch), (event.properties!!["\$snapshot_data"] as List<*>).map { (it as RREvent).timestamp })
            assertTrue(persisted.flushes > 0, "stop flushes the replay queue after sending")
        }
    }

    @Test
    fun `the batch a stop sends joins a replay buffer still held for the minimum duration`() {
        withTouchBatching(diskQueue = true, minimumDurationMs = 1) { h ->
            val replayQueue = h.config.replayQueueHolder!!
            val session = PostHogSessionManager.peekSessionId().toString()
            replayQueue.add(PostHogEvent(PostHogEventName.SNAPSHOT.event, TOUCH_DISTINCT_ID, mutableMapOf("\$session_id" to session)))
            awaitReplayExecutors()
            assertEquals(1, replayQueue.bufferDepth)
            // The buffered window spans the 1 ms minimum only once the stop's batch joins it.
            Thread.sleep(5)
            h.touch()
            h.sut.stop()

            // Migrated with the window: the opening snapshot and the stop's batch are both persisted.
            awaitCondition { replayQueue.bufferDepth == 0 && replayQueue.depth == 2 }
        }
    }

    @Test
    fun `a stop's batch releases no buffered recording when the flag turns off before the queue takes it`() {
        val queueExecutor = createReplayExecutor()
        withTouchBatching(diskQueue = true, minimumDurationMs = 1, queueExecutor = queueExecutor) { h ->
            val replayQueue = h.config.replayQueueHolder!!
            val session = PostHogSessionManager.peekSessionId().toString()
            replayQueue.add(PostHogEvent(PostHogEventName.SNAPSHOT.event, TOUCH_DISTINCT_ID, mutableMapOf("\$session_id" to session)))
            awaitReplayExecutors()
            Thread.sleep(5)
            h.touch()
            val release = CountDownLatch(1)
            queueExecutor.submit { release.await(10, TimeUnit.SECONDS) }
            h.sut.stop()
            // The stop's batch is sent with the flag on and waits on the queue's executor.
            h.executor.submit {}.get(10, TimeUnit.SECONDS)
            whenever(h.config.remoteConfigHolder!!.isSessionReplayFlagActive()).thenReturn(false)
            release.countDown()
            awaitReplayExecutors()
            awaitReplayExecutors()

            assertEquals(0, replayQueue.depth)
        }
    }

    @Test
    fun `an opt-out after a stop releases none of the buffered recording`() {
        val queueExecutor = createReplayExecutor()
        withTouchBatching(diskQueue = true, minimumDurationMs = 1, queueExecutor = queueExecutor) { h ->
            val replayQueue = h.config.replayQueueHolder!!
            val session = PostHogSessionManager.peekSessionId().toString()
            replayQueue.add(PostHogEvent(PostHogEventName.SNAPSHOT.event, TOUCH_DISTINCT_ID, mutableMapOf("\$session_id" to session)))
            awaitReplayExecutors()
            Thread.sleep(5)
            h.touch()
            h.sut.stop()
            // Hold the replay executor once the stop's send has run, so the migration it schedules waits.
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.executor.submit {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            assertTrue(held.await(10, TimeUnit.SECONDS))
            queueExecutor.submit {}.get(10, TimeUnit.SECONDS)
            // What optOut() does: opt out, stop replay, then uninstall the integrations.
            h.config.optOut = true
            h.sut.stop()
            h.sut.uninstall()
            release.countDown()
            awaitReplayExecutors()
            awaitReplayExecutors()

            assertEquals(0, replayQueue.depth)
        }
    }

    @Test
    fun `a stop's batch is dropped when the session rotates before it reaches the replay queue`() {
        var rotate = false
        lateinit var sut: PostHogReplayIntegration
        val queueExecutor = createReplayExecutor()
        withTouchBatching(
            diskQueue = true,
            minimumDurationMs = 60_000,
            queueExecutor = queueExecutor,
            // Where beforeSend runs: the session rotates, and its buffer clear finishes first.
            beforeQueueWrite = {
                if (rotate) {
                    ReflectionHelpers.callInstanceMethod<Unit>(sut, "resetBufferingState")
                    queueExecutor.submit {}.get(10, TimeUnit.SECONDS)
                }
            },
        ) { h ->
            sut = h.sut
            val replayQueue = h.config.replayQueueHolder!!
            h.touch()
            rotate = true
            h.sut.stop()
            awaitReplayExecutors()
            awaitReplayExecutors()

            assertEquals(0, replayQueue.bufferDepth)
            assertEquals(0, replayQueue.depth)
        }
    }

    @Test
    fun `a stop's batch held by the replay queue is written nowhere after an opt-out`() {
        // Records every write, as the upload queue would take it.
        val persisted = RecordingQueue()
        withTouchBatching(persisted = persisted, minimumDurationMs = 60_000) { h ->
            val replayQueue = h.config.replayQueueHolder!!
            val queueExecutor = ReflectionHelpers.getField<ExecutorService>(replayQueue, "executor")
            h.touch()
            // Hold the replay queue's executor, so the stop's batch waits to be routed.
            val release = CountDownLatch(1)
            queueExecutor.submit { release.await(10, TimeUnit.SECONDS) }
            h.sut.stop()
            h.executor.submit {}.get(10, TimeUnit.SECONDS)
            // What optOut() does: opt out, stop replay, then uninstall the integrations.
            h.config.optOut = true
            h.sut.stop()
            h.sut.uninstall()
            release.countDown()
            awaitReplayExecutors()

            assertEquals(0, replayQueue.bufferDepth)
            assertTrue(persisted.records.isEmpty())
        }
    }

    @Test
    fun `a rotation while a stop's batch passes the minimum duration keeps the new session held`() {
        withTouchBatching(diskQueue = true, minimumDurationMs = 1) { h ->
            val replayQueue = h.config.replayQueueHolder!!
            val session = PostHogSessionManager.peekSessionId().toString()
            replayQueue.add(PostHogEvent(PostHogEventName.SNAPSHOT.event, TOUCH_DISTINCT_ID, mutableMapOf("\$session_id" to session)))
            awaitReplayExecutors()
            Thread.sleep(5)
            h.touch()
            // The stop's batch logs between checking the stopped buffer's duration and passing the
            // hold: a startSessionReplay(resumeCurrent = false) rotation resets the hold right there.
            h.config.logger =
                object : PostHogLogger {
                    override fun log(message: String) {
                        if (message.startsWith("[Session Replay] Minimum duration met")) {
                            ReflectionHelpers.callInstanceMethod<Unit>(h.sut, "resetBufferingState")
                        }
                    }

                    override fun isEnabled(): Boolean = true
                }
            h.sut.stop()
            awaitReplayExecutors()
            awaitReplayExecutors()

            assertFalse(ReflectionHelpers.getField<Boolean>(h.sut, "hasPassedMinimumDuration"), "the new session is still held")
        }
    }

    @Test
    fun `a batch timer running after a stop but before the stop's send still sends the batch`() {
        val persisted = RecordingQueue()
        withTouchBatching(persisted = persisted) { h ->
            val touch = h.touch()
            val executorBusy = CountDownLatch(1)
            h.executor.submit { executorBusy.await(10, TimeUnit.SECONDS) }
            // The idle timer queues its send, then stop() queues its own behind it.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(TOUCH_IDLE_MS))
            h.sut.stop()
            executorBusy.countDown()
            awaitReplayExecutors()

            val event = persisted.records.single()
            assertEquals(listOf(touch), (event.properties!!["\$snapshot_data"] as List<*>).map { (it as RREvent).timestamp })
            assertTrue(persisted.flushes > 0, "stop flushes the replay queue even though the timer sent the batch")
        }
    }

    @Test
    fun `a replay buffer clear drops the pending batch and keeps a newer record`() {
        withTouchBatching(persisted = RecordingQueue()) { h ->
            h.touch()
            h.config.replayQueueHolder!!.clearBuffer()
            val newer = h.touch()
            h.elapse(TOUCH_IDLE_MS)

            assertEquals(1, h.fake.captures)
            assertEquals(listOf(newer), h.sentTimestamps())
        }
    }

    @Test
    fun `a console log is sent at once with the touches pending before it`() {
        withTouchBatching { h ->
            val down = h.touch()
            val up = h.touch(MotionEvent.ACTION_UP)
            val console = RRPluginEvent("rrweb/console@1", mapOf("level" to "info"), up + 10)
            assertTrue(h.sut.captureReplayEvents(listOf(console)))
            // No batch timer runs: the main looper isn't advanced.
            awaitReplayExecutors()

            assertEquals(1, h.fake.captures)
            assertEquals(listOf(down, up, up + 10), h.sentTimestamps())

            // A touch after it waits for the batch again.
            val later = h.touch()
            assertEquals(1, h.fake.captures)
            h.elapse(TOUCH_IDLE_MS)
            assertEquals(2, h.fake.captures)
            assertEquals(listOf(later), h.sentTimestamps())
        }
    }

    @Test
    fun `a network request is sent at once with the touches pending before it`() {
        withTouchBatching { h ->
            val touch = h.touch()
            val network = RRPluginEvent("rrweb/network@1", mapOf("requests" to emptyList<Any>()), touch + 20)
            assertTrue(h.sut.captureReplayEvents(listOf(network)))
            awaitReplayExecutors()

            assertEquals(1, h.fake.captures)
            assertEquals(listOf(touch, touch + 20), h.sentTimestamps())
        }
    }

    @Test
    fun `network records that beforeSend drops free their bytes at once while older frames wait behind an upload`() {
        val executor = createReplayExecutor()
        val uploadStarted = CountDownLatch(1)
        val releaseUpload = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != "/s/") return MockResponse().setResponseCode(500)
                    uploadStarted.countDown()
                    releaseUpload.await(30, TimeUnit.SECONDS)
                    return MockResponse()
                }
            }
        server.start()
        val storage = tmpDir.newFolder().absolutePath
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, server.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                cachePreferences =
                    PostHogMemoryPreferences().apply {
                        setValue("capturePerformance", mapOf("network_timing" to true))
                        setValue("sessionReplay", mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordBody" to true)))
                    }
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                sessionReplay = true
                addBeforeSend { event ->
                    val records = event.properties?.get("\$snapshot_data") as? List<*>
                    event.takeUnless { records.orEmpty().any { "unwanted" in (it as? RRPluginEvent)?.data.toString() } }
                }
            }
        val sut = PostHogReplayIntegration(context, config, MainHandler(), executor)
        config.addIntegration(sut)
        // Replay buffers its snapshots until the first remote config response, here a failed one.
        val remoteConfigHandled = CountDownLatch(1)
        config.addIntegration(
            object : PostHogIntegration {
                override fun onRemoteConfig(loaded: Boolean) = remoteConfigHandled.countDown()
            },
        )
        val core = PostHog.with(config) as PostHog
        val processor = config.replayNetworkCaptureProcessor

        fun captureFrame() {
            val frame = RRFullSnapshotEvent(emptyList(), initialOffsetTop = 0, initialOffsetLeft = 0, timestamp = 1L)
            executor.submit { listOf(frame).capture(core, core.getSessionId().toString()) }.get(5, TimeUnit.SECONDS)
        }

        fun captureNetwork(name: String): Boolean {
            val start = core.getReplayNetworkMirrorState()
            val taken =
                core.captureWrapperNetworkReplayRecord(
                    requestItem = mapOf("name" to "https://api.example.com/$name", "responseBody" to "a".repeat(1_000_000)),
                    eventTimestamp = 1L,
                    startState = PostHogWrapperNetworkStartState.ACTIVE,
                    replayActivationGenerationAtStart = start.replayActivationGeneration,
                    stopGenerationAtStart = start.stopGeneration,
                    networkLifecycleGenerationAtStart = start.networkLifecycleGeneration,
                )
            executor.submit {}.get(5, TimeUnit.SECONDS)
            return taken
        }

        try {
            assertTrue(remoteConfigHandled.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            captureFrame()
            assertTrue(uploadStarted.await(5, TimeUnit.SECONDS))

            repeat(17) {
                captureFrame()
                assertTrue(captureNetwork("unwanted"))
                assertEquals(0L, processor.pendingBodyBytes)
            }

            assertTrue(captureNetwork("wanted"))
            assertEquals(1_000_000L, processor.pendingBodyBytes)
        } finally {
            releaseUpload.countDown()
            core.close()
            server.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `captureReplayEvents drops queued records after explicit stop or non-explicit deactivation and restart`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val executor = createReplayExecutor()
        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue("sessionReplay", mapOf("endpoint" to "/s/"))
            }
        val capturedSnapshots = Collections.synchronizedList(mutableListOf<PostHogEvent>())
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                cachePreferences = prefs
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                sessionReplay = true
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (event.event == "\$snapshot") {
                            capturedSnapshots.add(event)
                        }
                        event
                    },
                )
            }
        val sut = PostHogReplayIntegration(context, config, MainHandler(), executor)
        config.addIntegration(sut)
        val core = PostHog.with(config) as PostHog
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            executor.submit {
                entered.countDown()
                gate.await(5, TimeUnit.SECONDS)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val queuedBeforeExplicitStop =
                RRPluginEvent("rrweb/network@1", mapOf("requests" to listOf(mapOf("name" to "before-stop"))), 100L)
            assertTrue(sut.captureReplayEvents(listOf(queuedBeforeExplicitStop)))

            core.stopSessionReplay()
            assertTrue(config.replayNetworkState.isExplicitlyStopped())
            core.startSessionReplay(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            gate.countDown()
            awaitReplayExecutors()

            assertTrue(capturedSnapshots.isEmpty())
        } finally {
            gate.countDown()
            core.close()
            PostHogSessionManager.endSession()
        }

        val gate2 = CountDownLatch(1)
        val entered2 = CountDownLatch(1)
        val executor2 = createReplayExecutor()
        withTouchBatching(executor = executor2) { h ->
            executor2.submit {
                entered2.countDown()
                gate2.await(5, TimeUnit.SECONDS)
            }
            assertTrue(entered2.await(5, TimeUnit.SECONDS))

            val queuedBeforeDeactivate =
                RRPluginEvent("rrweb/network@1", mapOf("requests" to listOf(mapOf("name" to "before-deactivate"))), 200L)
            assertTrue(h.sut.captureReplayEvents(listOf(queuedBeforeDeactivate)))

            // Non-explicit deactivation followed by restart bumps stopGeneration even though replay is active again.
            h.config.replayNetworkState.onReplayDeactivated()
            h.config.replayNetworkState.onReplayActivated()
            gate2.countDown()
            awaitReplayExecutors()

            assertEquals(0, h.fake.captures)
        }
    }

    @Test
    fun `active to active session rotation keeps replayNetworkState continuous`() {
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { isSessionReplayFlagActive() } doReturn true
                on { makeSamplingDecision(any()) } doReturn true
                on { getEventTriggers() } doReturn emptySet()
                on { hasRemoteConfigFetched() } doReturn true
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                remoteConfigHolder = remoteConfig
                sessionReplay = true
            }
        val sut = PostHogReplayIntegration(context, config, MainHandler())
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }

        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            assertEquals(1L, config.replayNetworkState.getReplayActivationGeneration())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())

            PostHogSessionManager.setSessionId(UUID.randomUUID())
            sut.onSessionIdChanged()
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(1L, config.replayNetworkState.getReplayActivationGeneration())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `a batch of several records schedules one send check`() {
        val submits = AtomicInteger(0)
        withTouchBatching(executor = countingReplayExecutor(submits)) { h ->
            repeat(5) {
                h.touch()
                h.elapse(100)
            }
            submits.set(0)
            h.elapse(TOUCH_IDLE_MS)

            assertEquals(1, h.fake.captures)
            assertEquals(1, submits.get(), "one batch check reaches the replay executor")
        }
    }

    @Test
    fun `a record taken while uninstalling does not leave a batch that never sends`() {
        withTouchBatching { h ->
            // What an opt-out does between the record-time check and the batch taking the client.
            val client = ReflectionHelpers.getField<PostHogInterface>(h.sut, "postHog")
            ReflectionHelpers.setField(h.sut, "postHog", null)
            h.touch()
            ReflectionHelpers.setField(h.sut, "postHog", client)
            h.elapse(TOUCH_IDLE_MS)
            val later = h.touch()
            h.elapse(TOUCH_IDLE_MS)

            assertEquals(1, h.fake.captures)
            assertEquals(listOf(later), h.sentTimestamps())
        }
    }

    @Test
    fun `a touch batch is sent as soon as it holds 100 records`() {
        withTouchBatching { h ->
            // The main looper is never advanced, so no idle or 2 s timer fires in this test.
            repeat(99) { h.touch() }
            assertEquals(0, h.fake.captures)

            h.touch()
            assertEquals(1, h.fake.captures)
            assertEquals(100, h.sentTimestamps().size)
        }
    }

    @Test
    fun `an uncaught exception's send delivers the pending touches without waiting for the timer`() {
        withTouchBatching { h ->
            val touch = h.touch()
            assertEquals(0, h.fake.captures)

            // What the uncaught exception handler does on the crashing thread, before its flush.
            h.sut.sendPendingReplayEvents(CRASH_SEND_TIMEOUT_MS)

            assertEquals(1, h.fake.captures)
            assertEquals(listOf(touch), h.sentTimestamps())
        }
    }

    @Test
    fun `an uncaught exception on the replay executor sends the batch without waiting on itself`() {
        withTouchBatching { h ->
            val touch = h.touch()

            // A timeout long enough that waiting on itself would outlast the get below.
            val waitedMs =
                h.executor.submit<Long> {
                    val start = System.nanoTime()
                    h.sut.sendPendingReplayEvents(30_000)
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                }.get(5, TimeUnit.SECONDS)

            assertTrue(waitedMs < 1_000, "waited $waitedMs ms")
            assertEquals(1, h.fake.captures)
            assertEquals(listOf(touch), h.sentTimestamps())
        }
    }

    @Test
    fun `an uncaught exception waits a bounded time for a busy replay executor`() {
        withTouchBatching { h ->
            val touch = h.touch()
            val release = CountDownLatch(1)
            h.executor.submit { release.await(10, TimeUnit.SECONDS) }
            try {
                val crashing = Thread { h.sut.sendPendingReplayEvents(CRASH_SEND_TIMEOUT_MS) }
                crashing.start()
                crashing.join(5_000)
                assertFalse(crashing.isAlive, "the crashing thread is still waiting")
                assertEquals(0, h.fake.captures)
            } finally {
                release.countDown()
            }
            // The send isn't cancelled: it still runs if the process lives on.
            awaitReplayExecutors()
            assertEquals(1, h.fake.captures)
            assertEquals(listOf(touch), h.sentTimestamps())
        }
    }

    @Test
    fun `closing with a pending batch sends nothing after the uninstall`() {
        val persisted = RecordingQueue()
        withTouchBatching(persisted = persisted) { h ->
            h.touch()
            val executorBusy = CountDownLatch(1)
            h.executor.submit { executorBusy.await(10, TimeUnit.SECONDS) }
            // What PostHog.close() does: stop the recorder, then uninstall the integrations.
            h.sut.stop()
            h.sut.uninstall()
            executorBusy.countDown()
            h.elapse(EVENT_BATCH_MAX_MS)

            assertEquals(0, h.fake.captures)
            assertTrue(persisted.records.isEmpty())
        }
    }

    @Test
    fun `a batch from before a new setup is dropped although the client and session are kept`() {
        val persisted = RecordingQueue()
        withTouchBatching(persisted = persisted) { h ->
            h.touch()
            val client = ReflectionHelpers.getField<PostHogInterface>(h.sut, "postHog")
            // close() and setup() again, with the same client and session but a new replay queue.
            h.sut.uninstall()
            h.config.replayQueueHolder =
                PostHogReplayQueue(
                    h.config,
                    RecordingQueue(),
                    tmpDir.newFolder().absolutePath,
                    createReplayExecutor(),
                )
            h.sut.install(client)
            h.sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(h.sut.isActive())
            h.elapse(TOUCH_IDLE_MS)

            assertEquals(0, h.fake.captures)
        }
    }

    @Test
    fun `pending touches at a stop are dropped if the session changes before the send runs`() {
        withTouchBatching { h ->
            h.touch()
            val executorBusy = CountDownLatch(1)
            h.executor.submit { executorBusy.await(10, TimeUnit.SECONDS) }
            h.sut.stop()
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            executorBusy.countDown()
            h.elapse(TOUCH_IDLE_MS)

            assertEquals(0, h.fake.captures)
        }
    }

    @Test
    fun `stopping after the first remote config turned replay off does not send the pending touches`() {
        withTouchBatching(awaitingFirstRemoteConfig = true) { h ->
            h.touch()
            val remoteConfig = h.config.remoteConfigHolder!!
            whenever(remoteConfig.isSessionReplayFlagActive()).thenReturn(false)
            whenever(remoteConfig.hasRemoteConfigFetched()).thenReturn(true)
            h.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            h.sut.stop()
            h.elapse(TOUCH_IDLE_MS)

            assertEquals(0, h.fake.captures)
        }
    }

    @Test
    fun `a replay flag turned off between a stop and its send drops the pending touches`() {
        withTouchBatching { h ->
            h.touch()
            val executorBusy = CountDownLatch(1)
            h.executor.submit { executorBusy.await(10, TimeUnit.SECONDS) }
            h.sut.stop()
            whenever(h.config.remoteConfigHolder!!.isSessionReplayFlagActive()).thenReturn(false)
            executorBusy.countDown()
            awaitReplayExecutors()

            assertEquals(0, h.fake.captures)
        }
    }

    @Test
    fun `stopping while the first remote config is pending does not send the pending touches`() {
        withTouchBatching(awaitingFirstRemoteConfig = true) { h ->
            h.touch()
            h.sut.stop()
            awaitReplayExecutors()

            assertEquals(0, h.fake.captures)
        }
    }

    @Test
    fun `pending touches are dropped when the first remote config turns replay off`() {
        withTouchBatching(awaitingFirstRemoteConfig = true) { h ->
            h.touch()
            val remoteConfig = h.config.remoteConfigHolder!!
            whenever(remoteConfig.isSessionReplayFlagActive()).thenReturn(false)
            whenever(remoteConfig.hasRemoteConfigFetched()).thenReturn(true)
            h.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(h.sut.isActive())

            h.elapse(TOUCH_IDLE_MS)
            assertEquals(0, h.fake.captures)
        }
    }

    @Test
    fun `the app going to the background sends the buffered touches`() {
        withTouchBatching { h ->
            h.config.addIntegration(h.sut)
            val lifecycle = PostHogLifecycleObserverIntegration(context, h.config, MainHandler(), FakeLifecycle(Lifecycle.State.STARTED))
            val touch = h.touch()
            lifecycle.onStop(mock<LifecycleOwner>())
            awaitReplayExecutors()

            assertEquals(1, h.fake.captures)
            assertEquals(listOf(touch), h.sentTimestamps())
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `critical memory pressure sends the pending touches to the replay queue`() {
        withTouchBatching { h ->
            val touch = h.touch()
            assertEquals(0, h.fake.captures)

            // The app dispatches it to the callbacks registered with it.
            ApplicationProvider.getApplicationContext<Application>().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            awaitReplayExecutors()

            assertEquals(1, h.fake.captures)
            assertEquals(listOf(touch), h.sentTimestamps())
        }
    }

    @Test
    fun `a touch batch is stamped with its first touch time`() {
        withTouchBatching { h ->
            val first = h.touch()
            h.elapse(300)
            h.touch(MotionEvent.ACTION_UP)
            h.elapse(TOUCH_IDLE_MS)

            assertEquals(Date(first), h.fake.timestamp)
        }
    }

    @Test
    fun `captureTouches initially false skips collection without stopping dispatch or replay`() {
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        config.sessionReplayConfig.captureTouches = false
        val executor = QueuedReplayExecutor(createReplayExecutor())
        val dateCalls = AtomicInteger(0)
        val sut = PostHogReplayIntegration(ApplicationProvider.getApplicationContext(), config, MainHandler(), executor)
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            sut.start(resumeCurrent = true)
            config.dateProvider = CountingDateProvider(dateCalls)
            dispatchTouch(sut)
            dispatchTouch(sut, MotionEvent.ACTION_UP)
            assertTrue(sut.isActive())
            assertEquals(0, executor.tasks.size, "Disabled touches must not queue coordinate capture")
            assertEquals(0, dateCalls.get())
            assertEquals(0, fake.captures)
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onSessionIdChanged starts replay when previously inactive and sampling passes`() {
        // The prior session may have been sampled out; rotation must re-evaluate sampling and
        // start replay even though isSessionReplayActive was false.
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val fake = createPostHogFake()
        fake.sessionReplayActive = false
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    private fun requestStop(sut: PostHogReplayIntegration) {
        // as PostHog.stopSessionReplay() does
        sut.onStopRequested()
        sut.stop()
    }

    @Test
    fun `under React Native a remote config refresh does not restart a recorder JS stopped`() {
        PostHogSessionManager.isReactNative = true

        for (automaticReplay in listOf(false, true)) {
            val sessionId = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionId)
            val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true, sessionReplay = automaticReplay))
            val postHog = mock<PostHogInterface>()
            whenever(postHog.getSessionId()).thenReturn(sessionId)
            sut.install(postHog)

            try {
                sut.start(resumeCurrent = true)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(sut.isActive(), "setup; automaticReplay=$automaticReplay")

                // JS found the session no longer eligible and stopped the recorder.
                requestStop(sut)
                sut.onRemoteConfig()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(sut.isActive(), "native refresh overrode the JS stop; automaticReplay=$automaticReplay")

                // Only the JS layer's next start resumes it.
                sut.start(resumeCurrent = true)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(sut.isActive(), "JS start; automaticReplay=$automaticReplay")
            } finally {
                sut.uninstall()
            }
        }
    }

    @Test
    fun `under React Native a start request lets a later remote config resume a JS stopped recorder`() {
        PostHogSessionManager.isReactNative = true

        val sessionId = UUID.randomUUID()
        PostHogSessionManager.setSessionId(sessionId)
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(sessionId)
        sut.install(postHog)

        try {
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())

            // JS found the session no longer eligible and stopped the recorder.
            requestStop(sut)
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive(), "the JS stop must hold until JS asks again")

            // JS asks to start; the request itself lifts the stop even if the gates refuse right now.
            sut.onStartRequested()
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive(), "the later automatic start must go through after the JS request")
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `under React Native an uninstall clears the JS stop so a reinstall can start automatically`() {
        PostHogSessionManager.isReactNative = true

        val sessionId = UUID.randomUUID()
        PostHogSessionManager.setSessionId(sessionId)
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(sessionId)
        sut.install(postHog)

        try {
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            requestStop(sut)
            assertFalse(sut.isActive())

            // A fresh install (e.g. the JS SDK re-initialized) starts without the old JS stop.
            sut.uninstall()
            sut.install(postHog)
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive(), "the stop latch must not outlive the installation")
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `under React Native a stop re-applied after a reinstall holds every automatic start until JS asks again`() {
        PostHogSessionManager.isReactNative = true

        val sessionId = UUID.randomUUID()
        PostHogSessionManager.setSessionId(sessionId)
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)

        try {
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            requestStop(sut)

            // optOut uninstalls and optIn reinstalls; the SDK then repeats the stop request JS had made,
            // on a recorder that never started in this installation.
            sut.uninstall()
            sut.install(postHog)
            sut.onStopRequested()

            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive(), "a remote config refresh overrode the re-applied JS stop")

            sut.onEvent("purchase", emptyMap())
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive(), "a captured event overrode the re-applied JS stop")

            PostHogSessionManager.setSessionId(UUID.randomUUID())
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive(), "a session change overrode the re-applied JS stop")

            // JS asks to start; from then on automatic starts go through again.
            sut.onStartRequested()
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive(), "the later automatic start must go through after the JS request")
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `a remote config refresh does not restart a recorder the app stopped`() {
        val sessionId = UUID.randomUUID()
        PostHogSessionManager.setSessionId(sessionId)
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(sessionId)
        sut.install(postHog)

        try {
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            requestStop(sut)

            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive(), "a refresh overrode the app's stop")

            // Only the app's next start request lifts the stop.
            sut.onStartRequested()
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `a trigger group event does not restart a recorder the app stopped`() {
        val sut = getSut(triggerGroupsEventConfig(permitted = true, localSamplingPasses = true))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)

        try {
            PostHogSessionManager.startSession()
            sut.onEvent("checkout_started", mapOf("plan" to "pro"))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive(), "setup")
            requestStop(sut)

            sut.onEvent("checkout_started", mapOf("plan" to "pro"))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive(), "same session")

            PostHogSessionManager.setSessionId(UUID.randomUUID())
            sut.onSessionIdChanged()
            sut.onEvent("checkout_started", mapOf("plan" to "pro"))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive(), "new session")
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `trigger group events are not matched while replay is explicitly stopped`() {
        val config = triggerGroupsEventConfig(permitted = true, localSamplingPasses = true)
        val remoteConfig = config.remoteConfigHolder!!
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            requestStop(sut)

            sut.onEvent("checkout_started", mapOf("plan" to "pro"))
            shadowOf(Looper.getMainLooper()).idle()
            verify(remoteConfig, never()).onSessionRecordingTriggerEvent(any(), any(), any())
            assertFalse(sut.isActive())

            sut.onStartRequested()
            sut.onEvent("checkout_started", mapOf("plan" to "pro"))
            shadowOf(Looper.getMainLooper()).idle()
            verify(remoteConfig).onSessionRecordingTriggerEvent(any(), any(), any())
            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `an internal stop lets a remote config refresh resume`() {
        val sessionId = UUID.randomUUID()
        PostHogSessionManager.setSessionId(sessionId)
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(sessionId)
        sut.install(postHog)

        try {
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            sut.stop()
            assertFalse(sut.isActive())

            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun `queued session rotation respects newly loaded event triggers`() {
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            assertFalse(sut.isActive())

            // Config resolves after the restart is queued but before it runs on main.
            whenever(config.remoteConfigHolder!!.getEventTriggers()).thenReturn(setOf("checkout_started"))
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive(), "Queued restart must wait for the newly configured trigger")

            sut.onEvent("checkout_started", null)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onSessionIdChanged stops then starts replay when active and sampling passes`() {
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            assertTrue(sut.isActive())
            val view = View(ApplicationProvider.getApplicationContext())
            val status = ViewTreeSnapshotStatus(mock<NextDrawListener>(), sentFullSnapshot = true, sentMetaEvent = true)
            sut.decorViews[view] = status

            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
            assertFalse(status.sentFullSnapshot, "Restart must require a new keyframe")
            assertFalse(status.sentMetaEvent)
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onSessionIdChanged stops replay when sampling fails`() {
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = false))
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            assertTrue(sut.isActive())

            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onSessionIdChanged stops replay when session is cleared`() {
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            assertTrue(sut.isActive())

            // Clear the session, then fire onSessionIdChanged — peekSessionId returns null.
            PostHogSessionManager.endSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onSessionIdChanged does not start replay when flag is disabled`() {
        val sut = getSut(configWithSampling(flagActive = false, samplingPasses = true))
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onSessionIdChanged does not auto-start replay when config sessionReplay is false`() {
        // config.sessionReplay is the master switch — even if remote flag and sampling both
        // pass, we must not auto-start replay if the customer disabled it at config level.
        val sut =
            getSut(
                configWithSampling(
                    flagActive = true,
                    samplingPasses = true,
                    sessionReplay = false,
                ),
            )
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onSessionIdChanged keeps manually active replay running when config sessionReplay is false`() {
        val sut =
            getSut(
                configWithSampling(
                    flagActive = true,
                    samplingPasses = true,
                    sessionReplay = false,
                ),
            )
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            assertTrue(sut.isActive())

            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onSessionIdChanged stops automatically started replay after config sessionReplay turns false`() {
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        val sut = getSut(config)
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            assertTrue(sut.isActive())

            config.sessionReplay = false
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `manual replay start survives queued session change when config sessionReplay is false`() {
        val sut =
            getSut(
                configWithSampling(
                    flagActive = true,
                    samplingPasses = true,
                    sessionReplay = false,
                ),
            )
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()

            // Mirror PostHog.startSessionReplay(resumeCurrent = false): session changes notify
            // replay before the explicit manual start, while re-initialization is queued on main.
            PostHogSessionManager.endSession()
            sut.onSessionIdChanged()
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            sut.start(resumeCurrent = false)

            assertTrue(sut.isActive())
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `manually started replay resumes after the session is cleared and a new one starts`() {
        val sut =
            getSut(
                configWithSampling(
                    flagActive = true,
                    samplingPasses = true,
                    sessionReplay = false,
                ),
            )
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = false)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())

            // Backgrounded past the inactivity window: the session is cleared and recording stops.
            PostHogSessionManager.endSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive())

            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `explicit stop of a manually started replay is not resumed by a rotation`() {
        val sut =
            getSut(
                configWithSampling(
                    flagActive = true,
                    samplingPasses = true,
                    sessionReplay = false,
                ),
            )
        val fake = createPostHogFake()
        sut.install(fake)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = false)
            shadowOf(Looper.getMainLooper()).idle()
            sut.stop()

            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `trigger started replay does not resume on a session the trigger has not activated`() {
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { isSessionReplayFlagActive() } doReturn true
                on { makeSamplingDecision(any()) } doReturn true
                on { getEventTriggers() } doReturn setOf("checkout_started")
                on { hasRemoteConfigFetched() } doReturn true
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                remoteConfigHolder = remoteConfig
                sessionReplay = true
            }
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.onEvent("checkout_started", null)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())

            // Rotating into a session the trigger has not matched must stop recording, and remote
            // config must not resume it behind the trigger gate.
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive())

            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `remote config with unchanged event triggers keeps a trigger started recording`() {
        val cachedTriggers = linkedSetOf("checkout_started", "deep_link_failed")
        val cases =
            listOf(
                "same order" to cachedTriggers,
                "reordered" to linkedSetOf("deep_link_failed", "checkout_started"),
            )

        for ((name, liveTriggers) in cases) {
            val config = configWithSampling(flagActive = true, samplingPasses = true, triggers = cachedTriggers)
            val remoteConfig = config.remoteConfigHolder!!
            // Cached config only: the live fetch has not completed yet.
            whenever(remoteConfig.hasRemoteConfigFetched()).thenReturn(false)
            val sut = getSut(config)
            val postHog = mock<PostHogInterface>()
            whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
            sut.install(postHog)
            try {
                PostHogSessionManager.startSession()
                val sessionId = PostHogSessionManager.peekSessionId()
                sut.onEvent("deep_link_failed", null)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(sut.isActive(), name)

                whenever(remoteConfig.getEventTriggers()).thenReturn(liveTriggers)
                sut.onRemoteConfig()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(sut.isActive(), "first live config stopped the recording ($name)")

                sut.onRemoteConfig()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(sut.isActive(), "later config reload stopped the recording ($name)")
                assertEquals(sessionId, PostHogSessionManager.peekSessionId(), name)
            } finally {
                sut.uninstall()
                PostHogSessionManager.endSession()
            }
        }
    }

    @Test
    fun `event trigger starts only when all replay gates pass`() {
        data class GateCase(
            val name: String,
            val localEnabled: Boolean = true,
            val flagActive: Boolean = true,
            val samplingPasses: Boolean = true,
            val triggerMatches: Boolean = true,
            val expectedActive: Boolean = false,
        )

        val cases =
            listOf(
                GateCase("flag off, trigger not matched", flagActive = false, triggerMatches = false),
                GateCase("flag off, trigger matched", flagActive = false),
                GateCase("flag on, trigger not matched", triggerMatches = false),
                GateCase("all gates pass", expectedActive = true),
                GateCase("local switch off", localEnabled = false),
                GateCase("sampled out", samplingPasses = false),
            )

        for (case in cases) {
            val config =
                configWithSampling(
                    flagActive = case.flagActive,
                    samplingPasses = case.samplingPasses,
                    sessionReplay = case.localEnabled,
                    triggers = setOf("checkout_started"),
                )
            val sut = getSut(config)
            val postHog = mock<PostHogInterface>()
            whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
            sut.install(postHog)
            try {
                PostHogSessionManager.startSession()
                sut.onEvent(if (case.triggerMatches) "checkout_started" else "product_viewed", null)
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals(case.expectedActive, sut.isActive(), case.name)
            } finally {
                sut.uninstall()
                PostHogSessionManager.endSession()
            }
        }
    }

    @Test
    fun `event trigger starts a manually requested recording while the master switch is off`() {
        val config =
            configWithSampling(
                flagActive = true,
                samplingPasses = true,
                sessionReplay = false,
                triggers = setOf("checkout_started"),
            )
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            // The trigger gate defers this start, but the intent must survive it.
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive())

            sut.onEvent("checkout_started", null)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `event trigger activation is retained when another gate initially rejects recording`() {
        val triggers = setOf("checkout_started")
        val localConfig =
            configWithSampling(
                flagActive = true,
                samplingPasses = true,
                sessionReplay = false,
                triggers = triggers,
            )
        val linkedFlag = AtomicBoolean(false)
        val linkedFlagConfig = configWithSampling(flagActive = false, samplingPasses = true, triggers = triggers)
        whenever(linkedFlagConfig.remoteConfigHolder!!.isSessionReplayFlagActive()).thenAnswer { linkedFlag.get() }
        val sampling = AtomicBoolean(false)
        val samplingConfig = configWithSampling(flagActive = true, samplingPasses = false, triggers = triggers)
        whenever(samplingConfig.remoteConfigHolder!!.makeSamplingDecision(any())).thenAnswer { sampling.get() }
        val cases =
            listOf(
                Triple("master switch", localConfig) { localConfig.sessionReplay = true },
                Triple("linked flag", linkedFlagConfig) { linkedFlag.set(true) },
                Triple("sampling", samplingConfig) { sampling.set(true) },
            )

        for ((name, config, openGate) in cases) {
            val sut = getSut(config)
            val postHog = mock<PostHogInterface>()
            whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
            sut.install(postHog)
            try {
                PostHogSessionManager.startSession()
                sut.onEvent("checkout_started", null)
                assertFalse(sut.isActive(), "started before the $name gate opened")

                openGate()
                sut.onRemoteConfig()
                shadowOf(Looper.getMainLooper()).idle()

                assertTrue(sut.isActive(), "did not reuse trigger activation after the $name gate opened")
            } finally {
                sut.uninstall()
                PostHogSessionManager.endSession()
            }
        }
    }

    @Test
    fun `restart queued by a session change does not run after uninstall`() {
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()

            // e.g. optOut uninstalls before the queued restart runs on main
            sut.uninstall()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `restart after reinstall keeps a manual start waiting for an event trigger`() {
        val config =
            configWithSampling(
                flagActive = true,
                samplingPasses = true,
                sessionReplay = false,
                triggers = setOf("checkout_started"),
            )
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)

            // opt-out uninstalls the integration; opt-in reinstalls it and starts a new session
            sut.uninstall()
            sut.install(postHog)
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = false)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive())

            sut.onEvent("checkout_started", null)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `explicit stop cancels a manual start waiting for an event trigger`() {
        val config =
            configWithSampling(
                flagActive = true,
                samplingPasses = true,
                sessionReplay = false,
                triggers = setOf("checkout_started"),
            )
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            assertFalse(sut.isActive())

            sut.stop()
            sut.onEvent("checkout_started", null)
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `concurrent local disable does not give an event trigger manual start provenance`() {
        val samplingStarted = CountDownLatch(1)
        val continueSampling = CountDownLatch(1)
        val config =
            configWithSampling(
                flagActive = true,
                samplingPasses = true,
                triggers = setOf("checkout_started"),
            )
        whenever(config.remoteConfigHolder!!.makeSamplingDecision(any())).thenAnswer {
            samplingStarted.countDown()
            assertTrue(continueSampling.await(2, TimeUnit.SECONDS))
            true
        }
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        val eventExecutor = Executors.newSingleThreadExecutor()
        try {
            PostHogSessionManager.startSession()
            val event = eventExecutor.submit { sut.onEvent("checkout_started", null) }
            assertTrue(samplingStarted.await(2, TimeUnit.SECONDS))

            config.sessionReplay = false
            continueSampling.countDown()
            event.get(2, TimeUnit.SECONDS)
            // The automatic start re-checks the master switch under the lock, so it loses.
            assertFalse(sut.isActive())

            // And nothing preserved it as a manual recording for the next reevaluation to resume.
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            continueSampling.countDown()
            eventExecutor.shutdownNow()
            sut.uninstall()
        }
    }

    @Test
    fun `clears buffer when PostHogReplayIntegration is installed`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)
        val replayQueue = createReplayQueue(config)
        config.replayQueueHolder = replayQueue
        replayQueue.add(createTestEvent("snapshot_1"))
        awaitReplayExecutors()
        assertEquals(1, replayQueue.bufferDepth)

        val sut = PostHogReplayIntegration(mock<Context>(), config, MainHandler())
        sut.install(mock<PostHogInterface>())
        awaitReplayExecutors()

        assertEquals(0, replayQueue.bufferDepth)

        sut.uninstall()
    }

    @Test
    fun `attempts buffer migration on background thread when minimum duration is met`() {
        val logger = RecordingLogger()
        val remoteConfig = mock<PostHogRemoteConfig>()
        whenever(remoteConfig.getRecordingMinimumDurationMs()).thenReturn(1L)
        whenever(remoteConfig.hasRemoteConfigFetched()).thenReturn(true)
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                this.logger = logger
                remoteConfigHolder = remoteConfig
            }
        val sut = PostHogReplayIntegration(mock<Context>(), config, MainHandler())
        sut.onRemoteConfig()
        val replayQueue = createReplayQueue(config)
        config.replayQueueHolder = replayQueue
        sut.install(mock<PostHogInterface>())
        // Min-duration migration only persists while recording is active.
        sut.start(resumeCurrent = true)
        replayQueue.add(createTestEvent("snapshot_1"))
        awaitReplayExecutors()
        Thread.sleep(10)
        val callerThreadName = Thread.currentThread().name
        replayQueue.add(createTestEvent("snapshot_2"))

        assertTrue(logger.awaitMigration(), "Timed out waiting for replay buffer migration")
        assertNotEquals(callerThreadName, logger.migrationThreadName)
        assertEquals("PostHogReplayThread", logger.migrationThreadName)
        sut.uninstall()
    }

    @Test
    fun `resets buffer state when session id changes`() {
        val logger = RecordingLogger()
        val remoteConfig = mock<PostHogRemoteConfig>()
        whenever(remoteConfig.getRecordingMinimumDurationMs()).thenReturn(1L)
        whenever(remoteConfig.hasRemoteConfigFetched()).thenReturn(true)
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                this.logger = logger
                remoteConfigHolder = remoteConfig
            }
        val firstSessionId = UUID.randomUUID()
        val secondSessionId = UUID.randomUUID()
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(firstSessionId)
        val sut = PostHogReplayIntegration(mock<Context>(), config, MainHandler())
        val replayQueue = createReplayQueue(config)
        config.replayQueueHolder = replayQueue
        PostHogSessionManager.setSessionId(firstSessionId)
        sut.install(postHog)
        sut.start(resumeCurrent = true)

        replayQueue.add(createTestEvent("snapshot_1"))
        awaitReplayExecutors()
        Thread.sleep(10)
        replayQueue.add(createTestEvent("snapshot_2"))

        assertTrue(logger.awaitMigration(), "Timed out waiting for replay buffer migration")
        assertEquals(2, replayQueue.bufferDepth)

        PostHogSessionManager.setSessionId(secondSessionId)
        whenever(postHog.getSessionId()).thenReturn(secondSessionId)
        sut.onSessionIdChanged()
        awaitReplayExecutors()

        assertEquals(0, replayQueue.bufferDepth)

        replayQueue.add(createTestEvent("snapshot_new_session"))
        awaitReplayExecutors()

        assertEquals(1, replayQueue.bufferDepth)
        sut.uninstall()
    }

    private data class RealQueueFixture(
        val sut: PostHogReplayIntegration,
        val replayQueue: PostHogReplayQueue,
        val innerQueue: PostHogQueue<PostHogEvent>,
        val config: PostHogAndroidConfig,
        val remoteConfig: PostHogRemoteConfig,
    )

    private fun createIntegrationWithRealQueue(
        flagActive: Boolean,
        hasFetched: Boolean,
        minimumDurationMs: Long? = null,
        sessionReplay: Boolean = true,
        samplingPasses: Boolean = true,
        preloadFeatureFlags: Boolean = true,
        integrationContext: Context = mock<Context>(),
        captureExecutor: ExecutorService? = null,
        beforeBufferMigrate: (() -> Unit)? = null,
    ): RealQueueFixture {
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { isSessionReplayFlagActive() } doReturn flagActive
                on { hasRemoteConfigFetched() } doReturn hasFetched
                on { makeSamplingDecision(any()) } doReturn samplingPasses
                on { getEventTriggers() } doReturn emptySet<String>()
                on { getRecordingMinimumDurationMs() } doReturn minimumDurationMs
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                remoteConfigHolder = remoteConfig
                this.sessionReplay = sessionReplay
                this.preloadFeatureFlags = preloadFeatureFlags
            }
        val storagePrefix = tmpDir.newFolder().absolutePath
        val executor = createReplayExecutor()
        val innerQueue =
            PostHogQueue(
                config,
                EndpointSpec.snapshot(config, PostHogApi(config), storagePrefix),
                executor,
            )
        val replayQueue = PostHogReplayQueue(config, innerQueue, storagePrefix, executor, beforeBufferMigrate)
        config.replayQueueHolder = replayQueue
        val sut = PostHogReplayIntegration(integrationContext, config, MainHandler(), captureExecutor ?: createReplayExecutor())
        return RealQueueFixture(sut, replayQueue, innerQueue, config, remoteConfig)
    }

    private fun awaitCondition(
        timeoutMs: Long = 2_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            if (System.nanoTime() > deadline) {
                error("Timed out waiting for condition")
            }
            Thread.sleep(10)
        }
    }

    private fun durationHoldFixture(minimum: java.util.concurrent.atomic.AtomicLong): Pair<RealQueueFixture, PostHogInterface> {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        whenever(fx.remoteConfig.hasSessionRecordingTriggerGroups()).thenReturn(true)
        whenever(fx.remoteConfig.hasPendingSessionRecordingTriggerGroups(any())).thenReturn(false)
        whenever(fx.remoteConfig.isSessionRecordingPermittedByTriggerGroups(any())).thenReturn(true)
        whenever(fx.remoteConfig.getSessionRecordingTriggerGroupsMinimumDurationMs(any()))
            .thenAnswer { minimum.get() }
        whenever(fx.remoteConfig.onSessionRecordingTriggerEvent(any(), any(), any())).thenReturn(true)
        val session = UUID.randomUUID()
        PostHogSessionManager.setSessionId(session)
        val client = mock<PostHogInterface>()
        whenever(client.getSessionId()).thenReturn(session)
        return fx to client
    }

    @Test
    fun `event releasing duration hold migrates opening buffer`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val (fx, client) = durationHoldFixture(minimum)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            minimum.set(0)
            fx.sut.onEvent("purchase", emptyMap())
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("later_incremental"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 3 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `event releasing duration hold after a stop migrates opening buffer when it resumes recording`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val (fx, client) = durationHoldFixture(minimum)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // The release must not run while the recorder is still stopped: the event resumes it first.
            fx.sut.stop()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(fx.sut.isActive())

            minimum.set(0)
            fx.sut.onEvent("purchase", emptyMap())
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fx.sut.isActive())
            fx.replayQueue.add(createTestEvent("later_incremental"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 3 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `event releasing duration hold for a session it may not record leaves the opening buffer unpersisted`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val (fx, client) = durationHoldFixture(minimum)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            fx.sut.stop()
            shadowOf(Looper.getMainLooper()).idle()

            minimum.set(0)
            whenever(fx.remoteConfig.isSessionRecordingPermittedByTriggerGroups(any())).thenReturn(false)
            fx.sut.onEvent("purchase", emptyMap())
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertFalse(fx.sut.isActive())
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `event keeping a positive duration hold leaves the opening buffer held`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val (fx, client) = durationHoldFixture(minimum)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()

            minimum.set(20_000)
            fx.sut.onEvent("purchase", emptyMap())
            awaitReplayExecutors()

            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `config reload lowering the minimum and excluding the session does not persist the held buffer`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val (fx, client) = durationHoldFixture(minimum)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            minimum.set(0)
            whenever(fx.remoteConfig.isSessionRecordingPermittedByTriggerGroups(any())).thenReturn(false)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `config reload lowering the minimum for a still permitted session migrates the held buffer`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val (fx, client) = durationHoldFixture(minimum)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            minimum.set(0)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `flags reload lowering the minimum for a still permitted session migrates the held buffer`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val (fx, client) = durationHoldFixture(minimum)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // e.g. a flag-leg group with no minimum activates on identify
            minimum.set(0)
            fx.sut.onFeatureFlagsLoaded()
            shadowOf(Looper.getMainLooper()).idle()

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    private fun remoteMinimumFixture(remoteMinimumMs: Long): Pair<RealQueueFixture, PostHogInterface> {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = remoteMinimumMs)
        val session = UUID.randomUUID()
        PostHogSessionManager.setSessionId(session)
        val client = mock<PostHogInterface>()
        whenever(client.getSessionId()).thenReturn(session)
        return fx to client
    }

    private fun startRecordingOpeningWindow(fx: RealQueueFixture) {
        fx.sut.start(resumeCurrent = true)
        shadowOf(Looper.getMainLooper()).idle()
        fx.replayQueue.add(createTestEvent("opening_meta"))
        fx.replayQueue.add(createTestEvent("opening_full"))
        awaitReplayExecutors()
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `minimum duration override above the remote minimum holds the buffer until the override elapses`() {
        val (fx, client) = remoteMinimumFixture(50)
        fx.sut.install(client)
        try {
            fx.sut.setSessionReplayMinimumDuration(400)
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            Thread.sleep(150)
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            Thread.sleep(300)
            fx.replayQueue.add(createTestEvent("later_incremental"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 3 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `lowering the minimum duration override releases the held buffer`() {
        val (fx, client) = remoteMinimumFixture(30_000)
        fx.sut.install(client)
        try {
            startRecordingOpeningWindow(fx)
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            fx.sut.setSessionReplayMinimumDuration(0)

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `a zero minimum duration override holds nothing despite a remote minimum`() {
        val (fx, client) = remoteMinimumFixture(30_000)
        fx.sut.install(client)
        try {
            fx.sut.setSessionReplayMinimumDuration(0)
            startRecordingOpeningWindow(fx)

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `clearing the minimum duration override goes back to the remote minimum`() {
        val (fx, client) = remoteMinimumFixture(50)
        fx.sut.install(client)
        try {
            fx.sut.setSessionReplayMinimumDuration(10_000)
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            Thread.sleep(150)
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            fx.sut.setSessionReplayMinimumDuration(null)

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `raising the minimum duration override does not hold snapshots again once released`() {
        val (fx, client) = remoteMinimumFixture(30_000)
        fx.sut.install(client)
        try {
            startRecordingOpeningWindow(fx)
            fx.sut.setSessionReplayMinimumDuration(0)
            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }

            fx.sut.setSessionReplayMinimumDuration(60_000)
            fx.replayQueue.add(createTestEvent("later_incremental"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 3 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `raising the minimum duration after snapshots persisted directly does not hold snapshots again`() {
        val (fx, client) = remoteMinimumFixture(0)
        fx.sut.install(client)
        try {
            startRecordingOpeningWindow(fx)
            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }

            fx.sut.setSessionReplayMinimumDuration(5000)
            fx.replayQueue.add(createTestEvent("later_incremental"))
            awaitReplayExecutors()
            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(3, fx.replayQueue.depth)

            val rotated = UUID.randomUUID()
            PostHogSessionManager.setSessionId(rotated)
            whenever(client.getSessionId()).thenReturn(rotated)
            fx.sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()
            assertEquals(3, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `a negative minimum duration override is ignored`() {
        val (fx, client) = remoteMinimumFixture(30_000)
        fx.sut.install(client)
        try {
            fx.sut.setSessionReplayMinimumDuration(0)
            fx.sut.setSessionReplayMinimumDuration(-1)
            startRecordingOpeningWindow(fx)

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `the minimum duration override survives a session rotation`() {
        val (fx, client) = remoteMinimumFixture(30_000)
        fx.sut.install(client)
        try {
            fx.sut.setSessionReplayMinimumDuration(0)
            val rotated = UUID.randomUUID()
            PostHogSessionManager.setSessionId(rotated)
            whenever(client.getSessionId()).thenReturn(rotated)
            fx.sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            startRecordingOpeningWindow(fx)

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    @OptIn(PostHogInternalReplayApi::class)
    fun `clearing the minimum duration override keeps native trigger groups deciding the minimum`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val (fx, client) = durationHoldFixture(minimum)
        fx.sut.install(client)
        try {
            startRecordingOpeningWindow(fx)

            fx.sut.setSessionReplayMinimumDuration(null)
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            minimum.set(0)
            fx.sut.onEvent("purchase", emptyMap())
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("later_incremental"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 3 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    // A flag turning off can leave every group pending: nothing is activated, so there is no minimum either.
    private fun stubPendingTriggerGroups(
        fx: RealQueueFixture,
        minimum: java.util.concurrent.atomic.AtomicLong,
        pending: AtomicBoolean,
    ) {
        whenever(fx.remoteConfig.hasPendingSessionRecordingTriggerGroups(any())).thenAnswer { pending.get() }
        whenever(fx.remoteConfig.isSessionRecordingPermittedByTriggerGroups(any())).thenAnswer { !pending.get() }
        whenever(fx.remoteConfig.getSessionRecordingTriggerGroupsMinimumDurationMs(any()))
            .thenAnswer { if (pending.get()) null else minimum.get() }
    }

    @Test
    fun `flags reload activating a pending trigger group resumes and migrates the opening buffer`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val pending = AtomicBoolean(false)
        val (fx, client) = durationHoldFixture(minimum)
        stubPendingTriggerGroups(fx, minimum, pending)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            pending.set(true)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(fx.sut.isActive())

            // the flag of a group with no minimum turns on; no remote config follows
            minimum.set(0)
            pending.set(false)
            fx.sut.onFeatureFlagsLoaded()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fx.sut.isActive())

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `event releasing duration hold after trigger groups went pending migrates opening buffer`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val pending = AtomicBoolean(false)
        val (fx, client) = durationHoldFixture(minimum)
        stubPendingTriggerGroups(fx, minimum, pending)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            // The pending state stops the recorder and erases the 30s minimum the window is held under.
            pending.set(true)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()
            assertFalse(fx.sut.isActive())
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            minimum.set(0)
            pending.set(false)
            fx.sut.onEvent("purchase", emptyMap())
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fx.sut.isActive())
            fx.replayQueue.add(createTestEvent("later_incremental"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 3 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `config reload resuming after trigger groups went pending migrates opening buffer`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val pending = AtomicBoolean(false)
        val (fx, client) = durationHoldFixture(minimum)
        stubPendingTriggerGroups(fx, minimum, pending)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            pending.set(true)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()
            assertFalse(fx.sut.isActive())
            assertEquals(2, fx.replayQueue.bufferDepth)

            // The reload only queues the resume on main, so the recorder is still stopped when it returns.
            minimum.set(0)
            pending.set(false)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fx.sut.isActive())
            fx.replayQueue.add(createTestEvent("later_incremental"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 3 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `config reload resuming with a positive minimum after trigger groups went pending keeps the opening buffer held`() {
        val minimum = java.util.concurrent.atomic.AtomicLong(30_000)
        val pending = AtomicBoolean(false)
        val (fx, client) = durationHoldFixture(minimum)
        stubPendingTriggerGroups(fx, minimum, pending)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()

            pending.set(true)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            minimum.set(20_000)
            pending.set(false)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertTrue(fx.sut.isActive())
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `explicit start after the minimum dropped while stopped migrates opening buffer`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = true,
                minimumDurationMs = 30_000,
                sessionReplay = false,
            )
        val session = UUID.randomUUID()
        PostHogSessionManager.setSessionId(session)
        val client = mock<PostHogInterface>()
        whenever(client.getSessionId()).thenReturn(session)
        fx.sut.install(client)
        try {
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            fx.replayQueue.add(createTestEvent("opening_meta"))
            fx.replayQueue.add(createTestEvent("opening_full"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // Automatic replay is off, so the reload may neither resume the stopped recorder nor release its window.
            fx.sut.stop()
            whenever(fx.remoteConfig.getRecordingMinimumDurationMs()).thenReturn(0L)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()
            assertFalse(fx.sut.isActive())
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fx.sut.isActive())
            fx.replayQueue.add(createTestEvent("later_incremental"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 3 }
        } finally {
            fx.sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `routes snapshots to buffer while awaiting first remote config`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        fx.sut.install(mock<PostHogInterface>())
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()

            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config with flag on migrates buffer to inner queue`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            Thread.sleep(5)
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            fx.sut.onRemoteConfig()

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(2, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config keeps manually started replay active when automatic replay is disabled`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = false,
                sessionReplay = false,
            )
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            Thread.sleep(5)
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            fx.sut.onRemoteConfig()

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
            assertTrue(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config with flag off clears buffer and stops recording`() {
        val fx = createIntegrationWithRealQueue(flagActive = false, hasFetched = false)
        fx.sut.install(mock<PostHogInterface>())
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            fx.replayQueue.add(createTestEvent("snapshot_1"))
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config flag off clears the buffer but leaves already-persisted events untouched`() {
        // Guards clearBuffer()'s scoping: a fresh-off resolve must drop the buffered opening window
        // WITHOUT touching events already persisted to the inner send queue. Seeding the inner queue
        // first makes a clearBuffer()->clear() regression (silent data loss) fail this test.
        val fx = createIntegrationWithRealQueue(flagActive = false, hasFetched = false)
        fx.sut.install(mock<PostHogInterface>())
        fx.sut.start(resumeCurrent = true)
        try {
            // Pre-seed the persisted inner queue as if earlier events had already been sent-queued.
            fx.innerQueue.add(createTestEvent("persisted_1"))
            fx.innerQueue.add(createTestEvent("persisted_2"))
            awaitCondition { fx.replayQueue.depth == 2 }

            fx.replayQueue.add(createTestEvent("buffered_1"))
            fx.replayQueue.add(createTestEvent("buffered_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            // The pre-existing persisted events survive — clearBuffer() only drops the buffer.
            assertEquals(2, fx.replayQueue.depth)
            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `onRemoteConfig stops active recording when flag turns off after config already fetched`() {
        val fx = createIntegrationWithRealQueue(flagActive = false, hasFetched = true)
        fx.sut.install(mock<PostHogInterface>())
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    private fun triggerGroupsConfig(
        pending: AtomicBoolean,
        permitted: AtomicBoolean,
    ): PostHogAndroidConfig {
        // The v1 sampling decision passes, so only the trigger group decision can refuse the start.
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        val remoteConfig = config.remoteConfigHolder!!
        whenever(remoteConfig.hasSessionRecordingTriggerGroups()).thenReturn(true)
        whenever(remoteConfig.hasPendingSessionRecordingTriggerGroups(any())).thenAnswer { pending.get() }
        whenever(remoteConfig.isSessionRecordingPermittedByTriggerGroups(any())).thenAnswer { permitted.get() }
        return config
    }

    @Test
    fun `explicit start respects a trigger group that sampled the session out`() {
        val sut = getSut(triggerGroupsConfig(pending = AtomicBoolean(false), permitted = AtomicBoolean(false)))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onRemoteConfig stops active recording when trigger groups become pending`() {
        val pending = AtomicBoolean(false)
        val permitted = AtomicBoolean(true)
        val sut = getSut(triggerGroupsConfig(pending, permitted))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            assertTrue(sut.isActive())

            // e.g. a flag-only group's flag reloads as false, or a config update adds an unmatched event
            pending.set(true)
            permitted.set(false)
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    // A real remote config, so the rotation runs through the real trigger group evaluation.
    private fun cachedTriggerGroupConfig(conditions: Map<String, Any?>): PostHogAndroidConfig =
        cachedTriggerGroupsConfig(listOf(mapOf("id" to "g1", "name" to "g1", "sampleRate" to 1.0, "conditions" to conditions)))

    private fun cachedTriggerGroupsConfig(groups: List<Map<String, Any?>>): PostHogAndroidConfig {
        val preferences = PostHogMemoryPreferences()
        preferences.setValue("sessionReplay", mapOf("endpoint" to "/s/", "version" to 2, "triggerGroups" to groups))
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, host = "http://localhost").apply {
                cachePreferences = preferences
                sessionReplay = true
            }
        config.remoteConfigHolder = PostHogRemoteConfig(config, PostHogApi(config), createReplayExecutor())
        return config
    }

    private val checkoutScreenGroup = mapOf("urls" to listOf(mapOf("url" to "checkout", "matching" to "regex")))

    private fun withCachedTriggerGroup(
        conditions: Map<String, Any?>,
        test: (PostHogReplayIntegration) -> Unit,
    ) = withInstalledSut(cachedTriggerGroupConfig(conditions), test)

    private fun withInstalledSut(
        config: PostHogAndroidConfig,
        test: (PostHogReplayIntegration) -> Unit,
    ) {
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            test(sut)
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    private fun rotateSession(sut: PostHogReplayIntegration) {
        PostHogSessionManager.setSessionId(UUID.randomUUID())
        sut.onSessionIdChanged()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun captureEvent(
        sut: PostHogReplayIntegration,
        event: String,
        properties: Map<String, Any> = emptyMap(),
    ) {
        sut.onEvent(event, properties)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun captureScreen(
        sut: PostHogReplayIntegration,
        name: String,
    ) = captureEvent(sut, "\$screen", mapOf("\$screen_name" to name))

    @Test
    fun `a session rotation leaves an event trigger group pending until a matching event`() {
        withCachedTriggerGroup(mapOf("events" to listOf(mapOf("name" to "purchase")))) { sut ->
            captureEvent(sut, "purchase")
            assertTrue(sut.isActive(), "session A")

            rotateSession(sut)
            assertFalse(sut.isActive(), "session B after the rotation")

            captureEvent(sut, "other")
            assertFalse(sut.isActive(), "session B after an event that does not match")

            captureEvent(sut, "purchase")
            assertTrue(sut.isActive(), "session B after the matching event")
        }
    }

    @Test
    fun `a session rotation on a matching screen records the new session without a new event`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "session A")

            rotateSession(sut)
            assertTrue(sut.isActive(), "session B")
        }
    }

    @Test
    fun `a session rotation on a screen that does not match stays pending`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            captureScreen(sut, "/checkout")
            captureScreen(sut, "/home")
            assertTrue(sut.isActive(), "session A")

            rotateSession(sut)
            assertFalse(sut.isActive(), "session B after the rotation")

            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "session B after the matching screen")
        }
    }

    @Test
    fun `v2 with no usable trigger group records nothing`() {
        withInstalledSut(cachedTriggerGroupsConfig(listOf(mapOf("id" to "", "sampleRate" to 0)))) { sut ->
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive(), "after the config")

            captureScreen(sut, "/checkout")
            requestStart(sut)
            assertFalse(sut.isActive(), "after an explicit start")
        }
    }

    @Test
    fun `an event of a new session before the session change records on the screen the app is on`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "session A")

            PostHogSessionManager.setSessionId(UUID.randomUUID())
            captureEvent(sut, "other")
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive(), "session B")
        }
    }

    @Test
    fun `a screen seen before an uninstall is not checked after the next install`() {
        val sut = getSut(cachedTriggerGroupConfig(checkoutScreenGroup))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "before the uninstall")

            // as optOut() does; the $screen events captured while opted out never reach replay
            sut.uninstall()
            sut.install(postHog)
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            requestStart(sut)
            assertFalse(sut.isActive(), "after the next install")

            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "after the next matching screen")
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    // A full SDK with a cached group that waits for a purchase event.
    private fun withPurchaseGroupSdk(
        optedOut: Boolean = false,
        sessionReplay: Boolean = false,
        test: (PostHog, PostHogReplayIntegration, PostHogAndroidConfig) -> Unit,
    ) {
        val preferences = PostHogMemoryPreferences()
        preferences.setValue(
            "sessionReplay",
            mapOf(
                "endpoint" to "/s/",
                "version" to 2,
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "g1",
                            "name" to "g1",
                            "sampleRate" to 1.0,
                            "conditions" to mapOf("events" to listOf(mapOf("name" to "purchase"))),
                        ),
                    ),
            ),
        )
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                cachePreferences = preferences
                preloadFeatureFlags = false
                this.sessionReplay = sessionReplay
                optOut = optedOut
            }
        val sut = getSut(config)
        config.addIntegration(sut)
        val core = PostHog.with(config) as PostHog
        try {
            idleMain()
            test(core, sut, config)
        } finally {
            core.close()
            PostHogSessionManager.endSession()
        }
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun PostHog.capturePurchase() {
        capture("purchase")
        idleMain()
    }

    private fun PostHog.startReplay() {
        startSessionReplay(resumeCurrent = true)
        idleMain()
    }

    private fun PostHogAndroidConfig.purchaseGroupPending(): Boolean =
        PostHogSessionManager.peekSessionId()?.toString()?.let {
            remoteConfigHolder?.hasPendingSessionRecordingTriggerGroups(it)
        } == true

    @Test
    fun `after opt-in a started replay records once a trigger group event comes`() {
        withPurchaseGroupSdk(optedOut = true) { core, sut, _ ->
            core.optIn()
            idleMain()

            core.startReplay()
            core.capturePurchase()
            assertTrue(sut.isActive())
        }
    }

    @Test
    fun `a started replay records once a trigger group event comes when the app never opted out`() {
        withPurchaseGroupSdk { core, sut, _ ->
            core.startReplay()
            core.capturePurchase()
            assertTrue(sut.isActive())
        }
    }

    @Test
    fun `with automatic replay off an event before the start does not activate a trigger group`() {
        withPurchaseGroupSdk { core, sut, config ->
            core.capturePurchase()
            assertTrue(config.purchaseGroupPending(), "after an event before the start")

            core.startReplay()
            assertFalse(sut.isActive(), "after the start")
            assertTrue(config.purchaseGroupPending(), "after the start")

            core.capturePurchase()
            assertTrue(sut.isActive(), "after an event after the start")
        }
    }

    @Test
    fun `with automatic replay on an event before any manual call activates a trigger group`() {
        withPurchaseGroupSdk(sessionReplay = true) { core, sut, _ ->
            core.capturePurchase()
            assertTrue(sut.isActive())
        }
    }

    private fun requestStart(sut: PostHogReplayIntegration) {
        // as PostHog.startSessionReplay(resumeCurrent = true) does
        sut.onStartRequested()
        sut.start(resumeCurrent = true)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a screen event is remembered while no trigger group is configured`() {
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        withInstalledSut(config) { sut ->
            val sessionId = PostHogSessionManager.peekSessionId().toString()
            val properties = mapOf("\$screen_name" to "/checkout")
            sut.onEvent("\$screen", properties)

            verify(config.remoteConfigHolder!!).rememberSessionRecordingScreen(sessionId, "\$screen", properties)
        }
    }

    @Test
    fun `a screen captured while replay is stopped is the screen the next session is checked against`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "session A")

            requestStop(sut)
            captureScreen(sut, "/home")
            rotateSession(sut)
            requestStart(sut)

            assertFalse(sut.isActive(), "session B")
        }
    }

    @Test
    fun `an explicit start checks the screen for a session that changed while replay was stopped`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "session A")

            requestStop(sut)
            rotateSession(sut)
            assertFalse(sut.isActive(), "session B while stopped")

            requestStart(sut)
            assertTrue(sut.isActive(), "session B after the start")
        }
    }

    @Test
    fun `an explicit start checks a matching screen captured while replay was stopped`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            captureScreen(sut, "/home")
            requestStop(sut)
            captureScreen(sut, "/checkout")
            assertFalse(sut.isActive(), "stopped")

            requestStart(sut)
            assertTrue(sut.isActive(), "after the start")
        }
    }

    @Test
    fun `an explicit start stays pending on a screen captured while stopped that does not match`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            requestStop(sut)
            captureScreen(sut, "/home")

            requestStart(sut)
            assertFalse(sut.isActive())
        }
    }

    @Test
    fun `an explicit start does not check a screen again that was evaluated live`() {
        val proPlanOnly = mapOf("properties" to listOf(mapOf("key" to "plan", "type" to "person", "value" to "pro")))
        val config = cachedTriggerGroupConfig(checkoutScreenGroup + proPlanOnly)
        withInstalledSut(config) { sut ->
            captureScreen(sut, "/checkout")
            assertFalse(sut.isActive(), "person filter not matched")

            config.remoteConfigHolder!!.setPersonPropertiesForFlags(mapOf("plan" to "pro"))
            requestStop(sut)
            requestStart(sut)
            assertFalse(sut.isActive(), "after the start")

            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "after the next screen event")
        }
    }

    private fun screenGroupJson(
        id: String,
        pattern: String,
    ) = """{"id":"$id","name":"$id","sampleRate":1.0,"conditions":{"urls":[{"url":"$pattern","matching":"regex"}]}}"""

    // Loads a /config response with the given trigger groups and delivers it to the integration.
    private fun loadTriggerGroups(
        http: MockWebServer,
        config: PostHogAndroidConfig,
        sut: PostHogReplayIntegration,
        vararg groups: String,
    ) {
        val sessionRecording = """{"endpoint":"/s/","version":2,"triggerGroups":[${groups.joinToString(",")}]}"""
        http.enqueue(MockResponse().setBody("""{"hasFeatureFlags":false,"sessionRecording":$sessionRecording}"""))
        config.remoteConfigHolder!!.loadRemoteConfig("distinct-id", anonymousId = null, groups = null)
        awaitReplayExecutors()
        sut.onRemoteConfig()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun withLiveRemoteConfig(
        cachedGroups: List<Map<String, Any?>>? = null,
        test: (MockWebServer, PostHogAndroidConfig, PostHogReplayIntegration) -> Unit,
    ) {
        val http = MockWebServer()
        http.start()
        try {
            val preferences = PostHogMemoryPreferences()
            cachedGroups?.let {
                preferences.setValue("sessionReplay", mapOf("endpoint" to "/s/", "version" to 2, "triggerGroups" to it))
            }
            val config =
                PostHogAndroidConfig(PROJECT_TOKEN, host = http.url("/").toString()).apply {
                    cachePreferences = preferences
                    sessionReplay = true
                }
            config.remoteConfigHolder = PostHogRemoteConfig(config, PostHogApi(config), createReplayExecutor())
            withInstalledSut(config) { sut -> test(http, config, sut) }
        } finally {
            http.shutdown()
        }
    }

    @Test
    fun `a matching screen before the first trigger group config records once the config arrives`() {
        withLiveRemoteConfig { http, config, sut ->
            captureScreen(sut, "/checkout")
            assertFalse(sut.isActive(), "before the config")

            loadTriggerGroups(http, config, sut, screenGroupJson("g1", "checkout"))
            assertTrue(sut.isActive(), "after the config")
        }
    }

    @Test
    fun `a screen that does not match stays pending after the trigger group config arrives`() {
        withLiveRemoteConfig { http, config, sut ->
            captureScreen(sut, "/home")

            loadTriggerGroups(http, config, sut, screenGroupJson("g1", "checkout"))
            assertFalse(sut.isActive(), "after the config")

            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "after the matching screen")
        }
    }

    @Test
    fun `a config reload that adds a matching trigger group records without a new event`() {
        val homeGroup =
            mapOf(
                "id" to "g1",
                "name" to "g1",
                "sampleRate" to 1.0,
                "conditions" to mapOf("urls" to listOf(mapOf("url" to "home", "matching" to "regex"))),
            )
        withLiveRemoteConfig(cachedGroups = listOf(homeGroup)) { http, config, sut ->
            captureScreen(sut, "/checkout")
            assertFalse(sut.isActive(), "evaluated live, no group matches")

            loadTriggerGroups(http, config, sut, screenGroupJson("g1", "home"), screenGroupJson("g2", "checkout"))
            assertTrue(sut.isActive(), "after the reload")
        }
    }

    @Test
    fun `a trigger group load while replay is stopped activates nothing until the next start`() {
        val homeGroup =
            mapOf(
                "id" to "g1",
                "name" to "g1",
                "sampleRate" to 1.0,
                "conditions" to mapOf("urls" to listOf(mapOf("url" to "home", "matching" to "regex"))),
            )
        withLiveRemoteConfig(cachedGroups = listOf(homeGroup)) { http, config, sut ->
            val sessionId = PostHogSessionManager.peekSessionId().toString()
            captureScreen(sut, "/checkout")
            requestStop(sut)

            loadTriggerGroups(http, config, sut, screenGroupJson("g1", "home"), screenGroupJson("g2", "checkout"))
            assertFalse(config.remoteConfigHolder!!.isSessionRecordingPermittedByTriggerGroups(sessionId), "while stopped")
            assertFalse(sut.isActive(), "while stopped")

            requestStart(sut)
            assertTrue(sut.isActive(), "after the start")
        }
    }

    private fun rotateSessionByScreenEvent(
        sut: PostHogReplayIntegration,
        name: String,
    ) {
        PostHogSessionManager.withScreenCaptureInFlight { rotateSession(sut) }
        captureScreen(sut, name)
    }

    @Test
    fun `a screen event that rotates the session is not checked against the screen the app left`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            captureScreen(sut, "/checkout")
            assertTrue(sut.isActive(), "session A")

            rotateSessionByScreenEvent(sut, "/home")
            assertFalse(sut.isActive(), "session B")

            // a later decision point must not fall back to the screen the app left
            requestStart(sut)
            assertFalse(sut.isActive(), "session B after a start")
        }
    }

    @Test
    fun `a screen event that rotates the session activates on its own screen`() {
        withCachedTriggerGroup(checkoutScreenGroup) { sut ->
            captureScreen(sut, "/home")
            assertFalse(sut.isActive(), "session A")

            rotateSessionByScreenEvent(sut, "/checkout")
            assertTrue(sut.isActive(), "session B")
        }
    }

    // An event-leg group that samples the session in (group rate 1.0); the local sample rate
    // must still cap it, exactly as makeSamplingDecision does under v2.
    private fun triggerGroupsEventConfig(
        permitted: Boolean,
        localSamplingPasses: Boolean,
    ): PostHogAndroidConfig {
        val config = configWithSampling(flagActive = true, samplingPasses = localSamplingPasses)
        val remoteConfig = config.remoteConfigHolder!!
        whenever(remoteConfig.hasSessionRecordingTriggerGroups()).thenReturn(true)
        whenever(remoteConfig.hasPendingSessionRecordingTriggerGroups(any())).thenReturn(false)
        whenever(remoteConfig.isSessionRecordingPermittedByTriggerGroups(any())).thenReturn(permitted)
        whenever(remoteConfig.onSessionRecordingTriggerEvent(any(), any(), any())).thenReturn(true)
        return config
    }

    @Test
    fun `trigger group event does not start recording when the local sample rate refuses the session`() {
        val sut = getSut(triggerGroupsEventConfig(permitted = true, localSamplingPasses = false))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.onEvent("checkout_started", mapOf("plan" to "pro"))
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `trigger group event starts recording when the local sample rate permits the session`() {
        val sut = getSut(triggerGroupsEventConfig(permitted = true, localSamplingPasses = true))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.onEvent("checkout_started", mapOf("plan" to "pro"))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `explicit start respects the local sample rate under trigger groups`() {
        val sut = getSut(triggerGroupsEventConfig(permitted = true, localSamplingPasses = false))
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `onRemoteConfig keeps manually started replay active when automatic replay is disabled`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = true,
                sessionReplay = false,
            )
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    // Manual-start integration whose remote config sampling decision can be made to call stop()
    // on the way through, landing the app's stop() between an automatic start's outside-the-lock
    // gate and its claim.
    private fun installStopRacingSut(
        samplingPasses: AtomicBoolean,
        stopDuringGate: AtomicReference<PostHogReplayIntegration?>,
        triggers: Set<String> = emptySet(),
        sessionId: () -> UUID?,
    ): PostHogReplayIntegration {
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { isSessionReplayFlagActive() } doReturn true
                on { getEventTriggers() } doReturn triggers
                on { hasRemoteConfigFetched() } doReturn true
            }
        whenever(remoteConfig.makeSamplingDecision(any())).thenAnswer {
            stopDuringGate.getAndSet(null)?.stop()
            samplingPasses.get()
        }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                remoteConfigHolder = remoteConfig
                sessionReplay = false
            }
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { sessionId() }
        sut.install(postHog)
        return sut
    }

    @Test
    fun `explicit stop racing a remote config resume wins when automatic replay is disabled`() {
        val samplingPasses = AtomicBoolean(true)
        val stopDuringGate = AtomicReference<PostHogReplayIntegration?>(null)
        val sessionId = UUID.randomUUID()
        val sut = installStopRacingSut(samplingPasses, stopDuringGate) { sessionId }
        try {
            sut.start(resumeCurrent = true)
            assertTrue(sut.isActive())

            // Internal stop that keeps the manual-start marker.
            samplingPasses.set(false)
            sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive())

            samplingPasses.set(true)
            sut.onRemoteConfig()
            stopDuringGate.set(sut)
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `explicit stop racing a session rotation restart wins when automatic replay is disabled`() {
        val samplingPasses = AtomicBoolean(true)
        val stopDuringGate = AtomicReference<PostHogReplayIntegration?>(null)
        val sut = installStopRacingSut(samplingPasses, stopDuringGate) { PostHogSessionManager.peekSessionId() }
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = false)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())

            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            sut.onSessionIdChanged()
            stopDuringGate.set(sut)
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `explicit stop racing an event trigger start wins when automatic replay is disabled`() {
        val samplingPasses = AtomicBoolean(true)
        val stopDuringGate = AtomicReference<PostHogReplayIntegration?>(null)
        val sut =
            installStopRacingSut(samplingPasses, stopDuringGate, triggers = setOf("checkout_started")) {
                PostHogSessionManager.peekSessionId()
            }
        try {
            PostHogSessionManager.startSession()
            sut.start(resumeCurrent = true)
            assertFalse(sut.isActive())

            stopDuringGate.set(sut)
            sut.onEvent("checkout_started", null)

            assertFalse(sut.isActive())
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `onRemoteConfig stops automatically started replay after automatic replay is disabled`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.config.sessionReplay = false
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `onRemoteConfig resumes recording when flag turns on and recording inactive`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            assertFalse(fx.sut.isActive())

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config flag on under min duration keeps buffering instead of flushing`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = false,
                minimumDurationMs = 60_000L,
            )
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            Thread.sleep(5)
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            // Flag on but session is far under the 60s minimum: the opening window must stay buffered
            // (handed to the min-duration gate), not be force-flushed to the persisted queue.
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
            assertTrue(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `resolved masking flags are local OR server`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        for (local in listOf(true, false)) {
            for (server in listOf(true, false)) {
                fx.config.sessionReplayConfig.maskAllTextInputs = local
                fx.config.sessionReplayConfig.maskAllImages = local
                whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(server)
                whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(server)

                assertEquals(local || server, fx.sut.resolvedMaskAllTextInputs(), "text local=$local server=$server")
                assertEquals(local || server, fx.sut.resolvedMaskAllImages(), "images local=$local server=$server")
            }
        }
    }

    private class MessagesLogger : PostHogLogger {
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun log(message: String) {
            messages.add(message)
        }

        override fun isEnabled(): Boolean = true
    }

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `server masking is logged once per flag when local is off`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        val logger = MessagesLogger()
        fx.config.logger = logger
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        fx.config.sessionReplayConfig.maskAllImages = false
        whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
        whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)

        repeat(3) {
            fx.sut.resolvedMaskAllTextInputs()
            fx.sut.resolvedMaskAllImages()
        }

        val notices = logger.messages.filter { it.startsWith("[Session Replay] The project setting turns on") }
        assertEquals(
            listOf(
                "[Session Replay] The project setting turns on maskAllTextInputs, which is off in the app config. Masking stays on.",
                "[Session Replay] The project setting turns on maskAllImages, which is off in the app config. Masking stays on.",
            ),
            notices,
        )
    }

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `server masking is not logged when local is on`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        val logger = MessagesLogger()
        fx.config.logger = logger
        whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
        whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)

        assertTrue(fx.sut.resolvedMaskAllTextInputs())
        assertTrue(fx.sut.resolvedMaskAllImages())

        assertTrue(logger.messages.none { it.startsWith("[Session Replay] The project setting turns on") })
    }

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `a migrate racing a masking drop does not persist the dropped snapshots`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fx.config.logger =
            object : PostHogLogger {
                override fun log(message: String) {
                    if (Thread.currentThread().name == "dropper" &&
                        message.startsWith("[Session Replay] A mask flag turned on")
                    ) {
                        entered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
                }

                override fun isEnabled(): Boolean = true
            }
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            bufferTwoSnapshots(fx)
            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            val dropper = Thread({ fx.sut.resolvedMaskAllTextInputs() }, "dropper")
            dropper.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            // The migrate runs while the dropping thread is still inside the drop.
            fx.replayQueue.migrateBufferToQueue()
            awaitReplayExecutors()
            val persistedDuringDrop = fx.replayQueue.depth

            release.countDown()
            dropper.join(5000)
            awaitReplayExecutors()
            awaitReplayExecutors()

            assertEquals(0, persistedDuringDrop, "unmasked buffered frames reached the replay queue mid-drop")
        } finally {
            release.countDown()
            fx.sut.uninstall()
        }
    }

    private fun addStamped(
        fx: RealQueueFixture,
        masking: ReplayCaptureMasking,
        name: String,
    ) {
        val local = ReflectionHelpers.getField<ThreadLocal<ReplayCaptureMasking?>>(fx.sut, "captureMasking")
        local.set(masking)
        try {
            fx.replayQueue.add(createTestEvent(name))
        } finally {
            local.remove()
        }
    }

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `a stale in-flight snapshot does not re-lower the armed masking and drop masked snapshots again`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = 60_000L)
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        val logger = MessagesLogger()
        fx.config.logger = logger
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            assertTrue(fx.sut.resolvedMaskAllTextInputs())
            awaitReplayExecutors()
            val gen = ReflectionHelpers.getField<AtomicInteger>(fx.sut, "maskingGeneration").get()
            addStamped(fx, ReplayCaptureMasking(gen, maskAllText = true, maskAllImages = true), "masked_A")
            awaitReplayExecutors()
            assertEquals(1, fx.replayQueue.bufferDepth, "masked frame buffered")

            // Collected under generation 0 with text unmasked, enqueued after the drop: the queue discards it.
            addStamped(fx, ReplayCaptureMasking(gen - 1, maskAllText = false, maskAllImages = true), "stale_S")
            awaitReplayExecutors()
            assertEquals(1, fx.replayQueue.bufferDepth, "stale frame not discarded")

            fx.sut.resolvedMaskAllTextInputs()
            awaitReplayExecutors()
            awaitReplayExecutors()

            val drops = logger.messages.count { it.startsWith("[Session Replay] A mask flag turned on") }
            assertEquals(1, drops, "drops")
            assertEquals(1, fx.replayQueue.bufferDepth, "already-masked frame was discarded by a second drop")
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `a session rotation that first applies remote masking discards snapshots captured under the weaker masking`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = null)
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        shadowOf(Looper.getMainLooper()).idle()
        awaitReplayExecutors()
        try {
            // /config parsed with masking on; no reader has run yet.
            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            PostHogSessionManager.startSession()
            fx.sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()
            val before = fx.replayQueue.depth

            // A frame committed before the flip (generation 0, text unmasked) reaches the queue now.
            addStamped(fx, ReplayCaptureMasking(0, maskAllText = false, maskAllImages = true), "stale_S")
            awaitReplayExecutors()

            assertEquals(before, fx.replayQueue.depth, "unmasked frame captured before remote masking reached the replay queue")
        } finally {
            fx.sut.uninstall()
        }
    }

    private fun bufferTwoSnapshots(fx: RealQueueFixture) {
        fx.replayQueue.add(createTestEvent("snapshot_1"))
        Thread.sleep(5)
        fx.replayQueue.add(createTestEvent("snapshot_2"))
        awaitReplayExecutors()
        assertEquals(2, fx.replayQueue.bufferDepth)
    }

    @Test
    fun `first remote config that turns masking on drops the buffered frames`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            bufferTwoSnapshots(fx)

            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `runtime local maskAllTextInputs toggle from true to false while buffering drops on stricter remote config`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            fx.config.sessionReplayConfig.maskAllTextInputs = false
            bufferTwoSnapshots(fx)

            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `runtime local maskAllImages toggle from true to false while buffering drops on stricter remote config`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            fx.config.sessionReplayConfig.maskAllImages = false
            bufferTwoSnapshots(fx)

            whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `runtime local text toggle while buffering keeps the buffer when remote config turns on only image masking`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            fx.config.sessionReplayConfig.maskAllTextInputs = false
            bufferTwoSnapshots(fx)

            whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config where server masking is already in the cache keeps the buffer`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        fx.config.sessionReplayConfig.maskAllImages = false
        whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            bufferTwoSnapshots(fx)

            fx.sut.onRemoteConfig()

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config with local masking off and no server masking migrates the buffer`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        fx.config.sessionReplayConfig.maskAllImages = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            bufferTwoSnapshots(fx)

            fx.sut.onRemoteConfig()

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `later remote config that turns masking on drops the minimum duration buffer`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = 60_000L)
        fx.config.sessionReplayConfig.maskAllImages = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            bufferTwoSnapshots(fx)

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, fx.replayQueue.bufferDepth)

            whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
            assertTrue(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `failed remote config fetch with unchanged masking keeps the buffer`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = 60_000L)
        fx.config.sessionReplayConfig.maskAllImages = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            bufferTwoSnapshots(fx)

            fx.sut.onRemoteConfig(loaded = false)
            awaitReplayExecutors()

            assertEquals(2, fx.replayQueue.bufferDepth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `failed first remote config that applied stricter masking drops the buffer`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        fx.config.sessionReplayConfig.maskAllImages = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            bufferTwoSnapshots(fx)

            whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig(loaded = false)
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `masking drop on the first remote config is not undone by a migrate while the queue executor is busy`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        val release = CountDownLatch(1)
        try {
            bufferTwoSnapshots(fx)
            val queueExecutor = ReflectionHelpers.getField<ExecutorService>(fx.replayQueue, "executor")
            val integrationExecutor = ReflectionHelpers.getField<ExecutorService>(fx.sut, "injectedExecutor")
            val queueBusy = CountDownLatch(1)
            queueExecutor.execute {
                queueBusy.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            assertTrue(queueBusy.await(2, TimeUnit.SECONDS))

            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()
            integrationExecutor.submit {}.get(2, TimeUnit.SECONDS)
            release.countDown()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.depth)
            assertEquals(0, fx.replayQueue.bufferDepth)
        } finally {
            release.countDown()
            fx.sut.uninstall()
        }
    }

    @Test
    fun `in-flight migrate that passed the pending check does not persist frames a masking drop discards`() {
        val hookEntered = CountDownLatch(1)
        val hookRelease = CountDownLatch(1)
        val releaseQueue = CountDownLatch(1)
        val fx =
            createIntegrationWithRealQueue(flagActive = true, hasFetched = false) {
                hookEntered.countDown()
                hookRelease.await(5, TimeUnit.SECONDS)
            }
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            bufferTwoSnapshots(fx)
            val queueExecutor = ReflectionHelpers.getField<ExecutorService>(fx.replayQueue, "executor")
            val integrationExecutor = ReflectionHelpers.getField<ExecutorService>(fx.sut, "injectedExecutor")
            val migrator = Thread { fx.replayQueue.migrateBufferToQueue() }
            migrator.start()
            assertTrue(hookEntered.await(2, TimeUnit.SECONDS))
            val queueBusy = CountDownLatch(1)
            queueExecutor.execute {
                queueBusy.countDown()
                releaseQueue.await(5, TimeUnit.SECONDS)
            }
            assertTrue(queueBusy.await(2, TimeUnit.SECONDS))

            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()
            integrationExecutor.submit {}.get(2, TimeUnit.SECONDS)
            assertTrue(fx.replayQueue.isBufferClearPending)

            hookRelease.countDown()
            migrator.join(5000)
            releaseQueue.countDown()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth, "old-mask frames reached the persisted queue")
        } finally {
            hookRelease.countDown()
            releaseQueue.countDown()
            fx.sut.uninstall()
        }
    }

    @Test
    fun `masking drop is not undone by a buffered add queued ahead of the clear`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false, minimumDurationMs = 1L)
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        try {
            bufferTwoSnapshots(fx)
            val queueExecutor = ReflectionHelpers.getField<ExecutorService>(fx.replayQueue, "executor")
            val integrationExecutor = ReflectionHelpers.getField<ExecutorService>(fx.sut, "injectedExecutor")
            val queueBusy = CountDownLatch(1)
            queueExecutor.execute {
                queueBusy.countDown()
                releaseFirst.await(2, TimeUnit.SECONDS)
            }
            assertTrue(queueBusy.await(2, TimeUnit.SECONDS))
            fx.replayQueue.add(createTestEvent("snapshot_3"))
            val bufferedAddRan = CountDownLatch(1)
            queueExecutor.execute {
                bufferedAddRan.countDown()
                releaseSecond.await(2, TimeUnit.SECONDS)
            }

            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()
            assertTrue(fx.sut.isActive())
            releaseFirst.countDown()
            assertTrue(bufferedAddRan.await(2, TimeUnit.SECONDS))
            // A migrate that reaches the inner queue blocks on the queue executor, so wait for
            // either it moving frames or the integration executor draining.
            val integrationDrained = integrationExecutor.submit {}
            awaitCondition { integrationDrained.isDone || fx.replayQueue.depth > 0 }
            releaseSecond.countDown()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.depth)
            assertEquals(0, fx.replayQueue.bufferDepth)
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            fx.sut.uninstall()
        }
    }

    @Test
    fun `a later remote config with masking still on keeps newly buffered frames`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = 60_000L)
        fx.config.sessionReplayConfig.maskAllImages = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
            fx.sut.onRemoteConfig()
            awaitReplayExecutors()
            bufferTwoSnapshots(fx)

            fx.sut.onRemoteConfig()
            awaitReplayExecutors()

            assertEquals(2, fx.replayQueue.bufferDepth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `a session rotation that re-arms with masking on is not dropped by the next remote config`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = 60_000L)
        fx.config.sessionReplayConfig.maskAllImages = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
            PostHogSessionManager.startSession()
            fx.sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()
            bufferTwoSnapshots(fx)

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(2, fx.replayQueue.bufferDepth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `masking turned on by a config parse drops the buffer before the next migrate`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = 10L)
        fx.config.sessionReplayConfig.maskAllTextInputs = false
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            awaitReplayExecutors()
            Thread.sleep(30)
            assertEquals(1, fx.replayQueue.bufferDepth)

            // /config has been parsed but /flags has not returned, so onRemoteConfig has not run.
            whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            // Twice: the add schedules the clear behind the first wait.
            awaitReplayExecutors()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.depth, "unmasked buffered frames reached the replay queue")
            assertEquals(0, fx.replayQueue.bufferDepth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `a frame captured unmasked is dropped when remote masking turns on before it is buffered`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = 60_000L)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.config.sessionReplayConfig.maskAllTextInputs = false
            val captureMasking = ReflectionHelpers.getField<ThreadLocal<ReplayCaptureMasking?>>(fx.sut, "captureMasking")
            val generation = ReflectionHelpers.getField<AtomicInteger>(fx.sut, "maskingGeneration").get()
            captureMasking.set(ReplayCaptureMasking(generation, maskAllText = false, maskAllImages = true))
            try {
                whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
                fx.replayQueue.add(createTestEvent("snapshot_1"))
            } finally {
                captureMasking.remove()
            }
            awaitReplayExecutors()
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth, "unmasked frame stayed in the buffer")
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config flag on with min duration already met migrates immediately`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = false,
                minimumDurationMs = 10L,
            )
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            awaitReplayExecutors()
            Thread.sleep(30)
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertTrue(assertNotNull(fx.replayQueue.bufferDurationMs) >= 10L)

            fx.sut.onRemoteConfig()

            // Buffered window already spans the 10ms minimum -> migrate on resolve.
            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(2, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `flag on resolve under min duration then migrates whole window once min duration accrues`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = false,
                minimumDurationMs = 10L,
            )
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            awaitReplayExecutors()

            // First config resolves flag-on while under the 10ms minimum: keep buffering, disarm.
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            // A later snapshot pushes the window (from the opening frame) past the minimum: the whole
            // window migrates, proving awaitingFirstRemoteConfig was disarmed and the opening frame
            // was preserved and counted from session start.
            Thread.sleep(20)
            fx.replayQueue.add(createTestEvent("snapshot_2"))

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
            assertEquals(2, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `onReplayBufferSnapshot does not migrate when recording is inactive`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = true,
                minimumDurationMs = 1L,
            )
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            awaitReplayExecutors()
            Thread.sleep(10)

            // Recording stops, then a late snapshot fires onReplayBufferSnapshot with the 1ms minimum
            // already met — the inactive guard must prevent it migrating to the persisted queue.
            fx.sut.stop()
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.depth)
            assertEquals(2, fx.replayQueue.bufferDepth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `min duration elapsed while awaiting first remote config does not migrate`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = false,
                minimumDurationMs = 1L,
            )
        fx.sut.install(mock<PostHogInterface>())
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            awaitReplayExecutors()
            Thread.sleep(10)
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertTrue(assertNotNull(fx.replayQueue.bufferDurationMs) >= 1L)

            // Min duration (1ms) has elapsed, but the migrate trigger must stay gated until the
            // first remote config resolves — otherwise the stale-cache buffer leaks to the queue.
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config flag on but sampled out drops buffer and stops recording`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = false,
                samplingPasses = false,
            )
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            fx.replayQueue.add(createTestEvent("snapshot_1"))
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // Flag stays on but the fresh config samples this session out: the opening window must be
            // discarded, not migrated to the persisted (and sent) queue.
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `first remote config drops the buffer when trigger groups permit but the local sample rate refuses`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = false,
                samplingPasses = false,
            )
        whenever(fx.remoteConfig.hasSessionRecordingTriggerGroups()).thenReturn(true)
        whenever(fx.remoteConfig.isSessionRecordingPermittedByTriggerGroups(any())).thenReturn(true)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // The groups allow this session, but the local sample rate still caps them: the opening
            // window must be discarded, not migrated to the persisted (and sent) queue.
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `onRemoteConfig loaded false with cached flag on migrates buffer and keeps recording`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            fx.replayQueue.add(createTestEvent("snapshot_1"))
            Thread.sleep(5)
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // First config fetch failed (offline): fall back to the cached (on) flag — keep recording
            // and migrate the buffered opening window rather than dropping the offline session.
            fx.sut.onRemoteConfig(loaded = false)

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(2, fx.replayQueue.depth)
            assertTrue(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `onRemoteConfig loaded false with cached flag off drops buffer and stops recording`() {
        val fx = createIntegrationWithRealQueue(flagActive = false, hasFetched = false)
        fx.sut.install(mock<PostHogInterface>())
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            fx.replayQueue.add(createTestEvent("snapshot_1"))
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // First config fetch failed and the cached flag is off: drop the buffer and stop.
            fx.sut.onRemoteConfig(loaded = false)
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `onRemoteConfig loaded false with cached flag on but sampled out drops buffer and stops recording`() {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = false,
                samplingPasses = false,
            )
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            fx.replayQueue.add(createTestEvent("snapshot_1"))
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // Fetch failed; cached flag is on but the cached sample rate excludes this session —
            // the fallback must respect sampling and drop + stop, not migrate.
            fx.sut.onRemoteConfig(loaded = false)
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `single onRemoteConfig delivery resolves the gate without a second callback`() {
        // Regression guard for the linkedFlag-deferral bug: at cold start loadRemoteConfig loads
        // /flags nested (notifyRemoteConfigLoaded=false) and fires exactly one onRemoteConfig. A
        // single delivery must fully resolve the gate — migrate the buffered window and disarm — so
        // later snapshots persist instead of buffering forever.
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            // The live config has resolved by the time onRemoteConfig fires (loadRemoteConfig marks
            // hasRemoteConfigFetched before notifying), so the gate stays disarmed after this delivery.
            whenever(fx.remoteConfig.hasRemoteConfigFetched()).thenReturn(true)
            fx.sut.onRemoteConfig()

            // onRemoteConfig() schedules the buffer migration on the replay executor. Await its result
            // before idling the looper: idle() runs the posted resume-start(resumeCurrent = true), and
            // because replaySessionId is still null here that routes through resetSessionStateIfNeeded
            // -> resetBufferingState -> clearBuffer on the replay executor. That clear races the
            // in-flight migration on a separate executor and, if it wins, discards the window before it
            // migrates. Awaiting the migrated result first makes the clear a no-op on an empty buffer.
            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
            shadowOf(Looper.getMainLooper()).idle()

            // Gate disarmed on the single delivery: a snapshot added afterwards persists straight to
            // the inner queue instead of routing back into the buffer.
            fx.replayQueue.add(createTestEvent("snapshot_3"))
            awaitCondition { fx.replayQueue.depth == 3 }
            assertEquals(0, fx.replayQueue.bufferDepth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `mid-session flag off stops persisting synchronously before the posted stop runs`() {
        // reevaluateRecordingState flips the active gate synchronously so add() on the replay
        // executor stops persisting immediately, without waiting for the posted stop() to run on
        // main — otherwise snapshots would leak to the send queue after the server said off.
        val fx = createIntegrationWithRealQueue(flagActive = false, hasFetched = true)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            // Deliver the fresh flag-off config but do NOT idle the main looper, so the posted stop()
            // has not run yet.
            fx.sut.onRemoteConfig()

            // The active gate must already be false synchronously.
            assertFalse(fx.sut.isActive())

            // A snapshot added in this window must not be persisted.
            fx.replayQueue.add(createTestEvent("late_snapshot"))
            awaitReplayExecutors()
            assertEquals(0, fx.replayQueue.depth)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `mid-session resume forces a fresh keyframe by clearing per-view snapshot state`() {
        // A mid-session flag-on resume must emit a fresh full snapshot: while stopped, per-view state
        // is frozen and can reference a full snapshot that was never delivered (e.g. a dropped
        // first-config-off window), so resuming against it would emit orphaned incremental snapshots.
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            // Simulate a decor view that already emitted a full snapshot before the stop.
            val view = View(ApplicationProvider.getApplicationContext())
            val status =
                ViewTreeSnapshotStatus(
                    mock<NextDrawListener>(),
                    sentFullSnapshot = true,
                    sentMetaEvent = true,
                )
            fx.sut.decorViews[view] = status

            // Flag turns off mid-session -> stop. stop() intentionally does NOT clear per-view state.
            whenever(fx.remoteConfig.isSessionReplayFlagActive()).thenReturn(false)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(fx.sut.isActive())
            assertTrue(status.sentFullSnapshot)

            // Flag turns back on -> resume must reset the per-view state so the next snapshot is full.
            whenever(fx.remoteConfig.isSessionReplayFlagActive()).thenReturn(true)
            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(fx.sut.isActive())
            assertFalse(status.sentFullSnapshot)
            assertFalse(status.sentMetaEvent)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test(timeout = 20_000)
    fun `decorViews survives capture-executor reads racing main-thread registration`() {
        // generateSnapshot() reads decorViews on the capture executor while decor views are
        // registered on the main thread. WeakHashMap.get() expunges stale entries — a structural
        // modification — so an unsynchronized map can corrupt under this race (lost entries or an
        // infinite bucket-chain loop; the timeout catches the latter).
        val sut = getSut()
        sut.install(mock())
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val listener = mock<NextDrawListener>()
        val probe = View(appContext)
        sut.decorViews[probe] = ViewTreeSnapshotStatus(listener)

        val stopReading = AtomicBoolean(false)
        val readerFailure = AtomicReference<Throwable>()
        val reader =
            Thread {
                try {
                    while (!stopReading.get()) {
                        sut.decorViews[probe]
                    }
                } catch (e: Throwable) {
                    readerFailure.set(e)
                }
            }.apply { isDaemon = true }
        reader.start()
        try {
            repeat(5_000) { i ->
                // Unreferenced views become stale entries for the reader's get() to expunge.
                sut.decorViews[View(appContext)] = ViewTreeSnapshotStatus(listener)
                if (i % 500 == 0) {
                    System.gc()
                }
            }
            assertNotNull(sut.decorViews[probe])

            // Exercise uninstall while the reader races map iteration and clearing.
            sut.uninstall()
            assertTrue(sut.decorViews.isEmpty())
        } finally {
            stopReading.set(true)
            reader.interrupt()
            reader.join(2_000)
            sut.uninstall()
            assertFalse(reader.isAlive, "Capture reader did not terminate")
        }
        readerFailure.get()?.let { throw AssertionError("Capture reader failed", it) }
    }

    @Test
    fun `real remote config resolves the replay buffer end to end via the production dispatch`() {
        // End-to-end through the production pipeline: a real PostHogRemoteConfig wired to the replay
        // integration by the same onRemoteConfig(loaded) dispatch PostHog.setup uses. Offline, the
        // attempt terminally fails -> onRemoteConfig(loaded = false) -> the integration falls back to
        // the disk-cached flag (on here) and migrates the buffered opening window.
        val preferences = PostHogMemoryPreferences()
        preferences.setValue("sessionReplay", mapOf("endpoint" to "/b/"))

        val offline =
            object : PostHogNetworkStatus {
                override fun isConnected() = false
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, host = "http://localhost").apply {
                cachePreferences = preferences
                networkStatus = offline
                sessionReplay = true
            }

        val storagePrefix = tmpDir.newFolder().absolutePath
        val queueExecutor = createReplayExecutor()
        val innerQueue =
            PostHogQueue(
                config,
                EndpointSpec.snapshot(config, PostHogApi(config), storagePrefix),
                queueExecutor,
            )
        val replayQueue = PostHogReplayQueue(config, innerQueue, storagePrefix, queueExecutor)
        config.replayQueueHolder = replayQueue
        val sut = PostHogReplayIntegration(mock<Context>(), config, MainHandler())

        // Wire the real remote config with the production dispatch: loaded = hasRemoteConfigFetched().
        val remoteConfigExecutor = createReplayExecutor()
        lateinit var remoteConfig: PostHogRemoteConfig
        remoteConfig =
            PostHogRemoteConfig(
                config,
                PostHogApi(config),
                remoteConfigExecutor,
                onRemoteConfigLoaded = PostHogOnRemoteConfigLoaded { sut.onRemoteConfig(loaded = remoteConfig.hasRemoteConfigFetched()) },
            )
        config.remoteConfigHolder = remoteConfig

        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        sut.install(postHog)
        try {
            replayQueue.add(createTestEvent("snapshot_1"))
            replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()
            assertEquals(2, replayQueue.bufferDepth)

            // Drive the real (offline) remote config resolution through the production callback.
            remoteConfig.loadRemoteConfig("distinct-id", anonymousId = null, groups = null)

            awaitCondition { replayQueue.bufferDepth == 0 && replayQueue.depth == 2 }
            assertEquals(0, replayQueue.bufferDepth)
            assertEquals(2, replayQueue.depth)
        } finally {
            sut.uninstall()
            remoteConfig.clear()
        }
    }

    @Test
    fun `boolean config first remote config with flag off still stops via buffer-resolve path`() {
        // No linkedFlag involved: the first onRemoteConfig is exempt from reevaluateRecordingState's
        // stop step (Decision 3), but the buffer-resolve path still stops on not-recordable. The
        // exemption applies to the mid-session stop; the cleanup stop on a not-recordable resolve fires.
        val fx = createIntegrationWithRealQueue(flagActive = false, hasFetched = false)
        fx.sut.install(mock<PostHogInterface>())
        fx.sut.start(resumeCurrent = true)
        try {
            assertTrue(fx.sut.isActive())

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `onRemoteConfig loaded false after first config already resolved is a no-op`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.replayQueue.add(createTestEvent("snapshot_1"))
            Thread.sleep(5)
            fx.replayQueue.add(createTestEvent("snapshot_2"))
            awaitReplayExecutors()

            // First live config resolves and migrates the window.
            fx.sut.onRemoteConfig()
            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }

            // A late failure callback after the gate already resolved must not disturb queue state.
            fx.sut.onRemoteConfig(loaded = false)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(2, fx.replayQueue.depth)
            assertTrue(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `re-armed gate after reset resolves from cached config on the next flags reload with cached on`() {
        // Req 5: reset() clears PostHogRemoteConfig's fetched latch, and the silent session rotation
        // that follows re-arms the cold-start gate via resetBufferingState. The next /flags reload —
        // represented here by onRemoteConfig — must resolve the re-armed gate against the cached
        // sessionRecording config without waiting for a new /config fetch. Cached-on migrates the
        // post-reset opening window.
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        val firstSessionId = UUID.randomUUID()
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(firstSessionId)
        PostHogSessionManager.setSessionId(firstSessionId)
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.sut.onRemoteConfig()
            assertTrue(fx.sut.isActive())

            // reset()/identify(newUser) flips the fetched latch back and rotates the session id.
            whenever(fx.remoteConfig.hasRemoteConfigFetched()).thenReturn(false)
            val secondSessionId = UUID.randomUUID()
            whenever(postHog.getSessionId()).thenReturn(secondSessionId)
            PostHogSessionManager.setSessionId(secondSessionId)
            fx.sut.onSessionIdChanged()

            fx.replayQueue.add(createTestEvent("snapshot_after_reset_1"))
            fx.replayQueue.add(createTestEvent("snapshot_after_reset_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)

            fx.sut.onRemoteConfig()

            awaitCondition { fx.replayQueue.bufferDepth == 0 && fx.replayQueue.depth == 2 }
            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(2, fx.replayQueue.depth)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `re-armed gate after reset drops the post-reset window when cached config is off`() {
        // Companion to the previous test: same re-arm sequence, opposite cached decision. The /flags
        // reload after reset must resolve the re-armed gate via the not-recordable rules — drop the
        // buffered post-reset window and stop the capturer.
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true)
        val firstSessionId = UUID.randomUUID()
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(firstSessionId)
        PostHogSessionManager.setSessionId(firstSessionId)
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            fx.sut.onRemoteConfig()
            assertTrue(fx.sut.isActive())

            // reset()/identify(newUser): fetched latch cleared, cached flag now off, session rotates.
            whenever(fx.remoteConfig.hasRemoteConfigFetched()).thenReturn(false)
            whenever(fx.remoteConfig.isSessionReplayFlagActive()).thenReturn(false)
            val secondSessionId = UUID.randomUUID()
            whenever(postHog.getSessionId()).thenReturn(secondSessionId)
            PostHogSessionManager.setSessionId(secondSessionId)
            fx.sut.onSessionIdChanged()

            fx.replayQueue.add(createTestEvent("snapshot_after_reset_1"))
            fx.replayQueue.add(createTestEvent("snapshot_after_reset_2"))
            awaitReplayExecutors()
            assertEquals(2, fx.replayQueue.bufferDepth)

            fx.sut.onRemoteConfig()
            shadowOf(Looper.getMainLooper()).idle()
            awaitReplayExecutors()

            assertEquals(0, fx.replayQueue.bufferDepth)
            assertEquals(0, fx.replayQueue.depth)
            assertFalse(fx.sut.isActive())
        } finally {
            fx.sut.uninstall()
        }
    }

    // Robolectric never runs the ViewRootImpl traversal that copies the window's
    // visibility into AttachInfo, so getWindowVisibility() stays GONE and the
    // integration treats the decor view as invisible. Set it directly.
    private fun makeWindowVisible(decorView: View) {
        val attachInfo =
            View::class.java.getDeclaredField("mAttachInfo")
                .apply { isAccessible = true }
                .get(decorView)
        attachInfo.javaClass.getDeclaredField("mWindowVisibility")
            .apply { isAccessible = true }
            .setInt(attachInfo, View.VISIBLE)
    }

    private fun screenshotFixture(
        enableMaskAlignmentVerification: Boolean = true,
        captureTouches: Boolean = true,
        minimumDurationMs: Long? = null,
        onCapture: ((Map<String, Any>?) -> Unit)? = null,
    ): Pair<RealQueueFixture, PostHogFake> {
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = true,
                minimumDurationMs = minimumDurationMs,
                integrationContext = ApplicationProvider.getApplicationContext(),
                // These fixtures invoke capture explicitly. Automatic scheduling is covered
                // separately using real root/layout/draw notifications and a queued executor.
                captureExecutor = mock(),
            )
        fx.config.sessionReplayConfig.captureTouches = captureTouches
        fx.config.sessionReplayConfig.verifyScreenshotMaskAlignment = enableMaskAlignmentVerification
        val fake = PostHogFake()
        PostHogSessionManager.startSession()
        fx.sut.install(
            object : PostHogInterface by fake {
                override fun getSessionId(): UUID? = PostHogSessionManager.getActiveSessionId()

                override fun capture(
                    event: String,
                    distinctId: String?,
                    properties: Map<String, Any>?,
                    userProperties: Map<String, Any>?,
                    userPropertiesSetOnce: Map<String, Any>?,
                    groups: Map<String, String>?,
                    timestamp: Date?,
                    options: Map<String, Any?>?,
                ) {
                    fake.capture(event, distinctId, properties, userProperties, userPropertiesSetOnce, groups, timestamp, options)
                    onCapture?.invoke(properties)
                }
            },
        )
        fx.sut.start(resumeCurrent = true)
        return fx to fake
    }

    @Implements(PixelCopy::class)
    class SnapshotBoundaryShadowPixelCopy {
        companion object {
            var afterMasking: (() -> Unit)? = null

            @JvmStatic
            @Implementation
            fun request(
                window: Window,
                bitmap: Bitmap,
                listener: PixelCopy.OnPixelCopyFinishedListener,
                handler: Handler,
            ) {
                listener.onPixelCopyFinished(PixelCopy.SUCCESS)
                // Pause after privacy validation, while generateSnapshot still owns the frame.
                afterMasking?.invoke()
            }
        }
    }

    private fun assertSnapshotBoundary(boundary: (PostHogReplayIntegration) -> Unit) {
        val (fx, fake) = screenshotFixture()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val window = controller.get().window
            val view = window.decorView
            makeWindowVisible(view)
            val status = ViewTreeSnapshotStatus(mock<NextDrawListener>())
            fx.sut.decorViews[view] = status
            val executor = createReplayExecutor()
            var boundaryCompleted = false
            SnapshotBoundaryShadowPixelCopy.afterMasking = {
                // A separate thread also proves stop/reset do not wait for screenshot processing.
                executor.submit { boundary(fx.sut) }.get(2, TimeUnit.SECONDS)
                boundaryCompleted = true
            }

            val delivered = fx.sut.captureSnapshot(WeakReference(view), WeakReference(window))
            assertTrue(boundaryCompleted, "Session controls must not wait for screenshot processing")
            assertFalse(delivered)
            assertEquals(0, fake.captures)
            assertFalse(status.sentMetaEvent)
            assertFalse(status.sentFullSnapshot)
            assertEquals(null, status.lastSnapshot)

            SnapshotBoundaryShadowPixelCopy.afterMasking = null
            fx.sut.start(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fx.sut.captureSnapshot(WeakReference(view), WeakReference(window)))
            val events = fake.properties!!["\$snapshot_data"] as List<*>
            assertTrue(events[0] is RRMetaEvent)
            assertTrue(events[1] is RRFullSnapshotEvent)
            assertEquals(PostHogSessionManager.peekSessionId().toString(), fake.properties!!["\$session_id"])
            assertEquals(fake.properties!!["\$session_id"], fake.properties!!["\$window_id"])
        } finally {
            SnapshotBoundaryShadowPixelCopy.afterMasking = null
            fx.sut.uninstall()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [SnapshotBoundaryShadowPixelCopy::class])
    fun `in flight snapshot is discarded on stop`() {
        assertSnapshotBoundary { it.stop() }
    }

    @Test
    @Config(sdk = [26], shadows = [SnapshotBoundaryShadowPixelCopy::class])
    fun `in flight snapshot is not revived by same session resume`() {
        assertSnapshotBoundary {
            it.stop()
            it.start(resumeCurrent = true)
        }
    }

    @Test
    @Config(sdk = [26], shadows = [SnapshotBoundaryShadowPixelCopy::class])
    fun `in flight snapshot cannot consume a rotated session keyframe`() {
        assertSnapshotBoundary {
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            it.onSessionIdChanged()
            it.start(resumeCurrent = true)
        }
    }

    @Test
    @Config(sdk = [26], shadows = [SnapshotBoundaryShadowPixelCopy::class])
    fun `in flight snapshot is discarded before session listener runs`() {
        assertSnapshotBoundary {
            PostHogSessionManager.setSessionId(UUID.randomUUID())
        }
    }

    @Test
    @Config(sdk = [26], shadows = [SnapshotBoundaryShadowPixelCopy::class])
    fun `committed snapshot keeps its session when rotation precedes core enrichment`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1")
        config.preloadFeatureFlags = false
        var captured: PostHogEvent? = null
        config.addBeforeSend { event ->
            captured = event
            null // Inspect enrichment without queuing or sending anything.
        }
        val core = PostHog.with(config)
        PostHogSessionManager.startSession()
        val sessionId = PostHogSessionManager.peekSessionId().toString()
        val fx = createIntegrationWithRealQueue(true, true, integrationContext = ApplicationProvider.getApplicationContext())
        val client =
            object : PostHogInterface by core {
                override fun capture(
                    event: String,
                    distinctId: String?,
                    properties: Map<String, Any>?,
                    userProperties: Map<String, Any>?,
                    userPropertiesSetOnce: Map<String, Any>?,
                    groups: Map<String, String>?,
                    timestamp: Date?,
                    options: Map<String, Any?>?,
                ) {
                    PostHogSessionManager.setSessionId(UUID.randomUUID())
                    fx.sut.onSessionIdChanged()
                    core.capture(event, distinctId, properties, userProperties, userPropertiesSetOnce, groups, timestamp, options)
                }
            }
        fx.sut.install(client)
        fx.sut.start(resumeCurrent = true)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val window = controller.get().window
            val view = window.decorView
            makeWindowVisible(view)
            val status = ViewTreeSnapshotStatus(mock<NextDrawListener>())
            fx.sut.decorViews[view] = status

            assertTrue(fx.sut.captureSnapshot(WeakReference(view), WeakReference(window)))
            val event = assertNotNull(captured)
            assertEquals(sessionId, event.properties!!["\$session_id"])
            assertEquals(sessionId, event.properties!!["\$window_id"])
            assertNotEquals(sessionId, PostHogSessionManager.peekSessionId().toString())
            assertFalse(status.sentMetaEvent)
            assertFalse(status.sentFullSnapshot)
            assertEquals(null, status.lastSnapshot)
        } finally {
            fx.sut.uninstall()
            core.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `null bitmap drawable is not masked`() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        val drawable = BitmapDrawable(resources, null as Bitmap?)

        with(getSut()) {
            assertFalse(drawable.shouldMaskDrawable())
        }
    }

    private fun bitmapDrawable(): BitmapDrawable {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        return BitmapDrawable(resources, Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888))
    }

    @Test
    fun `wrapper drawables that hold a bitmap are masked`() {
        val wrappers =
            mapOf<String, Drawable>(
                "inset" to InsetDrawable(bitmapDrawable(), 2),
                "layer" to LayerDrawable(arrayOf(ColorDrawable(Color.WHITE), bitmapDrawable())),
                "transition" to TransitionDrawable(arrayOf(ColorDrawable(Color.WHITE), bitmapDrawable())),
                "ripple" to RippleDrawable(ColorStateList.valueOf(Color.GRAY), bitmapDrawable(), null),
                "nested" to InsetDrawable(LayerDrawable(arrayOf(InsetDrawable(bitmapDrawable(), 2))), 2),
                "valid bitmap after a null bitmap" to LayerDrawable(arrayOf(BitmapDrawable(null, null as Bitmap?), bitmapDrawable())),
            )

        with(getSut()) {
            val masked = wrappers.mapValues { it.value.shouldMaskDrawable() }

            assertEquals(wrappers.mapValues { true }, masked)
        }
    }

    @Test
    fun `wrapper drawables are masked when a child is masked on its own`() {
        val selector = StateListDrawable().apply { addState(intArrayOf(), ColorDrawable(Color.RED)) }
        val wrappers =
            mapOf<String, Drawable>(
                "shape" to LayerDrawable(arrayOf(ShapeDrawable())),
                "selector" to InsetDrawable(selector, 2),
            )

        with(getSut()) {
            assertTrue(ShapeDrawable().shouldMaskDrawable())
            assertTrue(selector.shouldMaskDrawable())
            val masked = wrappers.mapValues { it.value.shouldMaskDrawable() }

            assertEquals(wrappers.mapValues { true }, masked)
        }
    }

    @Test
    fun `wrapper drawables that hold only vectors and plain fills are not masked`() {
        val wrappers =
            mapOf<String, Drawable>(
                "inset" to InsetDrawable(ColorDrawable(Color.WHITE), 2),
                "vector" to InsetDrawable(VectorDrawable(), 2),
                "layer" to LayerDrawable(arrayOf(ColorDrawable(Color.WHITE), GradientDrawable())),
                "null layer" to LayerDrawable(arrayOf(ColorDrawable(Color.WHITE))).apply { setDrawable(0, null) },
                "ripple" to RippleDrawable(ColorStateList.valueOf(Color.GRAY), GradientDrawable(), null),
                "nested" to InsetDrawable(LayerDrawable(arrayOf(InsetDrawable(ColorDrawable(Color.WHITE), 2))), 2),
                "empty layer" to LayerDrawable(arrayOf()),
                "null bitmap" to InsetDrawable(BitmapDrawable(null, null as Bitmap?), 2),
            )

        with(getSut()) {
            val masked = wrappers.mapValues { it.value.shouldMaskDrawable() }

            assertEquals(wrappers.mapValues { false }, masked)
        }
    }

    @Test
    fun `an image view that shows a wrapped bitmap gets a mask rect`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val wrapped = ImageView(activity).apply { setImageDrawable(InsetDrawable(bitmapDrawable(), 2)) }
        val crossFaded =
            ImageView(activity).apply {
                setImageDrawable(TransitionDrawable(arrayOf(ColorDrawable(Color.WHITE), bitmapDrawable())))
            }
        val fill = ImageView(activity).apply { setImageDrawable(InsetDrawable(ColorDrawable(Color.WHITE), 2)) }
        val views = listOf(wrapped, crossFaded, fill)
        views.forEach { root.addView(it) }
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        root.layout(0, 0, 100, 100)
        views.forEach { it.layout(0, 0, 100, 20) }
        val sut = PostHogReplayIntegration(activity, PostHogAndroidConfig(PROJECT_TOKEN), MainHandler())

        val masked =
            views.map { view ->
                PostHogReplayIntegration.MaskWalk().also { sut.findMaskableWidgets(view, it) }.rects.isNotEmpty()
            }

        assertEquals(listOf(true, true, false), masked)
    }

    @Test
    fun `an image view that shows a wrapped bitmap gets no mask rect when image masking is off or the view is unmasked`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val wrapped = ImageView(activity).apply { setImageDrawable(InsetDrawable(bitmapDrawable(), 2)) }
        val unmasked =
            ImageView(activity).apply {
                setImageDrawable(InsetDrawable(bitmapDrawable(), 2))
                tag = "ph-no-mask"
            }
        root.addView(wrapped)
        root.addView(unmasked)
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        root.layout(0, 0, 100, 100)
        wrapped.layout(0, 0, 100, 20)
        unmasked.layout(0, 0, 100, 20)

        fun hasMaskRect(
            view: View,
            config: PostHogAndroidConfig,
        ): Boolean {
            val sut = PostHogReplayIntegration(activity, config, MainHandler())
            return PostHogReplayIntegration.MaskWalk().also { sut.findMaskableWidgets(view, it) }.rects.isNotEmpty()
        }
        val imageMaskingOff = PostHogAndroidConfig(PROJECT_TOKEN).apply { sessionReplayConfig.maskAllImages = false }

        assertTrue(hasMaskRect(wrapped, PostHogAndroidConfig(PROJECT_TOKEN)))
        assertFalse(hasMaskRect(wrapped, imageMaskingOff))
        assertFalse(hasMaskRect(unmasked, PostHogAndroidConfig(PROJECT_TOKEN)))
    }

    @Test
    fun `screenshot mode skips the frame when the capture is discarded`() {
        // A window without a decor view makes PixelCopy.request throw, so the capture is
        // discarded (the same outcome as a PixelCopy failure or a redraw race in
        // production). No event may be emitted: an imageless "screenshot" wireframe is
        // rendered by the player as a placeholder tile, flashing until the next capture.
        val (fx, fake) = screenshotFixture()
        try {
            assertTrue(fx.sut.isActive())
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val decorView = activity.window.decorView
            makeWindowVisible(decorView)
            fx.sut.decorViews[decorView] = ViewTreeSnapshotStatus(mock<NextDrawListener>())

            fx.sut.captureSnapshot(WeakReference(decorView), WeakReference(mock<Window>()))

            assertEquals(0, fake.captures)
            val drawState = fx.sut.decorViews[decorView]!!.drawState
            assertTrue(drawState.tryScheduleCapture())
            drawState.finishScheduledCapture()
        } finally {
            fx.sut.uninstall()
        }
    }

    @Implements(PixelCopy::class)
    class DelayedShadowPixelCopy {
        companion object {
            var callback: PixelCopy.OnPixelCopyFinishedListener? = null

            @JvmStatic
            @Implementation
            fun request(
                window: Window,
                bitmap: Bitmap,
                listener: PixelCopy.OnPixelCopyFinishedListener,
                handler: Handler,
            ) {
                callback = listener
            }
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DelayedShadowPixelCopy::class])
    fun `timed out PixelCopy keeps capture gate closed until callback completes`() {
        val (fx, fake) = screenshotFixture()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val window = controller.get().window
            val decorView = window.decorView
            makeWindowVisible(decorView)
            val status = ViewTreeSnapshotStatus(mock<NextDrawListener>())
            fx.sut.decorViews[decorView] = status
            assertTrue(status.drawState.tryScheduleCapture())

            assertFalse(fx.sut.captureSnapshot(WeakReference(decorView), WeakReference(window)))
            status.drawState.finishScheduledCapture()
            assertNotNull(DelayedShadowPixelCopy.callback)
            assertFalse(status.drawState.tryScheduleCapture())
            assertEquals(0, fake.captures)

            // Stop/reset cannot release the gate while Android still owns the bitmap.
            fx.sut.stop()
            assertFalse(status.drawState.tryScheduleCapture())
            DelayedShadowPixelCopy.callback!!.onPixelCopyFinished(PixelCopy.SUCCESS)
            assertTrue(status.drawState.tryScheduleCapture())
            status.drawState.finishScheduledCapture()
            assertEquals(0, fake.captures)
        } finally {
            DelayedShadowPixelCopy.callback = null
            fx.sut.uninstall()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ShadowPixelCopy::class])
    fun `screenshot mode emits meta and full snapshot when the capture succeeds`() {
        // Control for the discarded-capture test: with PixelCopy succeeding, the same
        // pipeline must emit the snapshot event.
        val (fx, fake) = screenshotFixture()
        try {
            assertTrue(fx.sut.isActive())
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val decorView = activity.window.decorView
            makeWindowVisible(decorView)
            fx.sut.decorViews[decorView] = ViewTreeSnapshotStatus(mock<NextDrawListener>())

            fx.sut.captureSnapshot(WeakReference(decorView), WeakReference(activity.window))

            assertEquals(1, fake.captures)
            assertEquals("\$snapshot", fake.event)
            val events = fake.properties!!["\$snapshot_data"] as List<*>
            assertTrue(events[0] is RRMetaEvent)
            assertTrue(events[1] is RRFullSnapshotEvent)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ShadowPixelCopy::class])
    fun `captureTouches disabled leaves screenshot capture active`() {
        val (fx, fake) = screenshotFixture(captureTouches = false)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val window = controller.get().window
            val view = window.decorView
            makeWindowVisible(view)
            fx.sut.decorViews[view] = ViewTreeSnapshotStatus(mock<NextDrawListener>())

            assertTrue(fx.sut.isActive())
            assertTrue(fx.sut.captureSnapshot(WeakReference(view), WeakReference(window)))
            assertEquals(1, fake.captures)
            val events = fake.properties!!["\$snapshot_data"] as List<*>
            assertTrue(events[0] is RRMetaEvent)
            assertTrue(events[1] is RRFullSnapshotEvent)
        } finally {
            fx.sut.uninstall()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `screenshot capture reuses a full resolution ARGB8888 destination by default`() {
        val h = screenshotCaptureHarness()
        RecordingShadowPixelCopy.reset()
        try {
            h.hookLayout.layout(0, 0, 101, 99)
            h.child.layout(0, 0, 101, 20)

            repeat(2) {
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            }

            val (first, second) = RecordingShadowPixelCopy.requests
            assertTrue(first.bitmap === second.bitmap)
            for (request in RecordingShadowPixelCopy.requests) {
                assertEquals(101, request.width)
                assertEquals(99, request.height)
                assertEquals(Bitmap.Config.ARGB_8888, request.config)
                assertFalse(request.bitmap.isRecycled)
            }
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `overlapping stop and start cannot leave active replay with a closed screenshot buffer`() {
        val h = screenshotCaptureHarness()
        val buffer = ReflectionHelpers.getField<PixelCopyBitmapBuffer>(h.fx.sut, "pixelCopyBitmapBuffer")
        val stopper = Thread { h.fx.sut.stop() }
        RecordingShadowPixelCopy.reset()
        try {
            synchronized(buffer) {
                stopper.start()
                awaitCondition { stopper.state == Thread.State.BLOCKED }
                // Restart while the stopping thread is waiting for the buffer monitor.
                h.fx.sut.start(resumeCurrent = true)
            }
            stopper.join(3000)
            assertFalse(stopper.isAlive)

            // The last transition may have stopped recording, but an active integration must
            // already own an open buffer and must not need an extra restart to capture again.
            if (!h.fx.sut.isActive()) {
                h.fx.sut.start(resumeCurrent = true)
            }
            assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            assertEquals(1, h.fake.captures)
        } finally {
            stopper.join(3000)
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `default screenshot capture continues after a timeout and recycles late bitmaps`() {
        val h = screenshotCaptureHarness()
        RecordingShadowPixelCopy.reset()
        RecordingShadowPixelCopy.defer = true
        try {
            repeat(2) {
                assertFalse(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            }
            assertEquals(2, RecordingShadowPixelCopy.requests.size)
            val (first, second) = RecordingShadowPixelCopy.requests
            assertFalse(first.bitmap === second.bitmap)
            assertFalse(first.bitmap.isRecycled)
            assertFalse(second.bitmap.isRecycled)
            assertEquals(0, h.fake.captures)

            RecordingShadowPixelCopy.complete(0)
            assertFalse(first.bitmap.isRecycled)
            assertFalse(second.bitmap.isRecycled)

            RecordingShadowPixelCopy.defer = false
            assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            RecordingShadowPixelCopy.complete(1)
            assertTrue(second.bitmap.isRecycled)
            assertEquals(1, h.fake.captures)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @RunWith(ParameterizedRobolectricTestRunner::class)
    class ScreenshotSettingsTest(
        private val scale: Float,
        private val colorMode: PostHogScreenshotColorMode,
        private val verifyMaskAlignment: Boolean,
    ) {
        private val fixture = PostHogReplayIntegrationTest()

        @get:Rule
        val tmpDir = fixture.tmpDir

        @BeforeTest
        fun setUp() = fixture.`set up`()

        @AfterTest
        fun tearDown() = fixture.`tear down`()

        companion object {
            @JvmStatic
            @Parameters(name = "scale={0}, colorMode={1}, verifyMasks={2}")
            fun settings(): List<Array<Any>> =
                listOf(1f, 0.5f, 0.333f, 0.1f).flatMap { scale ->
                    PostHogScreenshotColorMode.values().flatMap { colorMode ->
                        listOf(false, true).map { verify -> arrayOf(scale, colorMode, verify) }
                    }
                }
        }

        private fun captureHarness(): ScreenshotCaptureHarness =
            fixture.screenshotCaptureHarness(enableMaskAlignmentVerification = verifyMaskAlignment).also {
                it.fx.config.sessionReplayConfig.screenshotScale = scale
                it.fx.config.sessionReplayConfig.screenshotColorMode = colorMode
            }

        private val otherColorMode: PostHogScreenshotColorMode
            get() =
                if (colorMode == PostHogScreenshotColorMode.ARGB_8888) {
                    PostHogScreenshotColorMode.RGB_565
                } else {
                    PostHogScreenshotColorMode.ARGB_8888
                }

        @Test
        @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
        fun `screenshot settings can change while a previous capture is pending`() {
            val h = captureHarness()
            RecordingShadowPixelCopy.reset()
            RecordingShadowPixelCopy.defer = true
            try {
                assertFalse(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                val pendingBitmap = RecordingShadowPixelCopy.requests.single().bitmap

                val nextScale = if (scale == 1f) 0.5f else 1f
                h.fx.config.sessionReplayConfig.screenshotScale = nextScale
                h.fx.config.sessionReplayConfig.screenshotColorMode = otherColorMode
                RecordingShadowPixelCopy.defer = false
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                val current = RecordingShadowPixelCopy.requests[1]
                assertEquals(ceil(100 * nextScale).toInt(), current.width)
                assertEquals(otherColorMode.name, assertNotNull(current.config).name)
                assertFalse(pendingBitmap === current.bitmap)
                assertFalse(pendingBitmap.isRecycled)
                assertTrue(current.bitmap.isRecycled)

                RecordingShadowPixelCopy.complete(0)
                h.fx.config.sessionReplayConfig.screenshotScale = scale
                h.fx.config.sessionReplayConfig.screenshotColorMode = colorMode
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                assertTrue(pendingBitmap === RecordingShadowPixelCopy.requests[2].bitmap)
                assertEquals(2, h.fake.captures)
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }

        @Test
        @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
        fun `late screenshot callbacks release their bitmap after uninstall`() {
            val h = captureHarness()
            RecordingShadowPixelCopy.reset()
            RecordingShadowPixelCopy.defer = true
            try {
                assertFalse(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                val bitmap = RecordingShadowPixelCopy.requests.single().bitmap
                h.fx.sut.uninstall()
                assertFalse(bitmap.isRecycled)

                RecordingShadowPixelCopy.complete(0)
                assertTrue(bitmap.isRecycled)
                assertEquals(0, h.fake.captures)
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }

        @Test
        @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
        fun `small screenshot destinations retain at least one pixel`() {
            val h = captureHarness()
            h.hookLayout.layout(0, 0, 1, 1)
            RecordingShadowPixelCopy.reset()
            try {
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                val request = RecordingShadowPixelCopy.requests.single()
                assertEquals(1, request.width)
                assertEquals(1, request.height)
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }

        @Test
        @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
        fun `source resize during PixelCopy discards the frame`() {
            val h = captureHarness()
            RecordingShadowPixelCopy.reset()
            RecordingShadowPixelCopy.onRequest = { h.hookLayout.layout(0, 0, 101, 99) }
            try {
                assertFalse(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                assertEquals(0, h.fake.captures)
                RecordingShadowPixelCopy.onRequest = null
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }

        private fun screenshotBitmap(fake: PostHogFake): Bitmap {
            @Suppress("UNCHECKED_CAST")
            val events = fake.properties?.get("\$snapshot_data") as List<RREvent>
            val fullSnapshot = events.first { it.type == RREventType.FullSnapshot }
            val wireframes = (fullSnapshot.data as Map<*, *>)["wireframes"] as List<*>
            return decodeScreenshot(wireframes.single() as RRWireframe)
        }

        private fun updatedScreenshotBitmap(fake: PostHogFake): Bitmap {
            @Suppress("UNCHECKED_CAST")
            val events = fake.properties?.get("\$snapshot_data") as List<RREvent>
            val mutation = events.first { it.type == RREventType.IncrementalSnapshot }.data as RRIncrementalMutationData
            return decodeScreenshot(assertNotNull(mutation.updates).single().wireframe)
        }

        private fun decodeScreenshot(wireframe: RRWireframe): Bitmap {
            val bytes = Base64.decode(assertNotNull(wireframe.base64).substringAfter(','), Base64.DEFAULT)
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }

        @Test
        @Config(sdk = [28], shadows = [RecordingShadowPixelCopy::class])
        @GraphicsMode(GraphicsMode.Mode.NATIVE)
        fun `encoded screenshot scale and alpha follow independent settings`() {
            val h = captureHarness()
            h.hookLayout.layout(0, 0, 101, 99)
            RecordingShadowPixelCopy.reset()
            RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.TRANSPARENT) }
            try {
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                val bitmap = screenshotBitmap(h.fake)
                try {
                    assertEquals(ceil(101 * scale).toInt(), bitmap.width)
                    assertEquals(ceil(99 * scale).toInt(), bitmap.height)
                    assertEquals(if (colorMode == PostHogScreenshotColorMode.RGB_565) 255 else 0, Color.alpha(bitmap.getPixel(0, 0)))
                } finally {
                    bitmap.recycle()
                }
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }

        @Test
        @Config(sdk = [28], shadows = [RecordingShadowPixelCopy::class])
        @GraphicsMode(GraphicsMode.Mode.NATIVE)
        fun `mask scaling uses captured settings even when they change during PixelCopy`() {
            val h = captureHarness()
            h.hookLayout.layout(0, 0, 300, 300)
            h.child.layout(40, 40, 140, 140)
            val mask = Rect()
            assertTrue(h.child.getGlobalVisibleRect(mask))
            RecordingShadowPixelCopy.reset()
            RecordingShadowPixelCopy.onRequest = {
                it.eraseColor(Color.RED)
                h.fx.config.sessionReplayConfig.screenshotScale = if (scale == 1f) 0.5f else 1f
                h.fx.config.sessionReplayConfig.screenshotColorMode = otherColorMode
            }
            try {
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                val bitmap = screenshotBitmap(h.fake)
                try {
                    assertEquals(ceil(300 * scale).toInt(), bitmap.width)
                    val scaleX = bitmap.width / 300f
                    val scaleY = bitmap.height / 300f
                    val y = (mask.centerY() * scaleY).toInt()
                    val maskedPixel = bitmap.getPixel((mask.centerX() * scaleX).toInt(), y)
                    // Lossy WebP can slightly perturb a solid black mask.
                    assertTrue(Color.red(maskedPixel) < 10 && Color.green(maskedPixel) < 10 && Color.blue(maskedPixel) < 10)
                    assertTrue(Color.red(bitmap.getPixel(((mask.left - 20) * scaleX).toInt(), y)) > 200)
                    assertTrue(Color.red(bitmap.getPixel(((mask.right + 20) * scaleX).toInt(), y)) > 200)
                } finally {
                    bitmap.recycle()
                }
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }

        @Test
        @Config(sdk = [28], shadows = [RecordingShadowPixelCopy::class])
        @GraphicsMode(GraphicsMode.Mode.NATIVE)
        fun `a secure window is recorded fully masked without copying its pixels`() {
            val h = captureHarness()
            RecordingShadowPixelCopy.reset()
            RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.WHITE) }
            try {
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                h.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))

                assertEquals(1, RecordingShadowPixelCopy.requests.size)
                val bitmap = updatedScreenshotBitmap(h.fake)
                try {
                    assertEquals(ceil(100 * scale).toInt(), bitmap.width)
                    for (x in 0 until bitmap.width) {
                        for (y in 0 until bitmap.height) {
                            val pixel = bitmap.getPixel(x, y)
                            assertTrue(Color.red(pixel) < 10 && Color.green(pixel) < 10 && Color.blue(pixel) < 10)
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }

        @Test
        @Config(sdk = [28], shadows = [RecordingShadowPixelCopy::class])
        @GraphicsMode(GraphicsMode.Mode.NATIVE)
        fun `a window that turns secure during the copy is recorded fully masked`() {
            val h = captureHarness()
            RecordingShadowPixelCopy.reset()
            RecordingShadowPixelCopy.onRequest = {
                it.eraseColor(Color.WHITE)
                // Without a relayout, so the copy isn't discarded as a redraw.
                h.window.attributes.flags = h.window.attributes.flags or WindowManager.LayoutParams.FLAG_SECURE
            }
            try {
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))

                assertEquals(1, RecordingShadowPixelCopy.requests.size)
                val bitmap = screenshotBitmap(h.fake)
                try {
                    for (x in 0 until bitmap.width) {
                        for (y in 0 until bitmap.height) {
                            val pixel = bitmap.getPixel(x, y)
                            assertTrue(Color.red(pixel) < 10 && Color.green(pixel) < 10 && Color.blue(pixel) < 10)
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }
    }

    @RunWith(ParameterizedRobolectricTestRunner::class)
    class ScreenshotCompressionTest(private val quality: Int) {
        private val fixture = PostHogReplayIntegrationTest()

        @get:Rule
        val tmpDir = fixture.tmpDir

        @BeforeTest
        fun setUp() = fixture.`set up`()

        @AfterTest
        fun tearDown() = fixture.`tear down`()

        companion object {
            @JvmStatic
            @Parameters(name = "compressionQuality={0}")
            fun qualities(): List<Array<Int>> = listOf(arrayOf(0), arrayOf(30), arrayOf(100))
        }

        @Test
        @Config(sdk = [28, 29, 30], shadows = [RecordingShadowPixelCopy::class])
        @GraphicsMode(GraphicsMode.Mode.NATIVE)
        fun `WebP encoding uses compression quality sampled before PixelCopy`() {
            val h = fixture.screenshotCaptureHarness()
            h.fx.config.sessionReplayConfig.screenshotCompressionQuality = quality
            RecordingShadowPixelCopy.reset()
            RecordingShadowPixelCopy.onRequest = { bitmap ->
                val pixels = IntArray(bitmap.width * bitmap.height) { i -> Color.rgb(i * 37 % 256, i * 71 % 256, i * 131 % 256) }
                bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                h.fx.config.sessionReplayConfig.screenshotCompressionQuality = if (quality == 0) 100 else 0
            }
            try {
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                @Suppress("UNCHECKED_CAST")
                val events = h.fake.properties?.get("\$snapshot_data") as List<RREvent>
                val full = events.first { it.type == RREventType.FullSnapshot }
                val wireframe = ((full.data as Map<*, *>)["wireframes"] as List<*>).single() as RRWireframe
                val capturedBitmap = RecordingShadowPixelCopy.requests.single().bitmap
                assertEquals(assertNotNull(capturedBitmap.webpBase64(quality)), wireframe.base64)
                assertNotEquals(capturedBitmap.webpBase64(if (quality == 0) 100 else 0), wireframe.base64)
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }
    }

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `screenshot capture reuses a half resolution RGB565 destination`() {
        val h = screenshotCaptureHarness()
        h.fx.config.sessionReplayConfig.screenshotScale = 0.5f
        h.fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.RGB_565
        RecordingShadowPixelCopy.reset()
        try {
            h.hookLayout.layout(0, 0, 101, 99)
            h.child.layout(0, 0, 101, 20)

            assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))

            assertEquals(2, RecordingShadowPixelCopy.requests.size)
            val first = RecordingShadowPixelCopy.requests[0].bitmap
            val second = RecordingShadowPixelCopy.requests[1].bitmap
            assertTrue(first === second)
            assertEquals(51, first.width)
            assertEquals(50, first.height)
            assertEquals(Bitmap.Config.RGB_565, first.config)

            @Suppress("UNCHECKED_CAST")
            val events = h.fake.properties?.get("\$snapshot_data") as List<RREvent>
            val fullSnapshot = events.first { it.type == RREventType.FullSnapshot }
            val wireframes = (fullSnapshot.data as Map<*, *>)["wireframes"] as List<*>
            val wireframe = wireframes.single() as RRWireframe
            val density = h.hookLayout.resources.displayMetrics.density
            assertEquals((h.hookLayout.width / density).toInt(), wireframe.width)
            assertEquals((h.hookLayout.height / density).toInt(), wireframe.height)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    fun `screenshot masks round outward when scaled`() {
        val scaled = RectF()

        with(getSut()) {
            scaled.setScaledScreenshotMask(
                Rect(1, 3, 2, 4),
                scaleX = 51f / 101f,
                scaleY = 50f / 99f,
            )
        }

        assertEquals(RectF(0f, 1f, 2f, 3f), scaled)
    }

    private fun captureAndDecode(h: ScreenshotCaptureHarness): Bitmap {
        assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
        @Suppress("UNCHECKED_CAST")
        val events = h.fake.properties?.get("\$snapshot_data") as List<RREvent>
        val full = events.first { it.type == RREventType.FullSnapshot }
        val wireframe = ((full.data as Map<*, *>)["wireframes"] as List<*>).single() as RRWireframe
        val bytes = Base64.decode(assertNotNull(wireframe.base64).substringAfter(','), Base64.DEFAULT)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    @Test
    @Config(sdk = [28], qualifiers = "xxhdpi", shadows = [RecordingShadowPixelCopy::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `default scale captures one pixel per dp through a 2x intermediate on a density 3 screen`() {
        val h = screenshotCaptureHarness()
        h.hookLayout.layout(0, 0, 301, 299)
        RecordingShadowPixelCopy.reset()
        try {
            val frame = captureAndDecode(h)
            try {
                val request = RecordingShadowPixelCopy.requests.single()
                assertEquals(202, request.width)
                assertEquals(200, request.height)
                assertEquals(ceil(301 / 3f).toInt(), frame.width)
                assertEquals(ceil(299 / 3f).toInt(), frame.height)
            } finally {
                frame.recycle()
            }
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [28], qualifiers = "xxhdpi", shadows = [RecordingShadowPixelCopy::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `explicit scale keeps its meaning and copies straight into the target at a 2 to 1 ratio`() {
        val h = screenshotCaptureHarness()
        h.fx.config.sessionReplayConfig.screenshotScale = 0.5f
        h.hookLayout.layout(0, 0, 301, 299)
        RecordingShadowPixelCopy.reset()
        try {
            val frame = captureAndDecode(h)
            try {
                val request = RecordingShadowPixelCopy.requests.single()
                assertEquals(151, request.width)
                assertEquals(150, request.height)
                assertEquals(151, frame.width)
                assertEquals(150, frame.height)
            } finally {
                frame.recycle()
            }
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [28], qualifiers = "xhdpi", shadows = [RecordingShadowPixelCopy::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `default scale on a density 2 screen copies straight into the target`() {
        val h = screenshotCaptureHarness()
        h.hookLayout.layout(0, 0, 101, 99)
        RecordingShadowPixelCopy.reset()
        try {
            val frame = captureAndDecode(h)
            try {
                val request = RecordingShadowPixelCopy.requests.single()
                assertEquals(51, request.width)
                assertEquals(50, request.height)
                assertEquals(51, frame.width)
                assertEquals(50, frame.height)
            } finally {
                frame.recycle()
            }
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [28], qualifiers = "mdpi", shadows = [RecordingShadowPixelCopy::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `default scale captures full resolution at density 1`() {
        val h = screenshotCaptureHarness()
        h.hookLayout.layout(0, 0, 101, 99)
        RecordingShadowPixelCopy.reset()
        try {
            val frame = captureAndDecode(h)
            try {
                val request = RecordingShadowPixelCopy.requests.single()
                assertEquals(101, request.width)
                assertEquals(99, request.height)
                assertEquals(101, frame.width)
                assertEquals(99, frame.height)
            } finally {
                frame.recycle()
            }
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [28], qualifiers = "xxhdpi", shadows = [RecordingShadowPixelCopy::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `masks still cover the masked view after the filtered downscale`() {
        val h = screenshotCaptureHarness()
        h.fx.config.sessionReplayConfig.screenshotCompressionQuality = 100
        h.hookLayout.layout(0, 0, 300, 300)
        // Edges off the 3 px grid: the 2x copy maps x to 40.67 and 119.33, rounded out to 40 and 120,
        // so frame columns 20 until 60 must be fully masked.
        h.child.layout(61, 61, 179, 179)
        val mask = Rect()
        assertTrue(h.child.getGlobalVisibleRect(mask))
        assertEquals(61, mask.left)
        assertEquals(179, mask.right)
        RecordingShadowPixelCopy.reset()
        // White, not a colour: WebP stores chroma at half resolution, which would tint the mask edge.
        RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.WHITE) }
        try {
            val frame = captureAndDecode(h)
            try {
                assertEquals(100, frame.width)
                assertEquals(200, RecordingShadowPixelCopy.requests.single().width)
                // Masks have 10 px rounded corners, so skip rows that reach them.
                val rows = ceil(mask.top / 3f).toInt() + 4 until minOf(mask.bottom / 3 - 4, frame.height)
                for (y in rows) {
                    for (x in 20 until 60) {
                        val pixel = frame.getPixel(x, y)
                        assertTrue(Color.green(pixel) < 32, "pixel ($x, $y) shows the masked view: ${Integer.toHexString(pixel)}")
                    }
                }
                for (column in listOf(19, 60)) {
                    assertTrue(Color.green(frame.getPixel(column, mask.centerY() / 3)) > 200, "column $column should stay unmasked")
                }
            } finally {
                frame.recycle()
            }
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @RunWith(ParameterizedRobolectricTestRunner::class)
    class ScreenshotDimensionsTest(private val scale: Float, private val width: Int, private val height: Int) {
        private val fixture = PostHogReplayIntegrationTest()

        @get:Rule
        val tmpDir = fixture.tmpDir

        @BeforeTest
        fun setUp() = fixture.`set up`()

        @AfterTest
        fun tearDown() = fixture.`tear down`()

        companion object {
            @JvmStatic
            @Parameters(name = "scale={0}, resizedSource={1}x{2}")
            fun dimensions(): List<Array<Any>> =
                listOf(1f, 0.5f, 0.1f).flatMap { scale ->
                    listOf(0 to 100, 100 to 0, -1 to 100, 100 to -1, 101 to 100, 100 to 101).map { (width, height) ->
                        arrayOf(scale, width, height)
                    }
                }
        }

        @Test
        @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
        fun `screenshot capture discards a source resized during PixelCopy`() {
            val h = fixture.screenshotCaptureHarness(enableMaskAlignmentVerification = false)
            h.fx.config.sessionReplayConfig.screenshotScale = scale
            try {
                DrawSequenceShadowPixelCopy.onRequest = {
                    h.hookLayout.layout(0, 0, width, height)
                }

                assertFalse(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                assertEquals(0, h.fake.captures)

                DrawSequenceShadowPixelCopy.onRequest = null
                h.hookLayout.layout(0, 0, 100, 100)
                assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                assertEquals(1, h.fake.captures)
            } finally {
                DrawSequenceShadowPixelCopy.onRequest = null
                h.fx.sut.uninstall()
            }
        }
    }

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `timed out PixelCopy lease stays quarantined while later captures complete`() {
        val h = screenshotCaptureHarness()
        h.fx.config.sessionReplayConfig.screenshotScale = 0.5f
        h.fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.RGB_565
        RecordingShadowPixelCopy.reset()
        RecordingShadowPixelCopy.defer = true
        try {
            assertFalse(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            val timedOutBitmap = RecordingShadowPixelCopy.requests.single().bitmap
            assertFalse(timedOutBitmap.isRecycled)

            RecordingShadowPixelCopy.defer = false
            assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            assertEquals(2, RecordingShadowPixelCopy.requests.size)
            assertFalse(timedOutBitmap === RecordingShadowPixelCopy.requests[1].bitmap)
            assertFalse(timedOutBitmap.isRecycled)

            RecordingShadowPixelCopy.complete(0)
            assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))

            assertEquals(3, RecordingShadowPixelCopy.requests.size)
            assertTrue(timedOutBitmap === RecordingShadowPixelCopy.requests[2].bitmap)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `invalid RGB565 destination falls back once to ARGB8888`() {
        val h = screenshotCaptureHarness()
        h.fx.config.sessionReplayConfig.screenshotScale = 0.5f
        h.fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.RGB_565
        RecordingShadowPixelCopy.reset()
        try {
            RecordingShadowPixelCopy.result = PixelCopy.ERROR_DESTINATION_INVALID
            assertFalse(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            val rejectedBitmap = RecordingShadowPixelCopy.requests.single().bitmap
            assertEquals(Bitmap.Config.RGB_565, rejectedBitmap.config)
            assertTrue(rejectedBitmap.isRecycled)

            RecordingShadowPixelCopy.result = PixelCopy.SUCCESS
            assertTrue(h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))

            assertEquals(2, RecordingShadowPixelCopy.requests.size)
            assertEquals(Bitmap.Config.ARGB_8888, RecordingShadowPixelCopy.requests[1].bitmap.config)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    private class VisibleRectHookView(
        context: Context,
        private val onGetGlobalVisibleRect: (Rect, Point?) -> Unit,
    ) : View(context) {
        override fun getGlobalVisibleRect(
            rect: Rect,
            globalOffset: Point?,
        ): Boolean {
            onGetGlobalVisibleRect(rect, globalOffset)
            return true
        }
    }

    @Test
    fun `disabled verification does not run a draw-time mask walk during capture`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        val activity = createActivity()
        shadowOf(Looper.getMainLooper()).idle()
        var visibleRectCalls = 0
        val child = VisibleRectHookView(activity) { _, _ -> visibleRectCalls++ }
        val root = FrameLayout(activity).apply { addView(child) }
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        root.layout(0, 0, 100, 100)
        child.layout(0, 0, 100, 20)
        visibleRectCalls = 0
        val drawState = WindowDrawState()
        drawState.beginLegacyCapture()

        try {
            fx.sut.onDrawCallback(root, drawState)

            assertEquals(0, visibleRectCalls)
        } finally {
            drawState.finishLegacyCapture()
            fx.sut.uninstall()
        }
    }

    // A class name the production Compose-view heuristic accepts, so a window containing it is
    // treated as Compose-rooted.
    private class FakeAndroidComposeView(context: Context) : View(context)

    private class ThrowingChildFrameLayout(context: Context) : FrameLayout(context) {
        override fun getChildAt(index: Int): View? {
            throw IllegalStateException("broken hierarchy")
        }
    }

    @Test
    fun `compose rooted window uses the verified path when verification is disabled`() {
        // A Compose redraw can never be classified as animation-only, so on the legacy path
        // every frame is discarded. Compose-rooted windows must use the verified path instead,
        // so the legacy animation-redraw classifier never runs for them.
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val root = FrameLayout(activity).apply { addView(FakeAndroidComposeView(activity)) }
            root.setHasTransientState(true)
            val drawState = WindowDrawState()
            drawState.recordDraw()

            fx.sut.onDrawCallback(root, drawState)

            assertFalse(drawState.isOnlyAnimationRedraw)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `compose rooted cache invalidates when layout changes`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val root =
                FrameLayout(activity).apply {
                    addView(View(activity))
                    setHasTransientState(true)
                }
            val drawState = WindowDrawState()
            drawState.recordDraw()
            fx.sut.onDrawCallback(root, drawState)
            assertTrue(drawState.isOnlyAnimationRedraw)

            root.addView(FakeAndroidComposeView(activity))
            drawState.recordLayout()
            drawState.recordDraw()

            fx.sut.onDrawCallback(root, drawState)

            assertFalse(drawState.isOnlyAnimationRedraw)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `compose detection failures fall back to the legacy classifier`() {
        val messages = Collections.synchronizedList(mutableListOf<String>())
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        fx.config.logger =
            object : PostHogLogger {
                override fun log(message: String) {
                    messages.add(message)
                }

                override fun isEnabled(): Boolean = true
            }
        try {
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val root =
                ThrowingChildFrameLayout(activity).apply {
                    addView(View(activity))
                    setHasTransientState(true)
                }
            val drawState = WindowDrawState()
            drawState.recordDraw()

            fx.sut.onDrawCallback(root, drawState)

            assertTrue(drawState.isOnlyAnimationRedraw)
            assertTrue(messages.any { it.contains("Compose view detection failed") })
        } finally {
            fx.sut.uninstall()
        }
    }

    private class OnceThrowingChildFrameLayout(context: Context) : FrameLayout(context) {
        private var thrown = false

        override fun getChildAt(index: Int): View? {
            if (!thrown) {
                thrown = true
                throw IllegalStateException("broken hierarchy")
            }
            return super.getChildAt(index)
        }
    }

    @Test
    fun `compose detection failure is not cached and re-runs on the next draw`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val root =
                OnceThrowingChildFrameLayout(activity).apply {
                    addView(FakeAndroidComposeView(activity))
                    setHasTransientState(true)
                }
            val drawState = WindowDrawState()
            drawState.recordDraw()

            fx.sut.onDrawCallback(root, drawState)
            assertTrue(drawState.isOnlyAnimationRedraw)

            drawState.recordDraw()
            fx.sut.onDrawCallback(root, drawState)

            assertFalse(drawState.isOnlyAnimationRedraw)
        } finally {
            fx.sut.uninstall()
        }
    }

    private class CountingChildFrameLayout(context: Context) : FrameLayout(context) {
        var childWalkCount = 0

        override fun getChildAt(index: Int): View? {
            childWalkCount++
            return super.getChildAt(index)
        }
    }

    @Test
    fun `positive compose verdict survives a layout without re-walking the tree`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val root =
                CountingChildFrameLayout(activity).apply {
                    addView(FakeAndroidComposeView(activity))
                    setHasTransientState(true)
                }
            val drawState = WindowDrawState()
            drawState.recordDraw()

            fx.sut.onDrawCallback(root, drawState)
            assertFalse(drawState.isOnlyAnimationRedraw)
            val walkCountAfterFirstDraw = root.childWalkCount
            assertTrue(walkCountAfterFirstDraw > 0)

            drawState.recordLayout()
            drawState.recordDraw()
            fx.sut.onDrawCallback(root, drawState)

            assertEquals(walkCountAfterFirstDraw, root.childWalkCount)
            assertFalse(drawState.isOnlyAnimationRedraw)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `negative compose verdict is not re-walked on the first draw after every layout`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val root =
                CountingChildFrameLayout(activity).apply {
                    addView(View(activity))
                    setHasTransientState(true)
                }
            val drawState = WindowDrawState()
            drawState.recordDraw()

            fx.sut.onDrawCallback(root, drawState)
            val walkCountAfterFirstDraw = root.childWalkCount
            assertTrue(walkCountAfterFirstDraw > 0)

            // A layout clears the "not Compose" verdict so lazily mounted Compose is still picked
            // up, but the re-check is rate-limited, so the next draw must not re-walk the tree.
            drawState.recordLayout()
            drawState.recordDraw()
            fx.sut.onDrawCallback(root, drawState)

            assertEquals(walkCountAfterFirstDraw, root.childWalkCount)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `non compose window keeps the legacy classifier when verification is disabled`() {
        // Control for the Compose routing test: a plain View window still runs the legacy
        // animation-redraw classifier.
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val root = FrameLayout(activity).apply { addView(View(activity)) }
            root.setHasTransientState(true)
            val drawState = WindowDrawState()
            drawState.recordDraw()

            fx.sut.onDrawCallback(root, drawState)

            assertTrue(drawState.isOnlyAnimationRedraw)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `warns after consecutive screenshot discards`() {
        // A blank recording is silent: each discard logs a debug line, but nothing tells the
        // customer the recording is empty. A run of discards must raise one warning.
        val messages = Collections.synchronizedList(mutableListOf<String>())
        val (fx, _) = screenshotFixture()
        fx.config.logger =
            object : PostHogLogger {
                override fun log(message: String) {
                    messages.add(message)
                }

                override fun isEnabled(): Boolean = true
            }
        try {
            val activity = createActivity()
            shadowOf(Looper.getMainLooper()).idle()
            val decorView = activity.window.decorView
            makeWindowVisible(decorView)
            val status = ViewTreeSnapshotStatus(mock<NextDrawListener>())
            fx.sut.decorViews[decorView] = status

            // A mock window has no decor, so PixelCopy throws and every capture is discarded.
            repeat(2) {
                fx.sut.captureSnapshot(WeakReference(decorView), WeakReference(mock<Window>()))
            }
            assertFalse(messages.any { it.contains("screenshots in a row") })

            status.drawState.resetSnapshotState()
            repeat(3) {
                fx.sut.captureSnapshot(WeakReference(decorView), WeakReference(mock<Window>()))
            }

            assertEquals(1, messages.count { it.contains("screenshots in a row") })
        } finally {
            fx.sut.uninstall()
        }
    }

    // Bitmap.createBitmap only throws for a degenerate size, but a zero/negative-size view is
    // already filtered out earlier by isVisible(), before this code is reached (getWidth/
    // getHeight are final so a call-counting View can't fake that out either). Shadowing
    // Bitmap.createBitmap directly, gated on a sentinel width so unrelated bitmap allocation
    // (e.g. theme inflation) still goes through the real implementation, is the actual lever
    // for exercising this catch block.
    @Implements(Bitmap::class)
    class ThrowingShadowBitmap {
        companion object {
            const val SOURCE_ALLOCATION_FAILURE_WIDTH = 823476
            const val ALLOCATION_FAILURE_WIDTH = SOURCE_ALLOCATION_FAILURE_WIDTH / 2
            var allocationFailures = 0

            @JvmStatic
            @Implementation
            fun createBitmap(
                width: Int,
                height: Int,
                config: Bitmap.Config,
            ): Bitmap {
                if (width == ALLOCATION_FAILURE_WIDTH) {
                    allocationFailures++
                    throw IllegalArgumentException("Injected screenshot allocation failure")
                }
                return ReflectionHelpers.callStaticMethod(
                    ShadowLegacyBitmap::class.java,
                    "createBitmap",
                    ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, width),
                    ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, height),
                    ReflectionHelpers.ClassParameter.from(Bitmap.Config::class.java, config),
                )
            }
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ThrowingShadowBitmap::class])
    fun `bitmap allocation failure feeds the discard counter`() {
        val messages = Collections.synchronizedList(mutableListOf<String>())
        val (fx, _) = screenshotFixture()
        fx.config.sessionReplayConfig.screenshotScale = 0.5f
        ThrowingShadowBitmap.allocationFailures = 0
        val context = ApplicationProvider.getApplicationContext<Context>()
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val decorView = View(context)
        val window = mock<Window>()
        fx.config.logger =
            object : PostHogLogger {
                override fun log(message: String) {
                    messages.add(message)
                }

                override fun isEnabled(): Boolean = true
            }
        try {
            // Attach via WindowManager (not an Activity's themed decor) so isVisible() sees a
            // real attached, visible view without going through theme drawable inflation, which
            // would otherwise route unrelated Bitmap allocations through the sentinel-gated
            // shadow below.
            decorView.layout(0, 0, ThrowingShadowBitmap.SOURCE_ALLOCATION_FAILURE_WIDTH, 10)
            windowManager.addView(
                decorView,
                WindowManager.LayoutParams(WindowManager.LayoutParams.TYPE_APPLICATION),
            )
            shadowOf(Looper.getMainLooper()).idle()
            decorView.layout(0, 0, ThrowingShadowBitmap.SOURCE_ALLOCATION_FAILURE_WIDTH, 10)
            makeWindowVisible(decorView)
            fx.sut.decorViews[decorView] = ViewTreeSnapshotStatus(mock<NextDrawListener>())

            repeat(3) {
                fx.sut.captureSnapshot(WeakReference(decorView), WeakReference(window))
            }

            assertEquals(3, ThrowingShadowBitmap.allocationFailures)
            assertEquals(
                3,
                messages.count { it.contains("screenshot setup failed") && it.contains("Injected screenshot allocation failure") },
            )
            assertEquals(1, messages.count { it.contains("screenshots in a row") })
        } finally {
            fx.sut.uninstall()
            if (decorView.isAttachedToWindow) windowManager.removeViewImmediate(decorView)
            ThrowingShadowBitmap.allocationFailures = 0
            // Capture runs on a worker and only receives a weak reference to this mock.
            Reference.reachabilityFence(window)
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ShadowPixelCopy::class])
    fun `a concurrent capture's visibility check does not race a delayed screenshot mask walk's shared scratch objects`() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val fx =
            createIntegrationWithRealQueue(
                flagActive = true,
                hasFetched = true,
                integrationContext = appContext,
            )
        fx.config.sessionReplayConfig.verifyScreenshotMaskAlignment = true
        val fake = PostHogFake()
        PostHogSessionManager.startSession()
        fx.sut.install(
            object : PostHogInterface by fake {
                override fun getSessionId(): UUID? = PostHogSessionManager.getActiveSessionId()
            },
        )
        fx.sut.start(resumeCurrent = true)
        val activity = createActivity()
        shadowOf(Looper.getMainLooper()).idle()

        val guardedEntered = CountDownLatch(1)
        val releaseGuardedCall = CountDownLatch(1)
        val concurrentEntered = CountDownLatch(1)
        val guardedTimedOut = AtomicBoolean(false)
        val guardedRectWasCorrupted = AtomicBoolean(false)
        val guardedPointWasCorrupted = AtomicBoolean(false)
        val guardedRect = AtomicReference<Rect>()
        val guardedPoint = AtomicReference<Point>()
        val guardedVisibilityCalls = AtomicInteger(0)
        val concurrentReusedGuardedRect = AtomicBoolean(false)
        val concurrentReusedGuardedPoint = AtomicBoolean(false)
        val guardedRectValue = Rect(1, 2, 30, 40)
        val guardedPointValue = Point(5, 6)

        val guardedView =
            VisibleRectHookView(activity) { rect, point ->
                // The first call is the pre-copy walk. Delay the callback's post-copy walk.
                if (guardedVisibilityCalls.incrementAndGet() == 2) {
                    guardedRect.set(rect)
                    guardedPoint.set(point)
                    rect.set(guardedRectValue)
                    point?.set(guardedPointValue.x, guardedPointValue.y)
                    guardedEntered.countDown()
                    if (!releaseGuardedCall.await(5, TimeUnit.SECONDS)) {
                        guardedTimedOut.set(true)
                    }
                    guardedRectWasCorrupted.set(rect != guardedRectValue)
                    guardedPointWasCorrupted.set(point != guardedPointValue)
                }
            }
        val concurrentView =
            VisibleRectHookView(activity) { rect, point ->
                concurrentReusedGuardedRect.set(rect === guardedRect.get())
                concurrentReusedGuardedPoint.set(point === guardedPoint.get())
                rect.set(100, 200, 300, 400)
                point?.set(500, 600)
                concurrentEntered.countDown()
            }
        val guardedRoot = FrameLayout(activity).apply { addView(guardedView) }
        val outerRoot =
            FrameLayout(activity).apply {
                addView(guardedRoot)
                addView(concurrentView)
            }
        activity.setContentView(outerRoot)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        outerRoot.layout(0, 0, 100, 100)
        guardedRoot.layout(0, 0, 100, 50)
        guardedView.layout(0, 0, 50, 50)
        concurrentView.layout(50, 0, 100, 50)
        fx.sut.decorViews[guardedRoot] = ViewTreeSnapshotStatus(mock<NextDrawListener>())
        fx.sut.decorViews[concurrentView] = ViewTreeSnapshotStatus(mock<NextDrawListener>())
        val executor = Executors.newFixedThreadPool(2)

        try {
            val concurrentFuture =
                executor.submit {
                    try {
                        assertTrue(guardedEntered.await(3, TimeUnit.SECONDS))
                        fx.sut.generateSnapshot(
                            WeakReference(concurrentView),
                            WeakReference(activity.window),
                        )
                    } finally {
                        releaseGuardedCall.countDown()
                    }
                }
            val screenshotFuture =
                executor.submit {
                    fx.sut.generateSnapshot(
                        WeakReference(guardedRoot),
                        WeakReference(activity.window),
                    )
                }
            assertTrue(
                awaitDraining(guardedEntered, 3000),
                "The delayed screenshot callback did not reach its guarded post-copy mask walk",
            )

            val callsOverlapped = concurrentEntered.count == 0L
            releaseGuardedCall.countDown()
            awaitDraining(screenshotFuture, 3000)
            awaitDraining(concurrentFuture, 3000)

            assertFalse(guardedTimedOut.get(), "The guarded visibility hook timed out")
            val overlappingCallsWereSafe =
                !concurrentReusedGuardedRect.get() &&
                    !concurrentReusedGuardedPoint.get() &&
                    !guardedRectWasCorrupted.get() &&
                    !guardedPointWasCorrupted.get()
            assertTrue(
                !callsOverlapped || overlappingCallsWereSafe,
                "An unguarded visibility call entered during the delayed screenshot mask walk and reused " +
                    "its Rect=${concurrentReusedGuardedRect.get()} and Point=${concurrentReusedGuardedPoint.get()}; " +
                    "guarded Rect corrupted=${guardedRectWasCorrupted.get()}, " +
                    "Point corrupted=${guardedPointWasCorrupted.get()}",
            )
        } finally {
            releaseGuardedCall.countDown()
            executor.shutdownNow()
            fx.sut.uninstall()
        }
    }

    // Robolectric's main looper only advances via idle() on the test thread. A bare
    // latch/future wait would deadlock work that hops onto main (runOnMainThreadBlocking),
    // so these alternate idle() with a short wait -- call only from the test thread.
    private fun awaitDraining(
        latch: CountDownLatch,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (latch.await(20, TimeUnit.MILLISECONDS)) return true
        }
        return latch.await(0, TimeUnit.MILLISECONDS)
    }

    private fun <T> awaitDraining(
        future: Future<T>,
        timeoutMs: Long,
    ): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            try {
                return future.get(20, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                // keep draining
            }
        }
        // Loop already drained past the deadline, so this is a last-chance grab, not another wait.
        return future.get(0, TimeUnit.MILLISECONDS)
    }

    private fun maskWalk(vararg rects: Rect): PostHogReplayIntegration.MaskWalk {
        return PostHogReplayIntegration.MaskWalk().apply { this.rects.addAll(rects) }
    }

    private fun poisonedWalk(): PostHogReplayIntegration.MaskWalk {
        return PostHogReplayIntegration.MaskWalk().apply { poisoned = true }
    }

    private fun dirtyDrawState(): WindowDrawState {
        return WindowDrawState().apply { isOnDrawnCalled = true }
    }

    @Test
    fun `frame is kept when nothing redrew during the capture`() {
        val sut = getSut()

        assertTrue(sut.shouldKeepFrame(WindowDrawState(), maskWalk(), maskWalk()))
    }

    @Test
    fun `clean frame is discarded after a layout pass`() {
        val sut = getSut()
        val drawState = WindowDrawState().apply { didLayoutSinceReset = true }

        assertFalse(sut.shouldKeepFrame(drawState, maskWalk(), maskWalk()))
    }

    @Test
    fun `clean frame is discarded when mask rects changed across the capture`() {
        val sut = getSut()

        assertFalse(
            sut.shouldKeepFrame(
                WindowDrawState(),
                maskWalk(Rect(0, 0, 10, 10)),
                maskWalk(Rect(0, 20, 10, 30)),
            ),
        )
    }

    @Test
    fun `dirty frame is kept when mask rects are unchanged across the capture`() {
        // Pixel-only redraws (spinners, GIFs, Lottie) must be kept, else loading screens vanish.
        val sut = getSut()

        assertTrue(
            sut.shouldKeepFrame(
                dirtyDrawState(),
                maskWalk(Rect(0, 0, 10, 10), Rect(5, 50, 90, 70)),
                maskWalk(Rect(0, 0, 10, 10), Rect(5, 50, 90, 70)),
            ),
        )
    }

    @Test
    fun `dirty frame is discarded when mask rects moved across the capture`() {
        val sut = getSut()

        assertFalse(
            sut.shouldKeepFrame(
                dirtyDrawState(),
                maskWalk(Rect(0, 0, 10, 10)),
                maskWalk(Rect(0, 20, 10, 30)),
            ),
        )
    }

    @Test
    fun `dirty frame is discarded when a mask rect appeared or disappeared mid-capture`() {
        // A masked widget removed mid-capture leaves its content in the bitmap with no rect.
        val sut = getSut()

        assertFalse(
            sut.shouldKeepFrame(
                dirtyDrawState(),
                maskWalk(Rect(0, 0, 10, 10)),
                maskWalk(),
            ),
        )
    }

    @Test
    fun `dirty frame is discarded after a layout pass even with unchanged mask rects`() {
        // A layout pass can move structure the rect comparison can't see.
        val sut = getSut()
        val drawState = dirtyDrawState().apply { didLayoutSinceReset = true }

        assertFalse(sut.shouldKeepFrame(drawState, maskWalk(Rect(0, 0, 10, 10)), maskWalk(Rect(0, 0, 10, 10))))
    }

    @Test
    fun `dirty frame is discarded when either mask walk is poisoned`() {
        // A poisoned walk may be missing rects, so rect equality proves nothing.
        val sut = getSut()

        assertFalse(sut.shouldKeepFrame(dirtyDrawState(), poisonedWalk(), maskWalk()))
        assertFalse(sut.shouldKeepFrame(dirtyDrawState(), maskWalk(), poisonedWalk()))
    }

    @Test
    fun `frame with a poisoned walk is discarded even when nothing redrew`() {
        // The clean-frame path must not bypass poison: incomplete rects ship unmasked content.
        val sut = getSut()

        assertFalse(sut.shouldKeepFrame(WindowDrawState(), poisonedWalk(), maskWalk()))
        assertFalse(sut.shouldKeepFrame(WindowDrawState(), maskWalk(), poisonedWalk()))
    }

    // Runs [onWalkTouch] per mask-walk visit, so tests can inject changes between the walks.
    private class WalkHookLayout(context: Context) : FrameLayout(context) {
        var onWalkTouch: (() -> Unit)? = null
        var onVisibilityRead: (() -> Unit)? = null
        var onGlobalRectRead: (() -> Unit)? = null
        val visitedChildIndexes = mutableListOf<Int>()

        override fun isShown(): Boolean {
            onVisibilityRead?.invoke()
            return super.isShown()
        }

        override fun getGlobalVisibleRect(
            rect: Rect,
            offset: Point?,
        ): Boolean {
            onGlobalRectRead?.invoke()
            return super.getGlobalVisibleRect(rect, offset)
        }

        override fun getChildAt(index: Int): View? {
            visitedChildIndexes.add(index)
            onWalkTouch?.invoke()
            return super.getChildAt(index)
        }
    }

    private fun sceneLayer(
        view: View,
        window: Window,
        status: ViewTreeSnapshotStatus,
        x: Int = 0,
        y: Int = 0,
        dimAmount: Float = 0f,
        windowAlpha: Float = 1f,
    ): Any {
        val constructor =
            PostHogReplayIntegration::class.java.declaredClasses.single { it.simpleName == "SceneLayer" }
                .declaredConstructors.single().apply { isAccessible = true }
        return constructor.newInstance(view, window, status, x, y, view.width, view.height, dimAmount, windowAlpha)
    }

    private fun captureScene(
        sut: PostHogReplayIntegration,
        layers: List<Any>,
    ): Boolean =
        ReflectionHelpers.callInstanceMethod(
            sut,
            "generateSceneSnapshot",
            ReflectionHelpers.ClassParameter.from(List::class.java, layers),
            ReflectionHelpers.ClassParameter.from(
                Long::class.javaPrimitiveType,
                ReflectionHelpers.getField<Long>(sut, "snapshotGeneration"),
            ),
        )

    @Test
    @Config(sdk = [28], shadows = [RecordingShadowPixelCopy::class])
    fun `scene capture reads window metadata and masks on main`() {
        for (verified in listOf(false, true)) {
            val h = screenshotCaptureHarness(verified)
            val reads = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())

            fun record(name: String) {
                reads.add(name to (Looper.myLooper() == Looper.getMainLooper()))
            }
            val attributes = h.window.attributes.apply { title = "test/CheckoutActivity" }
            val window =
                mock<Window> {
                    on { this.attributes } doAnswer {
                        record("window attributes")
                        attributes
                    }
                }
            val base = h.window.decorView
            val baseStatus = h.fx.sut.decorViews.getOrPut(base) { ViewTreeSnapshotStatus(mock<NextDrawListener>()) }
            val layers =
                listOf(
                    sceneLayer(base, window, baseStatus),
                    sceneLayer(h.hookLayout, window, h.status, dimAmount = 0.35f),
                )
            h.hookLayout.onWalkTouch = { record("dialog mask") }
            h.hookLayout.onVisibilityRead = { record("dialog visibility") }
            RecordingShadowPixelCopy.reset()
            try {
                val future = createReplayExecutor().submit(Callable { captureScene(h.fx.sut, layers) })
                assertTrue(awaitDraining(future, 4000), "verified=$verified")
                assertEquals(2, RecordingShadowPixelCopy.requests.size)
                assertTrue(reads.any { it.first == "window attributes" })
                assertTrue(reads.any { it.first == "dialog mask" })
                assertTrue(reads.any { it.first == "dialog visibility" })
                assertTrue(reads.all { it.second }, "verified=$verified read scene state off main: $reads")
                val events = h.fake.properties!!["\$snapshot_data"] as List<*>
                assertEquals("CheckoutActivity", ((events.first() as RRMetaEvent).data as Map<*, *>)["href"])
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }
    }

    @Test
    @Config(sdk = [28], shadows = [RecordingShadowPixelCopy::class])
    fun `timed out scene validation leaves history available for retry`() {
        val h = screenshotCaptureHarness()
        val capture = AtomicReference<Future<Boolean>>()
        var waitForTimeout = true
        var observedTimeout = false
        val attributes =
            mock<WindowManager.LayoutParams> {
                on { title } doAnswer {
                    if (waitForTimeout) {
                        // Metadata validation has started, but the worker abandons its result.
                        assertFalse(capture.get().get(3, TimeUnit.SECONDS))
                        observedTimeout = true
                    }
                    "test/CheckoutActivity"
                }
            }
        val window = mock<Window> { on { this.attributes } doReturn attributes }
        val layers = listOf(sceneLayer(h.hookLayout, window, h.status))
        RecordingShadowPixelCopy.reset()
        try {
            val future = createReplayExecutor().submit(Callable { captureScene(h.fx.sut, layers) })
            capture.set(future)
            assertFalse(awaitDraining(future, 5000))
            assertTrue(observedTimeout)
            assertEquals(0, h.fake.captures)
            assertNull(ReflectionHelpers.getField<Any?>(h.fx.sut, "lastScene"))
            assertNull(ReflectionHelpers.getField<Any?>(h.fx.sut, "sceneViewport"))
            val copies = RecordingShadowPixelCopy.requests.size

            waitForTimeout = false
            assertTrue(captureScene(h.fx.sut, layers))
            assertEquals(copies, RecordingShadowPixelCopy.requests.size)
            val events = h.fake.properties!!["\$snapshot_data"] as List<*>
            assertTrue(events[0] is RRMetaEvent)
            assertTrue(events[1] is RRFullSnapshotEvent)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [28, 35], shadows = [RecordingShadowPixelCopy::class])
    fun `windows requiring capture only walk the capture baseline before PixelCopy`() {
        val h = screenshotCaptureHarness()
        var walks = 0
        val walksAtCopy = mutableListOf<Int>()
        h.hookLayout.onWalkTouch = { walks++ }
        RecordingShadowPixelCopy.reset()
        RecordingShadowPixelCopy.onRequest = { walksAtCopy.add(walks) }

        fun capture() = captureScene(h.fx.sut, listOf(sceneLayer(h.hookLayout, h.window, h.status)))

        fun assertCapture() {
            walks = 0
            walksAtCopy.clear()
            assertTrue(capture())
            assertEquals(listOf(1), walksAtCopy)
        }
        try {
            assertCapture() // Uncached window.
            val copies = RecordingShadowPixelCopy.requests.size
            walks = 0
            assertTrue(capture())
            assertEquals(copies, RecordingShadowPixelCopy.requests.size)
            assertEquals(3, walks) // Reuse, cache commit and scene publication still validate masks.

            ReflectionHelpers.getField<MutableSet<View>>(h.fx.sut, "sceneDirtyViews").add(h.hookLayout)
            assertCapture()
            h.fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.RGB_565
            assertCapture()
            h.fx.config.sessionReplayConfig.maskAllTextInputs = false
            assertCapture()
            h.fx.config.sessionReplayConfig.maskAllImages = false
            assertCapture()
            h.hookLayout.layout(0, 0, 120, 100)
            assertCapture()
            h.hookLayout.layout(0, 0, 120, 140)
            assertCapture()
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [28], shadows = [SnapshotBoundaryShadowPixelCopy::class])
    fun `scene cache baseline follows painted masks when markers change and return`() {
        for (verified in listOf(false, true)) {
            val h = screenshotCaptureHarness(verified)
            val layers = listOf(sceneLayer(h.hookLayout, h.window, h.status))
            var unmaskedForCapture = false
            h.hookLayout.onGlobalRectRead = {
                if (!unmaskedForCapture) {
                    // The child starts masked but is unmasked while the screenshot is taken.
                    unmaskedForCapture = true
                    h.child.tag = "ph-no-mask"
                }
            }
            SnapshotBoundaryShadowPixelCopy.afterMasking = { h.child.tag = "ph-no-capture" }
            try {
                assertFalse(captureScene(h.fx.sut, layers), "verified=$verified")
                assertTrue(unmaskedForCapture)
                assertEquals(0, h.fake.captures)
                assertNull(ReflectionHelpers.getField<Any?>(h.fx.sut, "lastScene"))
                assertTrue((ReflectionHelpers.getField<Map<*, *>>(h.fx.sut, "sceneImages")).isEmpty())
                h.hookLayout.onGlobalRectRead = null
                SnapshotBoundaryShadowPixelCopy.afterMasking = null
                assertTrue(captureScene(h.fx.sut, layers), "verified=$verified")
                assertEquals(1, h.fake.captures)
            } finally {
                SnapshotBoundaryShadowPixelCopy.afterMasking = null
                h.fx.sut.uninstall()
            }
        }
    }

    @RunWith(AndroidJUnit4::class)
    @Config(sdk = [28, 35], qualifiers = "w600dp-h1000dp-mdpi", shadows = [RecordingShadowPixelCopy::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    class DialogSceneTest {
        private val fixture = PostHogReplayIntegrationTest()

        @get:Rule
        val tmpDir = fixture.tmpDir

        @BeforeTest
        fun setUp() = fixture.`set up`()

        @AfterTest
        fun tearDown() = fixture.`tear down`()

        private fun withDialog(test: (DialogSceneFixture, RealQueueFixture, PostHogFake, ViewTreeSnapshotStatus) -> Unit) {
            DialogSceneFixture().use { h ->
                fixture.mockCurtainsRoot(h.activity.window.decorView).use {
                    val (fx, fake) = fixture.screenshotFixture()
                    shadowOf(Looper.getMainLooper()).idle()
                    h.layoutContent()
                    val status = ViewTreeSnapshotStatus(mock<NextDrawListener>())
                    fx.sut.decorViews[h.root] = status
                    fx.config.sessionReplayConfig.screenshotScale = 0.5f
                    fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.RGB_565
                    RecordingShadowPixelCopy.reset()
                    try {
                        test(h, fx, fake, status)
                    } finally {
                        fx.sut.uninstall()
                        RecordingShadowPixelCopy.reset()
                    }
                }
            }
        }

        private fun capture(
            h: DialogSceneFixture,
            fx: RealQueueFixture,
            status: ViewTreeSnapshotStatus,
        ): Boolean {
            val base = h.activity.window.decorView
            val baseStatus = fx.sut.decorViews.getOrPut(base) { ViewTreeSnapshotStatus(mock<NextDrawListener>()) }
            val position = IntArray(2).also { h.root.getLocationOnScreen(it) }
            val layers =
                listOf(
                    fixture.sceneLayer(base, h.activity.window, baseStatus),
                    fixture.sceneLayer(
                        h.root,
                        h.dialog.window!!,
                        status,
                        position[0],
                        position[1],
                        0.48f,
                        h.dialog.window!!.attributes.alpha,
                    ),
                )
            return fixture.captureScene(fx.sut, layers)
        }

        private fun images(fake: PostHogFake): List<RRWireframe> {
            @Suppress("UNCHECKED_CAST")
            val events = fake.properties!!["\$snapshot_data"] as List<RREvent>
            @Suppress("UNCHECKED_CAST")
            return (events.first { it.type == RREventType.FullSnapshot }.data as Map<*, *>)["wireframes"] as List<RRWireframe>
        }

        @Test
        fun `secure flag changes invalidate cached Activity and dialog images without a redraw`() {
            for (targetDialog in listOf(false, true)) {
                withDialog { h, fx, fake, status ->
                    RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.RED) }
                    assertTrue(capture(h, fx, status))
                    val copies = RecordingShadowPixelCopy.requests.size
                    val window = if (targetDialog) h.dialog.window!! else h.activity.window
                    val targetIndex = if (targetDialog) 2 else 0
                    // Change only flags, without invalidating or requesting a window relayout.
                    window.attributes.flags = window.attributes.flags or WindowManager.LayoutParams.FLAG_SECURE
                    assertTrue(capture(h, fx, status))
                    assertEquals(copies, RecordingShadowPixelCopy.requests.size)
                    assertSolidBlack(images(fake)[targetIndex])
                    val other = bitmap(images(fake)[if (targetDialog) 0 else 2])
                    try {
                        assertTrue(Color.red(other.getPixel(200, 400)) > 200)
                    } finally {
                        other.recycle()
                    }
                    assertTrue(capture(h, fx, status))
                    assertEquals(copies, RecordingShadowPixelCopy.requests.size)

                    window.attributes.flags = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                    assertTrue(capture(h, fx, status))
                    assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
                    val restored = bitmap(images(fake)[targetIndex])
                    try {
                        assertTrue(Color.red(restored.getPixel(200, 400)) > 200)
                    } finally {
                        restored.recycle()
                    }
                }
            }
        }

        @Test
        fun `a dialog that turns secure during copy stays opaque despite window alpha`() =
            withDialog { h, fx, fake, status ->
                val window = h.dialog.window!!
                window.attributes = window.attributes.apply { alpha = 0.5f }
                RecordingShadowPixelCopy.onRequest = {
                    it.eraseColor(Color.RED)
                    if (RecordingShadowPixelCopy.requests.last().window === window) {
                        window.attributes.flags = window.attributes.flags or WindowManager.LayoutParams.FLAG_SECURE
                    }
                }
                assertTrue(capture(h, fx, status))
                assertSolidBlack(images(fake).last())
                val copies = RecordingShadowPixelCopy.requests.size
                assertTrue(capture(h, fx, status))
                assertEquals(copies, RecordingShadowPixelCopy.requests.size)

                window.attributes.flags = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.RED) }
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
                val restored = bitmap(images(fake).last())
                try {
                    assertEquals(128, Color.alpha(restored.getPixel(200, 400)))
                    assertTrue(Color.red(restored.getPixel(200, 400)) > 200)
                } finally {
                    restored.recycle()
                }
            }

        @Test
        fun `a secure flag set on an earlier layer during a later copy withholds the scene`() =
            withDialog { h, fx, fake, status ->
                RecordingShadowPixelCopy.onRequest = {
                    if (RecordingShadowPixelCopy.requests.last().window === h.dialog.window) {
                        val attributes = h.activity.window.attributes
                        attributes.flags = attributes.flags or WindowManager.LayoutParams.FLAG_SECURE
                    }
                }
                assertFalse(capture(h, fx, status))
                assertEquals(0, fake.captures)
                assertTrue(capture(h, fx, status))
                assertSolidBlack(images(fake).first())
            }

        @Test
        fun `scene scales dialog masks and preserves window and dim placement`() =
            withDialog { h, fx, fake, status ->
                RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.RED) }
                assertTrue(capture(h, fx, status))
                val request = RecordingShadowPixelCopy.requests.last()
                assertEquals(Bitmap.Config.ARGB_8888, request.config)
                assertEquals(300, request.width)
                assertEquals(500, request.height)
                val scene = images(fake)
                val dialogImage = scene.last()
                val density = h.root.resources.displayMetrics.density
                val position = IntArray(2).also { h.root.getLocationOnScreen(it) }
                assertEquals((position[0] / density).toInt(), dialogImage.x)
                assertEquals((position[1] / density).toInt(), dialogImage.y)
                assertEquals((h.root.width / density).toInt(), dialogImage.width)
                assertEquals((h.root.height / density).toInt(), dialogImage.height)
                assertEquals(scene.first().width, scene[1].width)
                assertEquals(scene.first().height, scene[1].height)
                assertDim(scene[1], 0.48f)
                val mask = Rect().also { assertTrue(h.masked.getGlobalVisibleRect(it)) }
                val image = bitmap(dialogImage)
                try {
                    val pixel = image.getPixel((mask.centerX() - position[0]) / 2, (mask.centerY() - position[1]) / 2)
                    assertTrue(Color.red(pixel) < 10 && Color.green(pixel) < 10 && Color.blue(pixel) < 10)
                    assertTrue(Color.red(image.getPixel(200, 400)) > 200)
                } finally {
                    image.recycle()
                }
            }

        @Test
        fun `new sensitive content during dialog copy discards instead of using stale masks`() =
            withDialog { h, fx, _, status ->
                h.masked.visibility = View.GONE
                RecordingShadowPixelCopy.onRequest = {
                    if (RecordingShadowPixelCopy.requests.last().window === h.dialog.window) {
                        h.masked.visibility = View.VISIBLE
                        fx.sut.onDrawCallback(h.root, status.drawState)
                    }
                }
                assertFalse(capture(h, fx, status))
            }

        @Test
        fun `window opacity invalidates cached dialog pixels and scales redaction alpha`() =
            withDialog { h, fx, fake, status ->
                RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.RED) }
                assertTrue(capture(h, fx, status))
                val copies = RecordingShadowPixelCopy.requests.size
                val window = h.dialog.window!!
                window.attributes = window.attributes.apply { alpha = 0.5f }
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
                val image = bitmap(images(fake).last())
                val mask = Rect().also { assertTrue(h.masked.getGlobalVisibleRect(it)) }
                val position = IntArray(2).also { h.root.getLocationOnScreen(it) }
                try {
                    assertEquals(128, Color.alpha(image.getPixel(200, 400)))
                    val maskedPixel = image.getPixel((mask.centerX() - position[0]) / 2, (mask.centerY() - position[1]) / 2)
                    assertEquals(128, Color.alpha(maskedPixel))
                    assertTrue(Color.red(maskedPixel) < 20)
                } finally {
                    image.recycle()
                }
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
                window.attributes = window.attributes.apply { alpha = 0.25f }
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 2, RecordingShadowPixelCopy.requests.size)
                val quarterOpacity = bitmap(images(fake).last())
                try {
                    assertEquals(64, Color.alpha(quarterOpacity.getPixel(200, 400)))
                } finally {
                    quarterOpacity.recycle()
                }
                window.attributes = window.attributes.apply { alpha = 1f }
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 3, RecordingShadowPixelCopy.requests.size)
                assertEquals(Bitmap.Config.ARGB_8888, RecordingShadowPixelCopy.requests.last().config)
            }

        @Test
        fun `color mode changes invalidate Activity pixels while dialog pixels remain reusable`() =
            withDialog { h, fx, _, status ->
                RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.RED) }
                assertTrue(capture(h, fx, status))
                val copies = RecordingShadowPixelCopy.requests.size
                fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.ARGB_8888
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
                assertEquals(Bitmap.Config.ARGB_8888, RecordingShadowPixelCopy.requests.last().config)
                fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.RGB_565
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 2, RecordingShadowPixelCopy.requests.size)
                assertEquals(Bitmap.Config.RGB_565, RecordingShadowPixelCopy.requests.last().config)
            }

        @Test
        fun `masking settings changing during capture discard the scene and allow retry`() =
            withDialog { h, fx, fake, status ->
                fx.config.sessionReplayConfig.maskAllTextInputs = false
                RecordingShadowPixelCopy.onRequest = {
                    it.eraseColor(Color.RED)
                    fx.config.sessionReplayConfig.maskAllTextInputs = true
                }
                assertFalse(capture(h, fx, status))
                assertEquals(0, fake.captures)
                assertNull(ReflectionHelpers.getField<Any?>(fx.sut, "lastScene"))
                assertTrue(capture(h, fx, status))
                assertEquals(1, fake.captures)
            }

        @Test
        fun `remote masking turning on during capture discards the scene and allows retry`() =
            withDialog { h, fx, fake, status ->
                fx.config.sessionReplayConfig.maskAllTextInputs = false
                val remoteMaskAllText = AtomicBoolean(false)
                whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenAnswer { remoteMaskAllText.get() }
                RecordingShadowPixelCopy.onRequest = {
                    it.eraseColor(Color.RED)
                    remoteMaskAllText.set(true)
                }
                assertFalse(capture(h, fx, status))
                assertEquals(0, fake.captures)
                assertNull(ReflectionHelpers.getField<Any?>(fx.sut, "lastScene"))
                assertTrue(capture(h, fx, status))
                assertEquals(1, fake.captures)
            }

        @Test
        fun `enabling remote text masking invalidates cached scene layers`() =
            assertMaskingSettingInvalidatesCache(maskImages = false, remote = true)

        @Test
        fun `enabling remote image masking invalidates cached scene layers`() =
            assertMaskingSettingInvalidatesCache(maskImages = true, remote = true)

        @Test
        fun `enabling text masking invalidates cached scene layers`() = assertMaskingSettingInvalidatesCache(maskImages = false)

        @Test
        fun `enabling image masking invalidates cached scene layers`() = assertMaskingSettingInvalidatesCache(maskImages = true)

        @Test
        fun `unverifiable masks withhold cached pixels until geometry is safe`() =
            withDialog { h, fx, fake, status ->
                h.masked.tag = "ph-no-mask"
                RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.RED) }
                assertTrue(capture(h, fx, status))
                val copies = RecordingShadowPixelCopy.requests.size
                val captures = fake.captures

                h.masked.tag = "ph-no-capture"
                h.masked.setHasTransientState(true)
                assertFalse(capture(h, fx, status))
                assertEquals(captures, fake.captures)
                assertEquals(copies, RecordingShadowPixelCopy.requests.size)

                h.masked.setHasTransientState(false)
                assertTrue(capture(h, fx, status))
                assertEquals(captures + 1, fake.captures)
                assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
            }

        @Test
        fun `unstable masked root cannot reuse an unmasked cached image`() =
            withDialog { h, fx, fake, status ->
                h.root.tag = "ph-no-mask"
                RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.RED) }
                assertTrue(capture(h, fx, status))
                val copies = RecordingShadowPixelCopy.requests.size
                val captures = fake.captures

                h.root.tag = "ph-no-capture"
                h.root.setHasTransientState(true)
                assertFalse(capture(h, fx, status))
                assertEquals(captures, fake.captures)
                assertEquals(copies, RecordingShadowPixelCopy.requests.size)

                h.root.setHasTransientState(false)
                assertTrue(capture(h, fx, status))
                assertEquals(captures + 1, fake.captures)
                assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
            }

        @Test
        fun `marker changes in an earlier layer during a later copy withhold the scene`() =
            withDialog { h, fx, fake, status ->
                val base = h.activity.window.decorView
                base.tag = "ph-no-mask"
                RecordingShadowPixelCopy.onRequest = {
                    it.eraseColor(Color.RED)
                    if (RecordingShadowPixelCopy.requests.last().window === h.dialog.window) {
                        base.tag = "ph-no-capture"
                    }
                }
                assertFalse(capture(h, fx, status))
                assertEquals(0, fake.captures)
                assertNull(ReflectionHelpers.getField<Any?>(fx.sut, "lastScene"))

                val copies = RecordingShadowPixelCopy.requests.size
                assertTrue(capture(h, fx, status))
                assertEquals(1, fake.captures)
                assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
                val image = bitmap(images(fake).first())
                try {
                    val pixel = image.getPixel(image.width / 2, image.height / 2)
                    assertTrue(Color.red(pixel) < 10 && Color.green(pixel) < 10 && Color.blue(pixel) < 10)
                } finally {
                    image.recycle()
                }
            }

        @Test
        fun `tag masking changes invalidate cached scene layers`() = assertMaskingSettingInvalidatesCache(maskImages = false, marker = true)

        @Test
        fun `content description masking changes invalidate cached scene layers`() =
            assertMaskingSettingInvalidatesCache(maskImages = true, marker = true)

        private fun assertMaskingSettingInvalidatesCache(
            maskImages: Boolean,
            marker: Boolean = false,
            remote: Boolean = false,
        ) = withDialog { h, fx, fake, status ->
            val source = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }

            fun sensitiveView(): View =
                if (maskImages) {
                    ImageView(h.activity).apply { setImageBitmap(source) }
                } else {
                    TextView(h.activity).apply { text = "sensitive content" }
                }
            val activityView = sensitiveView()
            val activityContent = FrameLayout(h.activity).apply { addView(activityView) }
            h.activity.setContentView(activityContent)
            val dialogView = sensitiveView()
            if (marker) {
                if (maskImages) {
                    activityView.contentDescription = "ph-no-mask"
                    dialogView.contentDescription = "ph-no-mask"
                } else {
                    activityView.tag = "ph-no-mask"
                    dialogView.tag = "ph-no-mask"
                }
            }
            h.content.removeAllViews()
            h.content.addView(dialogView)
            shadowOf(Looper.getMainLooper()).idle()
            for (root in listOf(h.activity.window.decorView, h.root)) {
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                )
                root.layout(0, 0, 600, 1000)
            }
            activityContent.layout(0, 0, 600, 1000)
            h.content.layout(0, 0, 600, 1000)
            activityView.layout(40, 50, 240, 100)
            dialogView.layout(40, 50, 240, 100)
            fx.config.sessionReplayConfig.maskAllTextInputs = false
            fx.config.sessionReplayConfig.maskAllImages = false
            RecordingShadowPixelCopy.onRequest = { it.eraseColor(Color.RED) }

            fun assertPixels(masked: Boolean) {
                val scene = images(fake)
                for ((view, root, frame) in listOf(
                    Triple(activityView, h.activity.window.decorView, scene.first()),
                    Triple(dialogView, h.root, scene.last()),
                )) {
                    val rect =
                        Rect().also {
                            assertTrue(view.getGlobalVisibleRect(it), "Mask target must be visible (activity=${view === activityView})")
                        }
                    val origin = IntArray(2).also { root.getLocationOnScreen(it) }
                    val image = bitmap(frame)
                    try {
                        val pixel = image.getPixel((rect.centerX() - origin[0]) / 2, (rect.centerY() - origin[1]) / 2)
                        if (masked) {
                            assertTrue(Color.red(pixel) < 10 && Color.green(pixel) < 10 && Color.blue(pixel) < 10)
                        } else {
                            assertTrue(Color.red(pixel) > 200)
                        }
                    } finally {
                        image.recycle()
                    }
                }
            }
            try {
                assertTrue(capture(h, fx, status))
                assertPixels(masked = false)
                val copies = RecordingShadowPixelCopy.requests.size
                assertTrue(capture(h, fx, status))
                assertEquals(copies, RecordingShadowPixelCopy.requests.size)

                if (marker) {
                    if (maskImages) {
                        activityView.contentDescription = "ph-no-capture"
                        dialogView.contentDescription = "ph-no-capture"
                    } else {
                        activityView.tag = "ph-no-capture"
                        dialogView.tag = "ph-no-capture"
                    }
                } else if (remote && maskImages) {
                    whenever(fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
                } else if (remote) {
                    whenever(fx.remoteConfig.isSessionRecordingMaskAllTextEnabled()).thenReturn(true)
                } else if (maskImages) {
                    fx.config.sessionReplayConfig.maskAllImages = true
                } else {
                    fx.config.sessionReplayConfig.maskAllTextInputs = true
                }
                // No draw/layout notification: a later scene must not reuse unmasked pixels.
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 2, RecordingShadowPixelCopy.requests.size)
                assertPixels(masked = true)
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 2, RecordingShadowPixelCopy.requests.size)
            } finally {
                source.recycle()
            }
        }

        @Test
        fun `scene reads configured color mode once before capturing its layers`() =
            withDialog { h, fx, _, status ->
                RecordingShadowPixelCopy.onRequest = {
                    it.eraseColor(Color.RED)
                    fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.ARGB_8888
                }
                assertTrue(capture(h, fx, status))
                assertEquals(
                    listOf(Bitmap.Config.RGB_565, Bitmap.Config.ARGB_8888),
                    RecordingShadowPixelCopy.requests.map { it.config },
                )
                val copies = RecordingShadowPixelCopy.requests.size
                assertTrue(capture(h, fx, status))
                assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
                assertEquals(Bitmap.Config.ARGB_8888, RecordingShadowPixelCopy.requests.last().config)
            }

        @Test
        fun `window opacity changing during capture discards the stale scene`() =
            withDialog { h, fx, fake, status ->
                val window = h.dialog.window!!
                RecordingShadowPixelCopy.onRequest = {
                    it.eraseColor(Color.RED)
                    window.attributes = window.attributes.apply { alpha = 0.5f }
                }
                assertFalse(capture(h, fx, status))
                assertEquals(0, fake.captures)
                assertTrue(capture(h, fx, status))
                assertEquals(Bitmap.Config.ARGB_8888, RecordingShadowPixelCopy.requests.last().config)
            }
    }

    @Implements(PixelCopy::class)
    class CountingShadowPixelCopy {
        companion object {
            var requestCount = 0

            @JvmStatic
            @Implementation
            fun request(
                window: Window,
                bitmap: Bitmap,
                listener: PixelCopy.OnPixelCopyFinishedListener,
                handler: Handler,
            ) {
                requestCount++
                listener.onPixelCopyFinished(PixelCopy.SUCCESS)
            }
        }
    }

    @Implements(PixelCopy::class)
    class RecordingShadowPixelCopy {
        data class Request(
            val window: Window,
            val bitmap: Bitmap,
            val listener: PixelCopy.OnPixelCopyFinishedListener,
        ) {
            val width = bitmap.width
            val height = bitmap.height
            val config = bitmap.config
        }

        companion object {
            val requests = mutableListOf<Request>()
            var defer = false
            var result = PixelCopy.SUCCESS
            var onRequest: ((Bitmap) -> Unit)? = null

            @JvmStatic
            @Implementation
            fun request(
                window: Window,
                bitmap: Bitmap,
                listener: PixelCopy.OnPixelCopyFinishedListener,
                handler: Handler,
            ) {
                requests.add(Request(window, bitmap, listener))
                onRequest?.invoke(bitmap)
                if (!defer) {
                    listener.onPixelCopyFinished(result)
                }
            }

            fun complete(index: Int) {
                requests[index].listener.onPixelCopyFinished(result)
            }

            fun reset() {
                requests.clear()
                defer = false
                result = PixelCopy.SUCCESS
                onRequest = null
            }
        }
    }

    @Implements(PixelCopy::class)
    class ThrowingShadowPixelCopy {
        companion object {
            @JvmStatic
            @Implementation
            fun request(
                window: Window,
                bitmap: Bitmap,
                listener: PixelCopy.OnPixelCopyFinishedListener,
                handler: Handler,
            ) {
                throw IllegalStateException("Stop after the pre-walk")
            }
        }
    }

    @Implements(PixelCopy::class)
    class DrawSequenceShadowPixelCopy {
        companion object {
            var onRequest: (() -> Unit)? = null

            @JvmStatic
            @Implementation
            fun request(
                window: Window,
                bitmap: Bitmap,
                listener: PixelCopy.OnPixelCopyFinishedListener,
                handler: Handler,
            ) {
                onRequest?.invoke()
                handler.post { listener.onPixelCopyFinished(PixelCopy.SUCCESS) }
            }
        }
    }

    private class ScreenshotCaptureHarness(
        val fx: RealQueueFixture,
        val fake: PostHogFake,
        val hookLayout: WalkHookLayout,
        val status: ViewTreeSnapshotStatus,
        val child: TextView,
        val window: Window,
    )

    // A capturable window with a masked child, so the walks produce a rect to compare.
    private fun screenshotCaptureHarness(
        enableMaskAlignmentVerification: Boolean = true,
        minimumDurationMs: Long? = null,
        onCapture: ((Map<String, Any>?) -> Unit)? = null,
    ): ScreenshotCaptureHarness {
        val (fx, fake) =
            screenshotFixture(
                enableMaskAlignmentVerification,
                minimumDurationMs = minimumDurationMs,
                onCapture = onCapture,
            )
        val activity = createActivity()
        shadowOf(Looper.getMainLooper()).idle()
        val child = TextView(activity).apply { tag = "ph-no-capture" }
        val hookLayout = WalkHookLayout(activity)
        hookLayout.addView(child)
        activity.setContentView(hookLayout)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        hookLayout.layout(0, 0, 100, 100)
        child.layout(0, 0, 100, 20)
        val status = ViewTreeSnapshotStatus(mock<NextDrawListener>())
        fx.sut.decorViews[hookLayout] = status
        return ScreenshotCaptureHarness(fx, fake, hookLayout, status, child, activity.window)
    }

    // Arms local image masking off, so a server flag that turns it on is stricter.
    private fun armImageMaskingOff(h: ScreenshotCaptureHarness) {
        h.fx.config.sessionReplayConfig.maskAllImages = false
        h.fx.sut.onRemoteConfig()
        awaitReplayExecutors()
    }

    private fun turnOnServerImageMasking(h: ScreenshotCaptureHarness) {
        whenever(h.fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
        h.fx.sut.onRemoteConfig()
    }

    private fun snapshotEvent(properties: Map<String, Any>?): PostHogEvent =
        PostHogEvent(event = "\$snapshot", distinctId = "test-user", properties = properties?.toMutableMap(), uuid = UUID.randomUUID())

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `a frame collected before a masking drop and enqueued after it is discarded`() {
        for (minimumDurationMs in listOf(60_000L, null)) {
            var dropDuringCapture = false
            lateinit var h: ScreenshotCaptureHarness
            h =
                screenshotCaptureHarness(minimumDurationMs = minimumDurationMs) { properties ->
                    // Same thread as PostHog.capture handing the frame to the replay queue.
                    if (dropDuringCapture) {
                        dropDuringCapture = false
                        turnOnServerImageMasking(h)
                    }
                    h.fx.replayQueue.add(snapshotEvent(properties))
                }
            RecordingShadowPixelCopy.reset()
            try {
                armImageMaskingOff(h)
                dropDuringCapture = true

                assertTrue(h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                awaitReplayExecutors()

                assertEquals(0, h.fx.replayQueue.bufferDepth, "buffered, minimumDurationMs=$minimumDurationMs")
                assertEquals(0, h.fx.replayQueue.depth, "direct, minimumDurationMs=$minimumDurationMs")

                assertTrue(h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
                awaitReplayExecutors()

                val kept = if (minimumDurationMs != null) h.fx.replayQueue.bufferDepth else h.fx.replayQueue.depth
                assertEquals(1, kept, "frame stamped after the drop, minimumDurationMs=$minimumDurationMs")
            } finally {
                h.fx.sut.uninstall()
                RecordingShadowPixelCopy.reset()
            }
        }
    }

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `the first capture after a masking drop emits meta and full snapshot`() {
        val h = screenshotCaptureHarness()
        RecordingShadowPixelCopy.reset()
        try {
            armImageMaskingOff(h)
            assertTrue(h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            assertTrue(h.status.sentFullSnapshot)

            turnOnServerImageMasking(h)
            awaitReplayExecutors()

            assertTrue(h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            val events = h.fake.properties!!["\$snapshot_data"] as List<*>
            assertTrue(events[0] is RRMetaEvent)
            assertTrue(events[1] is RRFullSnapshotEvent)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [RecordingShadowPixelCopy::class])
    fun `masking turning on during a bridge screenshot discards the frame`() {
        val h = screenshotCaptureHarness()
        RecordingShadowPixelCopy.reset()
        try {
            armImageMaskingOff(h)
            RecordingShadowPixelCopy.onRequest = {
                whenever(h.fx.remoteConfig.isSessionRecordingMaskAllImagesEnabled()).thenReturn(true)
            }

            assertFalse(h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window)))
            assertEquals(0, h.fake.captures)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    private fun captureDialog(h: ScreenshotCaptureHarness): RRWireframe? =
        ReflectionHelpers.callInstanceMethod(
            h.fx.sut,
            "toScreenshotWireframe",
            ReflectionHelpers.ClassParameter.from(View::class.java, h.hookLayout),
            ReflectionHelpers.ClassParameter.from(Window::class.java, h.window),
            ReflectionHelpers.ClassParameter.from(WindowDrawState::class.java, h.status.drawState),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
            ReflectionHelpers.ClassParameter.from(Bitmap.Config::class.java, Bitmap.Config.ARGB_8888),
            ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, 1f),
        )

    @Test
    @Config(sdk = [26, 27], shadows = [RecordingShadowPixelCopy::class])
    fun `legacy dialog with masked content becomes an opaque rectangle without copying pixels`() {
        val h = screenshotCaptureHarness(enableMaskAlignmentVerification = false)
        RecordingShadowPixelCopy.reset()
        try {
            val image = assertNotNull(captureDialog(h))
            assertEquals("screenshot", image.type)
            assertSolidBlack(image)
            assertTrue(image.width!! > 0)
            assertTrue(image.height!! > 0)
            assertTrue(RecordingShadowPixelCopy.requests.isEmpty())
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26, 27], shadows = [RecordingShadowPixelCopy::class])
    fun `legacy dialog resumes pixel capture after its masked content is removed`() {
        val h = screenshotCaptureHarness()
        RecordingShadowPixelCopy.reset()
        try {
            assertSolidBlack(assertNotNull(captureDialog(h)))
            h.child.tag = "ph-no-mask"
            assertEquals("screenshot", captureDialog(h)?.type)
            assertEquals(1, RecordingShadowPixelCopy.requests.size)
            h.child.tag = "ph-no-capture"
            assertSolidBlack(assertNotNull(captureDialog(h)))
            assertEquals(1, RecordingShadowPixelCopy.requests.size)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26, 27], shadows = [RecordingShadowPixelCopy::class])
    fun `legacy dialog with uncertain mask geometry becomes an opaque rectangle`() {
        val h = screenshotCaptureHarness()
        RecordingShadowPixelCopy.reset()
        try {
            val animation = mock<Animation>()
            whenever(animation.hasStarted()).thenReturn(true)
            whenever(animation.hasEnded()).thenReturn(false)
            h.child.animation = animation
            assertSolidBlack(assertNotNull(captureDialog(h)))
            assertTrue(RecordingShadowPixelCopy.requests.isEmpty())
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26, 27], shadows = [RecordingShadowPixelCopy::class])
    fun `legacy dialog masks the whole window if sensitive content appears during pixel copy`() {
        val h = screenshotCaptureHarness(enableMaskAlignmentVerification = false)
        RecordingShadowPixelCopy.reset()
        try {
            h.child.tag = "ph-no-mask"
            RecordingShadowPixelCopy.onRequest = { h.child.tag = "ph-no-capture" }
            val image = assertNotNull(captureDialog(h))
            assertEquals("screenshot", image.type)
            assertSolidBlack(image)
            assertEquals(1, RecordingShadowPixelCopy.requests.size)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26, 27], shadows = [RecordingShadowPixelCopy::class])
    fun `legacy dialog scene replaces cached pixels with a mask and preserves the activity and dim layer`() {
        val h = screenshotCaptureHarness()
        val dialog = Dialog(h.hookLayout.context)
        val content =
            TextView(h.hookLayout.context).apply {
                text = "Synthetic private dialog text"
                tag = "ph-no-mask"
            }
        dialog.setContentView(content)
        dialog.show()
        val window = dialog.window!!
        val decor = window.decorView
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(decor)
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 400, 400)
        val status = ViewTreeSnapshotStatus(mock<NextDrawListener>())
        h.fx.sut.decorViews[decor] = status
        val layers =
            listOf(
                sceneLayer(h.hookLayout, h.window, h.status),
                sceneLayer(decor, window, status, x = 10, y = 20, dimAmount = 0.35f),
            )

        fun captureScene(): List<RRWireframe> {
            assertTrue(captureScene(h.fx.sut, layers))
            val events = h.fake.properties!!["\$snapshot_data"] as List<*>
            val snapshot = events.filterIsInstance<RRFullSnapshotEvent>().single()
            @Suppress("UNCHECKED_CAST")
            return (snapshot.data as Map<*, *>)["wireframes"] as List<RRWireframe>
        }
        RecordingShadowPixelCopy.reset()
        try {
            val before = captureScene()
            assertEquals(listOf("screenshot", "screenshot", "screenshot"), before.map { it.type })
            val copies = RecordingShadowPixelCopy.requests.size
            content.tag = "ph-no-capture"
            // No dirty notification: privacy must be checked before a cached image can be reused.
            ReflectionHelpers.getField<MutableSet<View>>(h.fx.sut, "sceneDirtyViews").clear()
            val masked = captureScene()
            assertEquals(before.take(2), masked.take(2))
            assertDim(masked[1], 0.35f)
            assertEquals("screenshot", masked.last().type)
            assertSolidBlack(masked.last())
            assertEquals(before.last().id, masked.last().id)
            assertEquals(before.last().x, masked.last().x)
            assertEquals(before.last().y, masked.last().y)
            assertEquals(before.last().width, masked.last().width)
            assertEquals(before.last().height, masked.last().height)
            assertEquals(copies, RecordingShadowPixelCopy.requests.size)
            content.tag = "ph-no-mask"
            val restored = captureScene()
            assertEquals("screenshot", restored.last().type)
            assertEquals(copies + 1, RecordingShadowPixelCopy.requests.size)
        } finally {
            dialog.dismiss()
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [28], shadows = [RecordingShadowPixelCopy::class])
    fun `scene keeps RGB565 Activity captures while dialogs preserve alpha`() {
        val h = screenshotCaptureHarness()
        h.fx.config.sessionReplayConfig.screenshotColorMode = PostHogScreenshotColorMode.RGB_565
        h.fx.config.sessionReplayConfig.screenshotScale = 0.5f
        val dialog = Dialog(h.hookLayout.context)
        dialog.setContentView(View(h.hookLayout.context).apply { tag = "ph-no-mask" })
        dialog.show()
        val window = dialog.window!!
        val decor = window.decorView
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(decor)
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 400, 400)
        val status = ViewTreeSnapshotStatus(mock<NextDrawListener>())
        h.fx.sut.decorViews[decor] = status
        val activityLayer = sceneLayer(h.hookLayout, h.window, h.status)
        val dialogLayer = sceneLayer(decor, window, status, x = 10, y = 20, dimAmount = 0.35f)

        fun capture(layers: List<Any>) {
            assertTrue(captureScene(h.fx.sut, layers))
        }

        RecordingShadowPixelCopy.reset()
        try {
            capture(listOf(activityLayer))
            assertEquals(Bitmap.Config.RGB_565, RecordingShadowPixelCopy.requests.single().config)
            assertEquals(50, RecordingShadowPixelCopy.requests.single().width)
            assertEquals(50, RecordingShadowPixelCopy.requests.single().height)
            capture(listOf(activityLayer, dialogLayer))
            assertEquals(Bitmap.Config.ARGB_8888, RecordingShadowPixelCopy.requests.last().config)
            assertEquals(200, RecordingShadowPixelCopy.requests.last().width)
            assertEquals(200, RecordingShadowPixelCopy.requests.last().height)
            ReflectionHelpers.getField<MutableSet<View>>(h.fx.sut, "sceneDirtyViews").add(h.hookLayout)
            capture(listOf(activityLayer, dialogLayer))
            assertEquals(Bitmap.Config.RGB_565, RecordingShadowPixelCopy.requests.last().config)
            dialog.dismiss()
            ReflectionHelpers.getField<MutableSet<View>>(h.fx.sut, "sceneDirtyViews").add(h.hookLayout)
            capture(listOf(activityLayer))
            assertEquals(Bitmap.Config.RGB_565, RecordingShadowPixelCopy.requests.last().config)
            assertEquals(4, RecordingShadowPixelCopy.requests.size)
        } finally {
            dialog.dismiss()
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [28], shadows = [RecordingShadowPixelCopy::class])
    fun `modern dialog retains element level screenshot masking`() {
        val h = screenshotCaptureHarness()
        RecordingShadowPixelCopy.reset()
        try {
            assertEquals("screenshot", captureDialog(h)?.type)
            assertEquals(1, RecordingShadowPixelCopy.requests.size)
        } finally {
            h.fx.sut.uninstall()
            RecordingShadowPixelCopy.reset()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ThrowingShadowPixelCopy::class])
    fun `poisoned mask walk stops before visiting later sibling subtree`() {
        val h = screenshotCaptureHarness()
        try {
            val laterSibling = WalkHookLayout(h.hookLayout.context).apply { addView(View(context)) }
            h.hookLayout.addView(laterSibling)
            laterSibling.layout(0, 20, 100, 40)
            laterSibling.getChildAt(0)?.layout(0, 20, 100, 40)
            val animation = mock<Animation>()
            whenever(animation.hasStarted()).thenReturn(true)
            whenever(animation.hasEnded()).thenReturn(false)
            h.child.animation = animation
            h.hookLayout.visitedChildIndexes.clear()
            laterSibling.visitedChildIndexes.clear()

            h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(emptyList(), laterSibling.visitedChildIndexes)
            assertEquals(listOf(0), h.hookLayout.visitedChildIndexes)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `a redraw during the pre-copy mask walk re-arms and keeps the frame`() {
        // The overlapped pre-walk may already reflect the draw's tree while PixelCopy can
        // still freeze the frame before it, so its rects are thrown away; a fresh pre-walk
        // arms a clean baseline and the pixel-only redraw is kept.
        val h = screenshotCaptureHarness()
        try {
            var copyRequests = 0
            DrawSequenceShadowPixelCopy.onRequest = { copyRequests++ }
            var walkTouches = 0
            h.hookLayout.onWalkTouch = {
                walkTouches++
                if (walkTouches == 1) {
                    h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)
                }
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            // Torn pre-walk, fresh pre-walk, then the post-copy walk.
            assertEquals(3, walkTouches)
            assertEquals(1, copyRequests)
            assertEquals(1, h.fake.captures)
        } finally {
            DrawSequenceShadowPixelCopy.onRequest = null
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `screenshot capture keeps the frame when redraws leave mask geometry untouched`() {
        val h = screenshotCaptureHarness()
        try {
            var copyRequests = 0
            DrawSequenceShadowPixelCopy.onRequest = {
                h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)
                copyRequests++
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(1, copyRequests)
            assertEquals(1, h.fake.captures)
            assertEquals("\$snapshot", h.fake.event)
        } finally {
            DrawSequenceShadowPixelCopy.onRequest = null
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `stable redraw is discarded by default when mask alignment verification is disabled`() {
        val h = screenshotCaptureHarness(enableMaskAlignmentVerification = false)
        try {
            DrawSequenceShadowPixelCopy.onRequest = {
                h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(0, h.fake.captures)
        } finally {
            DrawSequenceShadowPixelCopy.onRequest = null
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `legacy animation redraw heuristic remains active when verification is disabled`() {
        val h = screenshotCaptureHarness(enableMaskAlignmentVerification = false)
        try {
            DrawSequenceShadowPixelCopy.onRequest = {
                h.hookLayout.setHasTransientState(true)
                h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(1, h.fake.captures)
        } finally {
            h.hookLayout.setHasTransientState(false)
            DrawSequenceShadowPixelCopy.onRequest = null
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `legacy capture discards a frame with a masked view in transient state`() {
        val h = screenshotCaptureHarness(enableMaskAlignmentVerification = false)
        val container = FrameLayout(h.hookLayout.context)
        h.hookLayout.removeView(h.child)
        container.addView(h.child)
        h.hookLayout.addView(container)
        container.layout(0, 0, 100, 20)
        h.child.layout(0, 0, 100, 20)
        h.child.tag = null
        h.child.text = "secret"
        try {
            DrawSequenceShadowPixelCopy.onRequest = { h.child.setHasTransientState(true) }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(0, h.fake.captures)
        } finally {
            DrawSequenceShadowPixelCopy.onRequest = null
            h.child.setHasTransientState(false)
            h.fx.sut.uninstall()
        }
    }

    @Test
    fun `the discard check treats everything the mask walk masks as maskable`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val root = FrameLayout(activity)
            activity.setContentView(root)
            val views =
                listOf(
                    View(activity),
                    View(activity).apply { tag = "ph-no-capture" },
                    TextView(activity),
                    TextView(activity).apply { text = "secret" },
                    TextView(activity).apply {
                        text = "secret"
                        tag = "ph-no-mask"
                    },
                    ImageView(activity).apply { setImageBitmap(Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)) },
                    FrameLayout(activity).apply { addView(TextView(activity).apply { text = "secret" }) },
                    FrameLayout(activity).apply { addView(View(activity)) },
                    FrameLayout(activity).apply {
                        addView(
                            TextView(activity).apply {
                                text = "secret"
                                visibility = View.INVISIBLE
                            },
                        )
                    },
                    FakeAndroidComposeView(activity),
                )
            views.forEach { root.addView(it) }
            shadowOf(Looper.getMainLooper()).idle()
            makeWindowVisible(activity.window.decorView)
            root.layout(0, 0, 100, 100)
            views.forEach { view ->
                view.layout(0, 0, 100, 20)
                (view as? ViewGroup)?.getChildAt(0)?.layout(0, 0, 100, 20)
            }

            val maskedByWalk =
                views.map { view ->
                    PostHogReplayIntegration.MaskWalk(failClosed = false).also { fx.sut.findMaskableWidgets(view, it) }.rects.isNotEmpty()
                }
            val maskableForDiscard = views.map { with(fx.sut) { it.hasMaskableContent(PostHogReplayIntegration.MaskWalk()) } }

            assertEquals(listOf(false, true, false, true, false, true, true, false, false, false), maskedByWalk)
            // Compose content can't be judged without geometry, so the discard check counts it as maskable.
            assertEquals(listOf(false, true, false, true, false, true, true, false, false, true), maskableForDiscard)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `legacy mask walk is not poisoned by an animating view with nothing to mask`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val root = FrameLayout(activity)
            val animated = View(activity)
            root.addView(animated)
            activity.setContentView(root)
            shadowOf(Looper.getMainLooper()).idle()
            makeWindowVisible(activity.window.decorView)
            root.layout(0, 0, 100, 100)
            animated.layout(0, 0, 100, 20)
            animated.animation = runningAnimation()

            val walk = PostHogReplayIntegration.MaskWalk(failClosed = false)
            fx.sut.findMaskableWidgets(root, walk)

            assertFalse(walk.poisoned)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `draws outside a legacy capture skip the surface scan`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            val root = CountingChildFrameLayout(activity).apply { addView(View(activity)) }
            val drawState = WindowDrawState()
            drawState.recordDraw()
            fx.sut.onDrawCallback(root, drawState)
            val walkCountAfterFirstDraw = root.childWalkCount

            drawState.recordDraw()
            fx.sut.onDrawCallback(root, drawState)

            assertEquals(walkCountAfterFirstDraw, root.childWalkCount)
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `a surface redraw during a legacy capture is animation only`() {
        val (fx, _) = screenshotFixture(enableMaskAlignmentVerification = false)
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            val surface = SurfaceView(activity)
            val root = FrameLayout(activity).apply { addView(surface) }
            surface.layout(0, 0, 100, 100)
            val drawState = WindowDrawState()
            drawState.beginLegacyCapture()
            drawState.recordDraw()

            fx.sut.onDrawCallback(root, drawState)

            assertTrue(drawState.isOnlyAnimationRedraw)
        } finally {
            fx.sut.uninstall()
        }
    }

    // An animating view can't be placed, so the walk would otherwise ship its overflow unmasked.
    @Test
    fun `legacy mask walk is poisoned by an animating no-capture descendant only`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity).apply { clipChildren = false }
        val wrapper =
            FrameLayout(activity).apply {
                tag = "ph-no-capture"
                clipChildren = false
                clipToPadding = false
            }
        val plain = View(activity)
        wrapper.addView(plain)
        root.addView(wrapper)
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        makeWindowVisible(activity.window.decorView)
        root.layout(0, 0, 100, 400)
        wrapper.layout(0, 0, 100, 20)
        plain.layout(0, 60, 100, 80)
        plain.animation = runningAnimation()
        val sut = PostHogReplayIntegration(activity, PostHogAndroidConfig(PROJECT_TOKEN), MainHandler())

        fun legacyWalk() = PostHogReplayIntegration.MaskWalk(failClosed = false).also { sut.findMaskableWidgets(root, it) }

        assertTrue(legacyWalk().poisoned)

        // ph-no-mask has precedence, so the walk would not have masked it anyway.
        plain.tag = "ph-no-mask"
        assertFalse(legacyWalk().poisoned)
    }

    private fun runningAnimation(): Animation =
        mock<Animation>().also {
            whenever(it.hasStarted()).thenReturn(true)
            whenever(it.hasEnded()).thenReturn(false)
        }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `legacy capture stays pinned when verification is enabled mid-capture`() {
        val h = screenshotCaptureHarness(enableMaskAlignmentVerification = false)
        try {
            DrawSequenceShadowPixelCopy.onRequest = {
                h.fx.config.sessionReplayConfig.verifyScreenshotMaskAlignment = true
                h.hookLayout.setHasTransientState(true)
                h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(1, h.fake.captures)
        } finally {
            h.hookLayout.setHasTransientState(false)
            DrawSequenceShadowPixelCopy.onRequest = null
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `verified capture stays pinned when verification is disabled mid-capture`() {
        val h = screenshotCaptureHarness(enableMaskAlignmentVerification = true)
        try {
            DrawSequenceShadowPixelCopy.onRequest = {
                h.fx.config.sessionReplayConfig.verifyScreenshotMaskAlignment = false
                h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(1, h.fake.captures)
        } finally {
            DrawSequenceShadowPixelCopy.onRequest = null
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `a draw whose sample loses the race to setBaseline still forces a fresh pre-walk`() {
        // recordDraw fires mid-pre-walk but the sample never lands before the baseline is
        // fixed (the beginDrawSample lock race). The draw counter must still catch it, so
        // the overlapped walk is re-armed instead of trusted as the baseline.
        val h = screenshotCaptureHarness()
        try {
            var copyRequests = 0
            DrawSequenceShadowPixelCopy.onRequest = { copyRequests++ }
            var walkTouches = 0
            h.hookLayout.onWalkTouch = {
                walkTouches++
                if (walkTouches == 1) {
                    h.fx.sut.onDrawCallback(h.status.drawState)
                }
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(3, walkTouches)
            assertEquals(1, copyRequests)
            assertEquals(1, h.fake.captures)
        } finally {
            DrawSequenceShadowPixelCopy.onRequest = null
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [CountingShadowPixelCopy::class])
    fun `a geometry-changing redraw during the pre-walk discards without re-arming`() {
        // The layout flag holds for the whole capture window, so a fresh pre-walk could
        // never arm: discard immediately, before paying for the bitmap and PixelCopy.
        val h = screenshotCaptureHarness()
        try {
            var walkTouches = 0
            h.hookLayout.onWalkTouch = {
                walkTouches++
                if (walkTouches == 1) {
                    h.fx.sut.onDrawCallback(h.status.drawState)
                    h.child.layout(0, 50, 100, 70)
                    h.status.drawState.recordLayout()
                }
            }
            CountingShadowPixelCopy.requestCount = 0

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(1, walkTouches)
            assertEquals(0, h.fake.captures)
            assertEquals(0, CountingShadowPixelCopy.requestCount)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [CountingShadowPixelCopy::class])
    fun `re-arming after pre-walk redraws stops at the attempt cap`() {
        // A screen that redraws during every pre-walk attempt must discard after the cap,
        // not loop or ship an unverified frame.
        val h = screenshotCaptureHarness()
        try {
            var walkTouches = 0
            h.hookLayout.onWalkTouch = {
                walkTouches++
                h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)
            }
            CountingShadowPixelCopy.requestCount = 0

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(3, walkTouches)
            assertEquals(0, h.fake.captures)
            assertEquals(0, CountingShadowPixelCopy.requestCount)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ShadowPixelCopy::class])
    fun `screenshot capture discards the frame when a masked widget moved mid-capture`() {
        val h = screenshotCaptureHarness()
        try {
            var touches = 0
            h.hookLayout.onWalkTouch = {
                touches++
                // The second touch is the post-copy walk: redraw and move the masked child
                // mid-capture. (A draw during the pre-walk would re-arm the baseline instead.)
                if (touches == 2) {
                    h.fx.sut.onDrawCallback(h.status.drawState)
                    h.child.layout(0, 50, 100, 70)
                }
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(2, touches)
            assertEquals(0, h.fake.captures)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ShadowPixelCopy::class])
    fun `screenshot capture discards the frame when a layout pass ran mid-capture`() {
        val h = screenshotCaptureHarness()
        try {
            var touches = 0
            h.hookLayout.onWalkTouch = {
                touches++
                // The second touch is the post-copy walk: a layout pass lands mid-capture.
                // (During the pre-walk, a layout would fail fast and a draw would re-arm.)
                if (touches == 2) {
                    h.fx.sut.onDrawCallback(h.status.drawState)
                    h.status.drawState.didLayoutSinceReset = true
                }
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(2, touches)
            assertEquals(0, h.fake.captures)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ShadowPixelCopy::class])
    fun `session reset during screenshot capture preserves an unsafe layout verdict`() {
        val h = screenshotCaptureHarness()
        try {
            var touches = 0
            var statePreserved = false
            h.hookLayout.onWalkTouch = {
                touches++
                if (touches == 2) {
                    h.fx.sut.onDrawCallback(h.status.drawState)
                    h.status.drawState.recordLayout()
                    h.fx.sut.start(resumeCurrent = false)
                    statePreserved =
                        h.status.drawState.isOnDrawnCalled && h.status.drawState.didLayoutSinceReset
                }
            }

            val generated = h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(2, touches)
            assertTrue(statePreserved)
            assertFalse(generated)
            assertEquals(0, h.fake.captures)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [DrawSequenceShadowPixelCopy::class])
    fun `screenshot capture discards mask geometry that returns to its starting position`() {
        val h = screenshotCaptureHarness()
        try {
            var copyRequests = 0
            DrawSequenceShadowPixelCopy.onRequest = {
                assertFalse(h.status.drawState.didLayoutSinceReset)

                h.child.translationY = 50f
                h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)

                h.child.translationY = 0f
                h.fx.sut.onDrawCallback(h.hookLayout, h.status.drawState)
                copyRequests++
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(1, copyRequests)
            assertEquals(0f, h.child.translationY)
            assertEquals(0, h.fake.captures)
        } finally {
            DrawSequenceShadowPixelCopy.onRequest = null
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [CountingShadowPixelCopy::class])
    fun `poisoned pre-walk skips PixelCopy`() {
        val h = screenshotCaptureHarness()
        try {
            val animation = mock<Animation>()
            whenever(animation.hasStarted()).thenReturn(true)
            whenever(animation.hasEnded()).thenReturn(false)
            h.child.animation = animation
            CountingShadowPixelCopy.requestCount = 0

            h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(0, h.fake.captures)
            assertEquals(0, CountingShadowPixelCopy.requestCount)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [CountingShadowPixelCopy::class])
    fun `poisoned pre-walk skips post-walk`() {
        val h = screenshotCaptureHarness()
        try {
            val animation = mock<Animation>()
            whenever(animation.hasStarted()).thenReturn(true)
            whenever(animation.hasEnded()).thenReturn(false)
            h.child.animation = animation
            var walkTouches = 0
            h.hookLayout.onWalkTouch = { walkTouches++ }

            h.fx.sut.generateSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(0, h.fake.captures)
            assertEquals(1, walkTouches)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ShadowPixelCopy::class])
    fun `dirty capture fails closed when a masked view is mid legacy animation`() {
        // A legacy animation prunes the view from BOTH walks, so rect equality would pass;
        // poison must discard instead, or the animated masked view ships unmasked.
        val h = screenshotCaptureHarness()
        try {
            val animation = mock<Animation>()
            whenever(animation.hasStarted()).thenReturn(true)
            whenever(animation.hasEnded()).thenReturn(false)
            h.child.animation = animation
            h.hookLayout.onWalkTouch = { h.fx.sut.onDrawCallback(h.status.drawState) }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(0, h.fake.captures)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    @Config(sdk = [26], shadows = [ShadowPixelCopy::class])
    fun `a redraw and layout in another window does not discard this window's capture`() {
        // Draw state is per window: a dialog spinner must not poison the activity's capture.
        val h = screenshotCaptureHarness()
        try {
            val otherWindowState = WindowDrawState()
            h.fx.sut.decorViews[FrameLayout(h.hookLayout.context)] =
                ViewTreeSnapshotStatus(mock<NextDrawListener>(), drawState = otherWindowState)
            h.hookLayout.onWalkTouch = {
                h.fx.sut.onDrawCallback(otherWindowState)
                otherWindowState.didLayoutSinceReset = true
            }

            h.fx.sut.captureSnapshot(WeakReference(h.hookLayout), WeakReference(h.window))

            assertEquals(1, h.fake.captures)
        } finally {
            h.fx.sut.uninstall()
        }
    }

    @Test
    fun `a block that throws on the posted main-thread path does not crash and returns null`() {
        // Production hops onto main from the capture executor thread, not from main itself, so
        // this exercises the post-and-wait branch of runOnMainThreadBlocking, not the inline one.
        val sut = getSut()
        val throwingBlock: () -> String = { throw IllegalStateException("boom") }
        val executor = Executors.newSingleThreadExecutor()

        try {
            val future =
                executor.submit(
                    Callable {
                        ReflectionHelpers.callInstanceMethod<String?>(
                            sut,
                            "runOnMainThreadBlocking",
                            ReflectionHelpers.ClassParameter.from(Function0::class.java, throwingBlock),
                        )
                    },
                )
            // Pump the shadow main looper until the posted block (and its throw) has run.
            var idled = 0
            while (!future.isDone && idled < 50) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20)
                idled++
            }
            assertEquals(
                null,
                future.get(3000, TimeUnit.MILLISECONDS),
                "A throwing block must degrade to null, not propagate onto the main Looper",
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `a timed-out arming does not leave an orphaned active capture`() {
        // On timeout the posted arming Runnable still finishes later; it must cancel its own
        // token rather than leave WindowDrawState reporting an active capture nobody will read.
        val activity = createActivity()
        shadowOf(Looper.getMainLooper()).idle()
        val view = View(activity)
        val drawState = WindowDrawState()
        val sut = getSut()
        val executor = Executors.newSingleThreadExecutor()

        try {
            val future =
                executor.submit(
                    Callable {
                        ReflectionHelpers.callInstanceMethod<Any?>(
                            sut,
                            "armMaskCapture",
                            ReflectionHelpers.ClassParameter.from(View::class.java, view),
                            ReflectionHelpers.ClassParameter.from(WindowDrawState::class.java, drawState),
                        )
                    },
                )

            // Do not idle() the main looper for over the 1000ms wait, so the waiter times out
            // with the posted arming Runnable still sitting unexecuted in the shadow looper queue.
            assertTrue(future.get(2000, TimeUnit.MILLISECONDS) == null, "Timed-out arming must return null")

            // Now let the late Runnable finish arming and self-cancel.
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(
                null,
                drawState.beginDrawSample(),
                "A timed-out arm must not leave an orphaned active capture behind",
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `discard warning fires exactly once per run of discards, even racing across threads`() {
        // consecutiveScreenshotDiscards is incremented from the capture executor thread and the
        // PixelCopy handler thread; the warning must still fire exactly once per run.
        val drawState = WindowDrawState()
        val threads = 4
        val incrementsPerThread = 50
        val warnings = AtomicInteger(0)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)

        repeat(threads) {
            Thread {
                ready.countDown()
                start.await()
                repeat(incrementsPerThread) {
                    if (drawState.recordScreenshotDiscard()) {
                        warnings.incrementAndGet()
                    }
                }
                done.countDown()
            }.start()
        }

        assertTrue(ready.await(2000, TimeUnit.MILLISECONDS))
        start.countDown()
        assertTrue(done.await(5000, TimeUnit.MILLISECONDS))

        assertEquals(1, warnings.get(), "The warning must fire exactly once for this run of discards")

        drawState.resetScreenshotDiscards()
        assertFalse(drawState.recordScreenshotDiscard()) // 1
        assertFalse(drawState.recordScreenshotDiscard()) // 2
        assertTrue(drawState.recordScreenshotDiscard()) // 3 - threshold reached, warns once
        assertFalse(drawState.recordScreenshotDiscard(), "Past the threshold, further discards must not re-warn")
    }

    @Test
    fun `debugProperties reports screenshot capture mode`() {
        val sut = getSut(PostHogAndroidConfig(PROJECT_TOKEN))

        assertEquals("screenshot", sut.debugProperties()["\$sdk_debug_replay_capture_mode"])
        assertFalse(sut.debugProperties().containsKey("\$sdk_debug_replay_throttle_delay_ms"))
    }

    @Test
    fun `debugProperties reports buffering with awaiting_remote_config hold reason`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = false)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            val props = fx.sut.debugProperties()
            assertEquals("buffering", props["\$recording_status"])
            assertEquals("awaiting_remote_config", props["\$sdk_debug_replay_flush_hold_reason"])
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `debugProperties reports buffering with below_minimum_duration hold reason`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = 60_000)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            val props = fx.sut.debugProperties()
            assertEquals("buffering", props["\$recording_status"])
            assertEquals("below_minimum_duration", props["\$sdk_debug_replay_flush_hold_reason"])
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `debugProperties reports active with no hold reason once buffering clears`() {
        val fx = createIntegrationWithRealQueue(flagActive = true, hasFetched = true, minimumDurationMs = null)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenReturn(UUID.randomUUID())
        fx.sut.install(postHog)
        fx.sut.start(resumeCurrent = true)
        try {
            val props = fx.sut.debugProperties()
            assertEquals("active", props["\$recording_status"])
            assertFalse(props.containsKey("\$sdk_debug_replay_flush_hold_reason"))
        } finally {
            fx.sut.uninstall()
        }
    }

    @Test
    fun `debugProperties reports pending trigger conditions until each trigger fires`() {
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { isSessionReplayFlagActive() } doReturn false
                on { sessionReplayLinkedFlagSnapshot() } doReturn
                    PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = true, activated = false)
                on { makeSamplingDecision(any()) } doReturn true
                on { getEventTriggers() } doReturn setOf("checkout_started")
                on { hasRemoteConfigFetched() } doReturn true
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                remoteConfigHolder = remoteConfig
            }
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            var props = sut.debugProperties()
            assertEquals("trigger_pending", props["\$sdk_debug_replay_linked_flag_trigger_status"])
            assertEquals("trigger_pending", props["\$sdk_debug_replay_event_trigger_status"])
            @Suppress("UNCHECKED_CAST")
            var pending = props["\$sdk_debug_replay_pending_trigger_conditions"] as List<String>
            assertEquals(setOf("linked_flag", "event_trigger"), pending.toSet())

            sut.onEvent("checkout_started", null)

            props = sut.debugProperties()
            assertEquals("trigger_activated", props["\$sdk_debug_replay_event_trigger_status"])
            @Suppress("UNCHECKED_CAST")
            pending = (props["\$sdk_debug_replay_pending_trigger_conditions"] as? List<String>) ?: emptyList()
            assertFalse(pending.contains("event_trigger"))
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `debugProperties reports both trigger statuses disabled after uninstall`() {
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { isSessionReplayFlagActive() } doReturn false
                on { sessionReplayLinkedFlagSnapshot() } doReturn
                    PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = true, activated = true)
                on { makeSamplingDecision(any()) } doReturn true
                on { getEventTriggers() } doReturn setOf("checkout_started")
                on { hasRemoteConfigFetched() } doReturn true
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                remoteConfigHolder = remoteConfig
            }
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        PostHogSessionManager.startSession()
        assertEquals("trigger_activated", sut.debugProperties()["\$sdk_debug_replay_linked_flag_trigger_status"])

        sut.uninstall()

        val props = sut.debugProperties()
        assertEquals("trigger_disabled", props["\$sdk_debug_replay_linked_flag_trigger_status"])
        assertEquals("trigger_disabled", props["\$sdk_debug_replay_event_trigger_status"])
        assertFalse(props.containsKey("\$sdk_debug_replay_pending_trigger_conditions"))
    }

    @Test
    fun `debugProperties appends pending trigger group conditions to the pending conditions`() {
        val config = configWithSampling(flagActive = true, samplingPasses = true)
        val remoteConfig = config.remoteConfigHolder!!
        whenever(remoteConfig.sessionReplayLinkedFlagSnapshot()).thenReturn(
            PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = true, activated = false),
        )
        whenever(remoteConfig.hasSessionRecordingTriggerGroups()).thenReturn(true)
        whenever(remoteConfig.sessionRecordingTriggerGroupsDebugProperties(any())).thenReturn(
            mapOf(
                "\$sdk_debug_replay_trigger_groups_count" to 1,
                "\$sdk_debug_replay_pending_trigger_conditions" to listOf("trigger group \"Purchases\": event condition not matched"),
            ),
        )
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            assertEquals(
                listOf("linked_flag", "trigger group \"Purchases\": event condition not matched"),
                sut.debugProperties()["\$sdk_debug_replay_pending_trigger_conditions"],
            )
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `debugProperties names pending trigger groups as a pending condition until one records or replay is uninstalled`() {
        val pending = AtomicBoolean(true)
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { hasSessionRecordingTriggerGroups() } doReturn true
                on { sessionReplayLinkedFlagSnapshot() } doReturn
                    PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = false, activated = false)
                on { hasRemoteConfigFetched() } doReturn true
            }
        // the remote config lists the pending group conditions only while no group records yet
        whenever(remoteConfig.sessionRecordingTriggerGroupsDebugProperties(any())).thenAnswer {
            mapOf(
                "\$sdk_debug_replay_remote_trigger_matching_config" to "v2_trigger_groups",
                "\$sdk_debug_replay_trigger_groups_count" to 1,
            ) +
                if (pending.get()) {
                    mapOf(
                        "\$sdk_debug_replay_pending_trigger_conditions" to
                            listOf("trigger group \"Purchases\": event condition not matched"),
                    )
                } else {
                    emptyMap()
                }
        }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                remoteConfigHolder = remoteConfig
            }
        val sut = getSut(config)
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }
        sut.install(postHog)
        PostHogSessionManager.startSession()

        var props = sut.debugProperties()
        assertEquals("v2_trigger_groups", props["\$sdk_debug_replay_remote_trigger_matching_config"])
        assertEquals("trigger_disabled", props["\$sdk_debug_replay_event_trigger_status"])
        assertEquals("trigger_disabled", props["\$sdk_debug_replay_linked_flag_trigger_status"])
        assertEquals(
            listOf("trigger group \"Purchases\": event condition not matched"),
            props["\$sdk_debug_replay_pending_trigger_conditions"],
        )

        // a group now records, or every group is ruled out
        pending.set(false)
        assertFalse(sut.debugProperties().containsKey("\$sdk_debug_replay_pending_trigger_conditions"))

        pending.set(true)
        sut.uninstall()
        props = sut.debugProperties()
        assertFalse(props.containsKey("\$sdk_debug_replay_pending_trigger_conditions"))
    }

    private fun assertDebugPropertiesDisabledAfter(teardown: (PostHogReplayIntegration) -> Unit) {
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        sut.install(createPostHogFake())
        sut.start(resumeCurrent = true)
        try {
            assertTrue(sut.isActive())

            teardown(sut)

            val props = sut.debugProperties()
            assertEquals("disabled", props["\$recording_status"])
            assertFalse(props.containsKey("\$sdk_debug_replay_flush_hold_reason"))
            assertEquals("screenshot", props["\$sdk_debug_replay_capture_mode"])
            assertEquals(0, props["\$sdk_debug_replay_internal_buffer_length"])
        } finally {
            sut.uninstall()
        }
    }

    @Test
    fun `debugProperties reports disabled with config keys still present after stop`() {
        assertDebugPropertiesDisabledAfter { it.stop() }
    }

    @Test
    fun `debugProperties reports disabled with config keys still present after uninstall`() {
        assertDebugPropertiesDisabledAfter { it.uninstall() }
    }

    @Test
    fun `debugProperties stays consistent under concurrent stop and uninstall`() {
        val sut = getSut(configWithSampling(flagActive = true, samplingPasses = true))
        val fake = createPostHogFake()
        sut.install(fake)
        sut.start(resumeCurrent = true)

        val samples = Collections.synchronizedList(mutableListOf<Map<String, Any>>())
        val stopSignal = CountDownLatch(1)
        val done = CountDownLatch(1)
        val reader =
            Thread {
                while (stopSignal.count > 0) {
                    samples.add(sut.debugProperties())
                }
                repeat(50) { samples.add(sut.debugProperties()) }
                done.countDown()
            }
        reader.start()

        Thread.sleep(20)
        sut.stop()
        sut.uninstall()
        stopSignal.countDown()

        assertTrue(done.await(5, TimeUnit.SECONDS))
        reader.join(2000)

        assertTrue(samples.isNotEmpty())
        // Status and hold reason come from one bufferingLock snapshot, so their pairing holds by
        // construction; the trigger fields are read under eventTriggersLock, featureFlagsLock and
        // the volatile postHog reference, so the pending list is the cross-lock invariant here.
        samples.forEach { props ->
            val status = props["\$recording_status"]
            assertTrue(status == "active" || status == "buffering" || status == "disabled", "status=$status")
            assertEquals(status == "buffering", props.containsKey("\$sdk_debug_replay_flush_hold_reason"), "hold reason vs $status")
            val pending =
                listOfNotNull(
                    "event_trigger".takeIf { props["\$sdk_debug_replay_event_trigger_status"] == "trigger_pending" },
                    "linked_flag".takeIf { props["\$sdk_debug_replay_linked_flag_trigger_status"] == "trigger_pending" },
                )
            assertEquals(pending.ifEmpty { null }, props["\$sdk_debug_replay_pending_trigger_conditions"], "pending conditions vs statuses")
            assertTrue(props.containsKey("\$sdk_debug_replay_capture_mode"))
        }
        assertEquals("disabled", sut.debugProperties()["\$recording_status"])
        assertFalse(sut.debugProperties().containsKey("\$sdk_debug_replay_flush_hold_reason"))
    }

    @Test
    fun `onSessionIdChanged from inactive to active activates replayNetworkState and tracks later stop`() {
        var samplingPasses = false
        val remoteConfig =
            mock<PostHogRemoteConfig> {
                on { isSessionReplayFlagActive() } doReturn true
                on { makeSamplingDecision(any()) }.thenAnswer { samplingPasses }
                on { getEventTriggers() } doReturn emptySet()
                on { hasRemoteConfigFetched() } doReturn true
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                remoteConfigHolder = remoteConfig
                sessionReplay = true
            }
        val sut = PostHogReplayIntegration(context, config, MainHandler())
        val postHog = mock<PostHogInterface>()
        whenever(postHog.getSessionId()).thenAnswer { PostHogSessionManager.peekSessionId() }

        sut.install(postHog)
        try {
            PostHogSessionManager.startSession()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive())
            assertEquals(0L, config.replayNetworkState.getReplayActivationGeneration())

            samplingPasses = true
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            sut.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(sut.isActive())
            assertEquals(1L, config.replayNetworkState.getReplayActivationGeneration())

            sut.uninstall()
            assertEquals(1L, config.replayNetworkState.getStopGeneration())
        } finally {
            sut.uninstall()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `endSession then startSession reactivates replayNetworkState mirror and tracks later stop`() {
        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                cachePreferences = prefs
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                sessionReplay = true
            }
        val sut = PostHogReplayIntegration(context, config, MainHandler())
        config.addIntegration(sut)
        val core = PostHog.with(config) as PostHog
        val delivered = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            core.setReplayNetworkMirrorStateListener { delivered.add(it) }
            assertTrue(sut.isActive())
            assertEquals(1L, config.replayNetworkState.getReplayActivationGeneration())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            assertTrue(delivered.last().replayActive)
            delivered.clear()

            core.endSession()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(sut.isActive())
            assertEquals(1L, config.replayNetworkState.getStopGeneration())
            assertEquals(false, delivered.lastOrNull()?.replayActive)
            delivered.clear()

            core.startSession()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sut.isActive())
            assertEquals(2L, config.replayNetworkState.getReplayActivationGeneration())
            assertTrue(delivered.any { it.replayActive })

            sut.uninstall()
            assertEquals(2L, config.replayNetworkState.getStopGeneration())
        } finally {
            core.close()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `request completed in sessionA is attributed to sessionA after rotation during slow callback`() {
        val integrationExecutor = Executors.newSingleThreadExecutor(PostHogThreadFactory("TestNetworkRotation"))
        val appServer = MockWebServer().apply { start() }
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val capturedSnapshots = Collections.synchronizedList(mutableListOf<PostHogEvent>())
        val snapshotCaptured = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                sessionReplayConfig.maskCapturedNetworkRequest =
                    PostHogMaskCapturedNetworkRequest { req ->
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                        req
                    }
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                maskCapturedNetworkRequestProvider = { sessionReplayConfig.maskCapturedNetworkRequest }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (event.event == "\$snapshot") {
                            val data = event.properties?.get("\$snapshot_data") as? List<*>
                            val hasNetwork =
                                data?.any { item ->
                                    ((item as? RRPluginEvent)?.data as? Map<*, *>)?.get("plugin") == "rrweb/network@1"
                                } == true
                            if (hasNetwork) {
                                capturedSnapshots.add(event)
                                snapshotCaptured.countDown()
                            }
                        }
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val sessionA = postHog.getSessionId()!!.toString()

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/items").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }

            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            integration.onSessionIdChanged()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())

            releaseCallback.countDown()
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(snapshotCaptured.await(5, TimeUnit.SECONDS))

            assertEquals(1, capturedSnapshots.size)
            assertEquals(sessionA, capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            releaseCallback.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `network record completing during continuous session rotation handoff is deferred and emitted for original session`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                sessionReplayConfig.maskCapturedNetworkRequest =
                    PostHogMaskCapturedNetworkRequest { req ->
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                        req
                    }
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                maskCapturedNetworkRequestProvider = { sessionReplayConfig.maskCapturedNetworkRequest }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (event.event == "\$snapshot") {
                            val data = event.properties?.get("\$snapshot_data") as? List<*>
                            val hasNetwork =
                                data?.any { item ->
                                    ((item as? RRPluginEvent)?.data as? Map<*, *>)?.get("plugin") == "rrweb/network@1"
                                } == true
                            if (hasNetwork) {
                                capturedSnapshots.add(event)
                            }
                        }
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val sessionA = postHog.getSessionId()!!.toString()

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/items").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }

            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            integration.onSessionIdChanged()
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())

            // Callback finishes and hands off to integrationExecutor BEFORE main thread runs startRecording.
            releaseCallback.countDown()
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            // Main thread now completes the continuous session rotation cleanly and runs the deferred task.
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(1, capturedSnapshots.size)
            assertEquals(sessionA, capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            releaseCallback.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `network record deferred during session rotation is dropped when new session is sampled out`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }
        var localSampleRate: Double? = null

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sampleRateProvider = { localSampleRate }
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                sessionReplayConfig.maskCapturedNetworkRequest =
                    PostHogMaskCapturedNetworkRequest { req ->
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                        req
                    }
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                maskCapturedNetworkRequestProvider = { sessionReplayConfig.maskCapturedNetworkRequest }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (event.event == "\$snapshot") {
                            val data = event.properties?.get("\$snapshot_data") as? List<*>
                            val hasNetwork =
                                data?.any { item ->
                                    ((item as? RRPluginEvent)?.data as? Map<*, *>)?.get("plugin") == "rrweb/network@1"
                                } == true
                            if (hasNetwork) {
                                capturedSnapshots.add(event)
                            }
                        }
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/items").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }

            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            localSampleRate = 0.0
            integration.onSessionIdChanged()
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())

            // Callback finishes and hands off to integrationExecutor BEFORE main thread runs rotation decision.
            releaseCallback.countDown()
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            // Main thread rejects sessionB via sampling, fails rotation, and runs the deferred task.
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(integration.isActive())
            assertEquals(1L, config.replayNetworkState.getStopGeneration())
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(0, capturedSnapshots.size)
        } finally {
            releaseCallback.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `short session network snapshot rotated after 30 minutes is dropped instead of leaking into new session buffer`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        var nowMs = 1_700_000_000_000L
        val fakeClock =
            object : com.posthog.internal.PostHogDateProvider {
                override fun currentDate(): Date = Date(nowMs)

                override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMs + seconds * 1000L)

                override fun currentTimeMillis(): Long = nowMs

                override fun nanoTime(): Long = nowMs * 1_000_000L
            }
        PostHogSessionManager.setDateProvider(fakeClock)
        com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(fakeClock)
        PostHogSessionManager.setAppInBackground(false)

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "minimumDurationMilliseconds" to 30_000,
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                dateProvider = fakeClock
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                sessionReplayConfig.maskCapturedNetworkRequest =
                    PostHogMaskCapturedNetworkRequest { req ->
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                        req
                    }
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                maskCapturedNetworkRequestProvider = { sessionReplayConfig.maskCapturedNetworkRequest }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            integration.onRemoteConfig(loaded = true)
            assertTrue(integration.isActive())
            val sessionA = postHog.getSessionId()!!.toString()

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/items").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }

            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            // Automatic 30-minute inactivity rotation while sessionA never met 30s buffered duration.
            nowMs += 31L * 60L * 1000L
            val sessionB = postHog.getSessionId()!!.toString()
            assertTrue(sessionA != sessionB)
            shadowOf(Looper.getMainLooper()).idle()
            integration.onRemoteConfig(loaded = true)
            assertTrue(integration.isActive())

            val replayQueue = config.replayQueueHolder!!
            Thread.sleep(150)
            assertEquals(0, replayQueue.bufferDepth)

            releaseCallback.countDown()
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            Thread.sleep(200)

            assertEquals(0, capturedSnapshots.size)
            assertEquals(0, replayQueue.depth)
            assertEquals(0, replayQueue.bufferDepth)
        } finally {
            releaseCallback.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
            PostHogSessionManager.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
            com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
        }
    }

    @Test
    fun `qualified session network snapshot rotated after 30 minutes bypasses new session buffer`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        var nowMs = 1_700_000_000_000L
        val fakeClock =
            object : com.posthog.internal.PostHogDateProvider {
                override fun currentDate(): Date = Date(nowMs)

                override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMs + seconds * 1000L)

                override fun currentTimeMillis(): Long = nowMs

                override fun nanoTime(): Long = nowMs * 1_000_000L
            }
        PostHogSessionManager.setDateProvider(fakeClock)
        com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(fakeClock)
        PostHogSessionManager.setAppInBackground(false)

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "minimumDurationMilliseconds" to 30_000,
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                dateProvider = fakeClock
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                sessionReplayConfig.maskCapturedNetworkRequest =
                    PostHogMaskCapturedNetworkRequest { req ->
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                        req
                    }
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                maskCapturedNetworkRequestProvider = { sessionReplayConfig.maskCapturedNetworkRequest }
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            integration.onRemoteConfig(loaded = true)
            assertTrue(integration.isActive())
            val sessionA = postHog.getSessionId()!!.toString()
            val replayQueue = config.replayQueueHolder!!

            postHog.capture(
                "\$snapshot",
                properties =
                    mapOf(
                        "\$snapshot_data" to listOf(mapOf("type" to 4, "timestamp" to nowMs)),
                        "\$snapshot_source" to "mobile",
                        "\$session_id" to sessionA,
                        "\$window_id" to sessionA,
                    ),
            )
            var waited = 0
            while (replayQueue.bufferDepth < 1 && waited < 50) {
                Thread.sleep(20)
                waited++
            }
            assertEquals(1, replayQueue.bufferDepth)
            nowMs += 35_000L
            postHog.capture(
                "\$snapshot",
                properties =
                    mapOf(
                        "\$snapshot_data" to listOf(mapOf("type" to 2, "timestamp" to nowMs)),
                        "\$snapshot_source" to "mobile",
                        "\$session_id" to sessionA,
                        "\$window_id" to sessionA,
                    ),
            )
            waited = 0
            while (replayQueue.depth < 2 && waited < 100) {
                Thread.sleep(25)
                waited++
            }
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            val depthBeforeNetwork = replayQueue.depth
            assertTrue(depthBeforeNetwork >= 2)
            assertEquals(0, replayQueue.bufferDepth)

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/qualified-a").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }

            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            // Automatic 30-minute inactivity rotation to brand-new sessionB (resets hasPassedMinimumDuration = false).
            nowMs += 31L * 60L * 1000L
            val sessionB = postHog.getSessionId()!!.toString()
            assertTrue(sessionA != sessionB)
            shadowOf(Looper.getMainLooper()).idle()
            integration.onRemoteConfig(loaded = true)
            assertTrue(integration.isActive())
            Thread.sleep(150)

            releaseCallback.countDown()
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            Thread.sleep(250)

            assertEquals(depthBeforeNetwork + 1, replayQueue.depth)
            assertEquals(0, replayQueue.bufferDepth)
        } finally {
            releaseCallback.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
            PostHogSessionManager.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
            com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
        }
    }

    private fun isNetworkSnapshotEvent(event: PostHogEvent): Boolean {
        if (event.event != "\$snapshot") return false
        val data = event.properties?.get("\$snapshot_data") as? List<*>
        return data?.any { item ->
            ((item as? RRPluginEvent)?.data as? Map<*, *>)?.get("plugin") == "rrweb/network@1"
        } == true
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractNetworkRequests(event: PostHogEvent): List<Map<String, Any?>> {
        val data = event.properties?.get("\$snapshot_data") as? List<*> ?: return emptyList()
        return data.flatMap { item ->
            val map = (item as? RRPluginEvent)?.data as? Map<*, *> ?: return@flatMap emptyList()
            if (map["plugin"] != "rrweb/network@1") {
                emptyList()
            } else {
                val payload = map["payload"] as? Map<*, *>
                payload?.get("requests") as? List<Map<String, Any?>> ?: emptyList()
            }
        }
    }

    @Test
    fun `crash drain awaits delayed maskCapturedNetworkRequest callback inside crash budget`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                sessionReplayConfig.maskCapturedNetworkRequest =
                    PostHogMaskCapturedNetworkRequest { req ->
                        Thread.sleep(50)
                        req
                    }
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                maskCapturedNetworkRequestProvider = { sessionReplayConfig.maskCapturedNetworkRequest }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val previousDefaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"crashTrigger":true}"""))
            val req = Request.Builder().url(appServer.url("/before-crash").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"crashTrigger":true}""", it.body?.string()) }

            Thread.getDefaultUncaughtExceptionHandler()?.uncaughtException(Thread.currentThread(), RuntimeException("simulated crash"))
            assertEquals(1, capturedSnapshots.size, "Expected completed network record to be drained before crash exit")
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            Thread.setDefaultUncaughtExceptionHandler(previousDefaultHandler)
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `crash drain delivers timing-only network records immediately after response read`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue("sessionReplay", mapOf("endpoint" to "/s/"))
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val previousDefaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            var missedCount = 0
            for (i in 1..20) {
                capturedSnapshots.clear()
                appServer.enqueue(MockResponse().setBody("ok-$i"))
                val req = Request.Builder().url(appServer.url("/timing-$i").newBuilder().host("api.example.com").build()).build()
                client.newCall(req).execute().use { assertEquals("ok-$i", it.body?.string()) }

                Thread.getDefaultUncaughtExceptionHandler()?.uncaughtException(Thread.currentThread(), RuntimeException("crash-$i"))
                if (capturedSnapshots.isEmpty()) {
                    missedCount++
                }
                config.replayNetworkCaptureProcessor.awaitIdle(5_000L)
                integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            }

            assertEquals(0, missedCount, "Timing-only crash drain missed $missedCount of 20 completed network records")
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            Thread.setDefaultUncaughtExceptionHandler(previousDefaultHandler)
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `background-thread onSessionIdChanged rotation preserves deferred original-session record`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val rotationReachedPrePost = CountDownLatch(1)
        val allowRotationPost = CountDownLatch(1)
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                logger =
                    object : PostHogLogger {
                        override fun log(message: String) {
                            if (message.contains("Re-initializing recording for new session")) {
                                rotationReachedPrePost.countDown()
                                allowRotationPost.await(5, TimeUnit.SECONDS)
                            }
                        }

                        override fun isEnabled(): Boolean = true
                    }
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                sessionReplayConfig.maskCapturedNetworkRequest =
                    PostHogMaskCapturedNetworkRequest { req ->
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                        req
                    }
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                maskCapturedNetworkRequestProvider = { sessionReplayConfig.maskCapturedNetworkRequest }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val sessionA = postHog.getSessionId()!!.toString()

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/items").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            val rotationThread =
                Thread {
                    PostHogSessionManager.setSessionId(UUID.randomUUID())
                }
            rotationThread.start()
            assertTrue(rotationReachedPrePost.await(5, TimeUnit.SECONDS))

            releaseCallback.countDown()
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            allowRotationPost.countDown()
            rotationThread.join(5_000L)

            shadowOf(Looper.getMainLooper()).runOneTask()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(1, capturedSnapshots.size, "Expected original-session record to survive background rotation")
            assertEquals(sessionA, capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            releaseCallback.countDown()
            allowRotationPost.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `deferred network record for new session B survives restart bufferEpoch advance`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            val epochDuringRotation = config.replayQueueHolder!!.bufferEpoch

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/after-rotate").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }

            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            val epochAfterRestart = config.replayQueueHolder!!.bufferEpoch
            assertNotEquals(epochDuringRotation, epochAfterRestart, "Expected restart to advance bufferEpoch")
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(
                1,
                capturedSnapshots.size,
                "Deferred new-session record dropped by stale epoch ($epochDuringRotation != $epochAfterRestart)",
            )
            assertEquals(sessionB.toString(), capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `request whose completion getSessionId triggers 30min idle rotation emits in new session`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer()
        appServer.start()
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        var nowMs = 1_700_000_000_000L
        val fakeClock =
            object : com.posthog.internal.PostHogDateProvider {
                override fun currentDate(): Date = Date(nowMs)

                override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMs + seconds * 1000L)

                override fun currentTimeMillis(): Long = nowMs

                override fun nanoTime(): Long = nowMs * 1_000_000L
            }
        PostHogSessionManager.setDateProvider(fakeClock)
        com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(fakeClock)
        PostHogSessionManager.setAppInBackground(false)

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                dateProvider = fakeClock
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)

        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .addInterceptor(
                    okhttp3.Interceptor { chain ->
                        val resp = chain.proceed(chain.request())
                        nowMs += 31L * 60L * 1000L
                        resp
                    },
                )
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val sessionA = postHog.getSessionId()!!.toString()

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/cross-expiry").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }

            val sessionB = PostHogSessionManager.peekSessionId()!!.toString()
            assertNotEquals(sessionA, sessionB, "Expected completion getSessionId() to rotate session")
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertTrue(integration.isActive())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            assertEquals(1, capturedSnapshots.size, "Expected request crossing expiry boundary to emit in sessionB")
            assertEquals(sessionB, capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
            PostHogSessionManager.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
            com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
        }
    }

    @Test
    fun `timing-only request completing after linked flag turns off and on is recorded`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val linkedFlagEnabled = AtomicBoolean(true)
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": true,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "linkedFlag": "rec-flag",
                                        "networkPayloadCapture": {"recordHeaders": false, "recordBody": false}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        path.contains("/flags") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"featureFlags":{"rec-flag":${linkedFlagEnabled.get()}}}""")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        appServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestStarted.countDown()
                    assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                    return MockResponse().setResponseCode(200).setBody("ok")
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "linkedFlag" to "rec-flag",
                        "networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to false),
                    ),
                )
                setValue("featureFlags", mapOf("rec-flag" to true))
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = false
                sessionReplayConfig.captureNetworkBodies = false
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val initialStopGen = config.replayNetworkState.getStopGeneration()

            val requestThread =
                Thread {
                    val req = Request.Builder().url(appServer.url("/timing-only").newBuilder().host("api.example.com").build()).build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals("ok", resp.body?.string())
                    }
                }
            requestThread.start()
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            linkedFlagEnabled.set(false)
            val offDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { offDone.countDown() }
            assertTrue(offDone.await(5, TimeUnit.SECONDS))
            integration.onRemoteConfig(loaded = true)
            config.replayNetworkState.onReplayDeactivated()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.getStopGeneration() > initialStopGen)

            linkedFlagEnabled.set(true)
            val onDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { onDone.countDown() }
            assertTrue(onDone.await(5, TimeUnit.SECONDS))
            integration.onRemoteConfig(loaded = true)
            shadowOf(Looper.getMainLooper()).idle()
            config.replayNetworkState.onReplayActivated()
            assertTrue(integration.isActive())

            releaseResponse.countDown()
            requestThread.join(5_000L)
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(1, capturedSnapshots.size, "Timing-only request should survive non-explicit linked-flag stop and restart")
        } finally {
            releaseResponse.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `payload-enabled request completing after linked flag turns off and on is dropped`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val linkedFlagEnabled = AtomicBoolean(true)
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": true,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "linkedFlag": "rec-flag",
                                        "networkPayloadCapture": {"recordHeaders": true, "recordBody": false}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        path.contains("/flags") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"featureFlags":{"rec-flag":${linkedFlagEnabled.get()}}}""")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        appServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestStarted.countDown()
                    assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                    return MockResponse().setResponseCode(200).setBody("ok")
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "linkedFlag" to "rec-flag",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to false),
                    ),
                )
                setValue("featureFlags", mapOf("rec-flag" to true))
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = false
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            val requestThread =
                Thread {
                    val req = Request.Builder().url(appServer.url("/headers-on").newBuilder().host("api.example.com").build()).build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals("ok", resp.body?.string())
                    }
                }
            requestThread.start()
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            linkedFlagEnabled.set(false)
            val offDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { offDone.countDown() }
            assertTrue(offDone.await(5, TimeUnit.SECONDS))
            integration.onRemoteConfig(loaded = true)
            config.replayNetworkState.onReplayDeactivated()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(integration.isActive())

            linkedFlagEnabled.set(true)
            val onDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { onDone.countDown() }
            assertTrue(onDone.await(5, TimeUnit.SECONDS))
            integration.onRemoteConfig(loaded = true)
            shadowOf(Looper.getMainLooper()).idle()
            config.replayNetworkState.onReplayActivated()
            assertTrue(integration.isActive())

            releaseResponse.countDown()
            requestThread.join(5_000L)
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(0, capturedSnapshots.size)
        } finally {
            releaseResponse.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `timing-only request completing after explicit stopSessionReplay and restart is dropped`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        appServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestStarted.countDown()
                    assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                    return MockResponse().setResponseCode(200).setBody("ok")
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to false)),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            val requestThread =
                Thread {
                    val req = Request.Builder().url(appServer.url("/explicit-stop").newBuilder().host("api.example.com").build()).build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals("ok", resp.body?.string())
                    }
                }
            requestThread.start()
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            postHog.stopSessionReplay()
            assertFalse(integration.isActive())
            postHog.startSessionReplay(resumeCurrent = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            releaseResponse.countDown()
            requestThread.join(5_000L)
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(0, capturedSnapshots.size)
        } finally {
            releaseResponse.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `session-B record queued during rotation survives when main-thread restart completes before replay executor runs`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val executorBlocked = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            integrationExecutor.submit {
                executorBlocked.countDown()
                releaseExecutor.await(5, TimeUnit.SECONDS)
            }
            assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            val epochDuringRotation = config.replayQueueHolder!!.bufferEpoch

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/race-after-restart").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val epochAfterRestart = config.replayQueueHolder!!.bufferEpoch
            assertNotEquals(epochDuringRotation, epochAfterRestart)

            releaseExecutor.countDown()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(1, capturedSnapshots.size, "Session-B record queued before restart completed was dropped")
            assertEquals(sessionB.toString(), capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            releaseExecutor.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `unrelated clearBuffer during or after automatic session rotation still drops stale session-B record`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val executorBlocked = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            integrationExecutor.submit {
                executorBlocked.countDown()
                releaseExecutor.await(5, TimeUnit.SECONDS)
            }
            assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertFalse(integration.isActive())

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/cleared-during-rotation").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))

            // Unrelated buffer clear advances bufferEpoch beyond the pre-restart epoch before restart completes.
            config.replayQueueHolder!!.clearBuffer()

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            releaseExecutor.countDown()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(0, capturedSnapshots.size, "Expected unrelated clearBuffer to invalidate queued session-B batch")
        } finally {
            releaseExecutor.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `unrelated clearBuffer after automatic session rotation restart drops stale deferred session-B record`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val executorBlocked = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertFalse(integration.isActive())

            // Let executor defer the batch into rotationDeferredBatches before restart.
            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/deferred-clear-after").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            // Block executor so drainRotationDeferredBatches queues behind it, then restart and clearBuffer() after restart.
            integrationExecutor.submit {
                executorBlocked.countDown()
                releaseExecutor.await(5, TimeUnit.SECONDS)
            }
            assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            config.replayQueueHolder!!.clearBuffer()

            releaseExecutor.countDown()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(0, capturedSnapshots.size, "Expected post-restart clearBuffer to invalidate drained session-B batch")
        } finally {
            releaseExecutor.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `back-to-back automatic session rotations before main runs preserve deferred session-C record`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val executorBlocked = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            val sessionB = UUID.randomUUID()
            val sessionC = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            PostHogSessionManager.setSessionId(sessionC)
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            // Defer sessionC batch at epoch E1 before main runs both queued restarts.
            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/back-to-back").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            // Block executor across both main-thread restarts (E1 -> E2 -> E3) so the drained E1 batch runs after E3.
            integrationExecutor.submit {
                executorBlocked.countDown()
                releaseExecutor.await(5, TimeUnit.SECONDS)
            }
            assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            releaseExecutor.countDown()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(1, capturedSnapshots.size, "Expected deferred session-C batch to survive back-to-back restarts")
            assertEquals(sessionC.toString(), capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            releaseExecutor.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `pending body bytes and memory cap hold across blocked replay executor handoff`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val executorBlocked = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            integrationExecutor.submit {
                executorBlocked.countDown()
                releaseExecutor.await(10, TimeUnit.SECONDS)
            }
            assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))

            val oneMbJson = "{\"d\":\"" + "x".repeat(1_000_000 - 8) + "\"}"
            assertEquals(1_000_000, oneMbJson.toByteArray(Charsets.UTF_8).size)

            repeat(18) { idx ->
                appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(oneMbJson))
                val req = Request.Builder().url(appServer.url("/large-$idx").newBuilder().host("api.example.com").build()).build()
                client.newCall(req).execute().use { resp ->
                    assertEquals(1_000_000, resp.body?.string()?.length)
                }
                assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            }

            val pendingWhileBlocked = config.replayNetworkCaptureProcessor.pendingBodyBytes
            val recordsWhileBlocked = config.replayNetworkCaptureProcessor.pendingRecordCount
            releaseExecutor.countDown()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(
                16_000_000L,
                pendingWhileBlocked,
                "Expected pendingBodyBytes to remain charged while bodies wait in blocked replay executor queue",
            )
            assertEquals(16, recordsWhileBlocked)
            assertTrue(
                capturedSnapshots.size <= 16,
                "Expected >16MB overflow records to be dropped while replay executor was blocked, but delivered ${capturedSnapshots.size}",
            )
            drainReplayQueue(config)
            assertEquals(0L, config.replayNetworkCaptureProcessor.pendingBodyBytes)
            assertEquals(0, config.replayNetworkCaptureProcessor.pendingRecordCount)
        } finally {
            releaseExecutor.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `failed session rotation releases retained body bytes for deferred network batches`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            val payload = "{\"d\":\"" + "x".repeat(100_000 - 8) + "\"}"
            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(payload))
            val req = Request.Builder().url(appServer.url("/deferred-fail").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals(100_000, it.body?.string()?.length) }

            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(100_000L, config.replayNetworkCaptureProcessor.pendingBodyBytes)
            assertEquals(1, config.replayNetworkCaptureProcessor.pendingRecordCount)

            // Disable session replay before main looper runs rotation restart so rotation fails.
            postHog.stopSessionReplay()
            shadowOf(Looper.getMainLooper()).idle()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            drainReplayQueue(config)
            assertEquals(0L, config.replayNetworkCaptureProcessor.pendingBodyBytes)
            assertEquals(0, config.replayNetworkCaptureProcessor.pendingRecordCount)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `wrapper record submitted during paused automatic session rotation is preserved`() {
        val integrationExecutor = createReplayExecutor()
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val startMirror = postHog.getReplayNetworkMirrorState()
            assertTrue(startMirror.replayActive)

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertFalse(postHog.isSessionReplayActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            val accepted =
                postHog.captureWrapperNetworkReplayRecord(
                    requestItem =
                        mapOf(
                            "name" to "https://api.example.com/wrapper-during-rotation",
                            "method" to "POST",
                            "requestHeaders" to mapOf("x-client" to "rn"),
                            "responseBody" to """{"ok":true}""",
                            "timestamp" to 1_000L,
                            "duration" to 25L,
                            "initiatorType" to "fetch",
                            "entryType" to "resource",
                        ),
                    eventTimestamp = 1_025L,
                    startState = PostHogWrapperNetworkStartState.ACTIVE,
                    replayActivationGenerationAtStart = startMirror.replayActivationGeneration,
                    stopGenerationAtStart = startMirror.stopGeneration,
                    networkLifecycleGenerationAtStart = startMirror.networkLifecycleGeneration,
                )

            shadowOf(Looper.getMainLooper()).idle()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertTrue(accepted, "Expected wrapper record during continuous session rotation to be accepted")
            assertEquals(1, capturedSnapshots.size, "Expected deferred wrapper record to emit once rotation resumed")
            assertEquals(sessionB.toString(), capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            postHog.close()
            integrationExecutor.shutdownNow()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `wrapper record submitted during paused automatic session rotation is dropped when rotation fails or consent opts out`() {
        val integrationExecutor = createReplayExecutor()
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val startMirror = postHog.getReplayNetworkMirrorState()

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            // Stale generation is still rejected during rotation.
            val rejectedStaleGen =
                postHog.captureWrapperNetworkReplayRecord(
                    requestItem =
                        mapOf(
                            "name" to "https://api.example.com/stale",
                            "method" to "GET",
                            "timestamp" to 1_000L,
                            "duration" to 5L,
                        ),
                    eventTimestamp = 1_005L,
                    startState = PostHogWrapperNetworkStartState.ACTIVE,
                    replayActivationGenerationAtStart = startMirror.replayActivationGeneration + 1L,
                    stopGenerationAtStart = startMirror.stopGeneration,
                    networkLifecycleGenerationAtStart = startMirror.networkLifecycleGeneration,
                )
            assertFalse(rejectedStaleGen)

            // Valid record queued during rotation is dropped when opt-out happens before rotation completes.
            val accepted =
                postHog.captureWrapperNetworkReplayRecord(
                    requestItem =
                        mapOf(
                            "name" to "https://api.example.com/optout",
                            "method" to "GET",
                            "timestamp" to 1_000L,
                            "duration" to 5L,
                        ),
                    eventTimestamp = 1_005L,
                    startState = PostHogWrapperNetworkStartState.ACTIVE,
                    replayActivationGenerationAtStart = startMirror.replayActivationGeneration,
                    stopGenerationAtStart = startMirror.stopGeneration,
                    networkLifecycleGenerationAtStart = startMirror.networkLifecycleGeneration,
                )
            assertTrue(accepted)
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            postHog.optOut()
            shadowOf(Looper.getMainLooper()).idle()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(0, capturedSnapshots.size)
        } finally {
            postHog.close()
            integrationExecutor.shutdownNow()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `idle session rotation inside onFeatureFlagsLoaded does not deactivate replay or drop in-flight network record`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val failFlags = AtomicBoolean(false)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        var nowMs = 1_700_000_000_000L
        val fakeClock =
            object : PostHogDateProvider {
                override fun currentDate(): Date = Date(nowMs)

                override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMs + seconds * 1000L)

                override fun currentTimeMillis(): Long = nowMs

                override fun nanoTime(): Long = nowMs * 1_000_000L
            }
        PostHogSessionManager.setDateProvider(fakeClock)
        com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(fakeClock)
        PostHogSessionManager.setAppInBackground(false)

        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": true,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "version": 2,
                                        "triggerGroups": [{"id": "g1", "name": "g1", "sampleRate": 1.0, "conditions": {}}],
                                        "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        path.contains("/flags") ->
                            if (failFlags.get()) {
                                MockResponse().setResponseCode(500).setBody("error")
                            } else {
                                MockResponse().setResponseCode(200).setBody("""{"featureFlags":{"any-flag":true}}""")
                            }
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        appServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestStarted.countDown()
                    assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"ok":true}""")
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "version" to 2,
                        "triggerGroups" to
                            listOf(
                                mapOf(
                                    "id" to "g1",
                                    "name" to "g1",
                                    "sampleRate" to 1.0,
                                    "conditions" to emptyMap<String, Any>(),
                                ),
                            ),
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                dateProvider = fakeClock
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive(), "Replay must be active before flags reload")
            val sessionA = postHog.getSessionId()!!.toString()
            val initialStopGen = config.replayNetworkState.getStopGeneration()

            val requestThread =
                Thread {
                    val req =
                        Request.Builder()
                            .url(appServer.url("/mid-callback-rotation").newBuilder().host("api.example.com").build())
                            .build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals("""{"ok":true}""", resp.body?.string())
                    }
                }
            requestThread.start()
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            // 500 on /flags enters startSessionReplayOnFeatureFlagsLoaded() where onFeatureFlagsLoaded()
            // rotates the 31m-idle session via trigger-group re-evaluation.
            failFlags.set(true)
            nowMs += 31L * 60L * 1000L
            val reloadDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { reloadDone.countDown() }
            assertTrue(reloadDone.await(5, TimeUnit.SECONDS))

            val sessionB = PostHogSessionManager.peekSessionId()?.toString()
            assertTrue(sessionB != null && sessionB != sessionA, "Expected idle session rotation during flags reload")
            assertEquals(initialStopGen, config.replayNetworkState.getStopGeneration())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())

            releaseResponse.countDown()
            requestThread.join(5_000L)
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(initialStopGen, config.replayNetworkState.getStopGeneration())
            assertEquals(1, capturedSnapshots.size, "Expected in-flight network record to emit after rotation")
        } finally {
            releaseResponse.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
            PostHogSessionManager.setDateProvider(PostHogDeviceDateProvider())
            com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(PostHogDeviceDateProvider())
        }
    }

    @Test
    fun `reloadFeatureFlags during in-flight automatic session rotation does not hijack rotation or bump activation generation`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()

        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": true,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        path.contains("/flags") ->
                            MockResponse().setResponseCode(200).setBody("""{"featureFlags":{"any-flag":true}}""")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val startMirror = postHog.getReplayNetworkMirrorState()
            assertTrue(startMirror.replayActive)

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            // Background flags reload while rotation restart is still queued on main must not hijack rotation.
            val reloadDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { reloadDone.countDown() }
            assertTrue(reloadDone.await(5, TimeUnit.SECONDS))

            assertFalse(integration.isActive(), "Background flags reload must not hijack queued main-thread rotation restart")
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(
                startMirror.replayActivationGeneration,
                config.replayNetworkState.getReplayActivationGeneration(),
            )
            assertEquals(
                startMirror.stopGeneration,
                config.replayNetworkState.getStopGeneration(),
            )

            // Wrapper record started before rotation remains valid across the flags reload and emits after main runs.
            val accepted =
                postHog.captureWrapperNetworkReplayRecord(
                    requestItem =
                        mapOf(
                            "name" to "https://api.example.com/after-flags-reload-during-rotation",
                            "method" to "GET",
                            "requestHeaders" to mapOf("x-client" to "rn"),
                            "timestamp" to 1_000L,
                            "duration" to 15L,
                        ),
                    eventTimestamp = 1_015L,
                    startState = PostHogWrapperNetworkStartState.ACTIVE,
                    replayActivationGenerationAtStart = startMirror.replayActivationGeneration,
                    stopGenerationAtStart = startMirror.stopGeneration,
                    networkLifecycleGenerationAtStart = startMirror.networkLifecycleGeneration,
                )
            assertTrue(accepted)

            shadowOf(Looper.getMainLooper()).idle()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertTrue(integration.isActive())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(
                startMirror.replayActivationGeneration,
                config.replayNetworkState.getReplayActivationGeneration(),
            )
            assertEquals(
                startMirror.stopGeneration,
                config.replayNetworkState.getStopGeneration(),
            )
            assertEquals(1, capturedSnapshots.size)
            assertEquals(sessionB.toString(), capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            postHog.close()
            integrationExecutor.shutdownNow()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `trigger group activation after rotation restart preserves deferred session-B network record`() {
        runTriggerGroupAfterRotationRestartScenario(deferBeforeRestart = true)
    }

    @Test
    fun `trigger group activation after rotation restart preserves directly queued session-B network record`() {
        runTriggerGroupAfterRotationRestartScenario(deferBeforeRestart = false)
    }

    private fun runTriggerGroupAfterRotationRestartScenario(deferBeforeRestart: Boolean) {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val executorBlocked = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "version" to 2,
                        "triggerGroups" to
                            listOf(
                                mapOf(
                                    "id" to "g1",
                                    "name" to "always-on",
                                    "sampleRate" to 1.0,
                                    "conditions" to emptyMap<String, Any>(),
                                ),
                                mapOf(
                                    "id" to "g2",
                                    "name" to "event-triggered",
                                    "sampleRate" to 1.0,
                                    "conditions" to mapOf("events" to listOf(mapOf("name" to "activate_g2"))),
                                ),
                            ),
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            if (!deferBeforeRestart) {
                integrationExecutor.submit {
                    executorBlocked.countDown()
                    releaseExecutor.await(5, TimeUnit.SECONDS)
                }
                assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))
            }

            val sessionB = UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionB)
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            val epochDuringRotation = config.replayQueueHolder!!.bufferEpoch

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/trigger-after-restart").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))

            if (deferBeforeRestart) {
                integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
                integrationExecutor.submit {
                    executorBlocked.countDown()
                    releaseExecutor.await(5, TimeUnit.SECONDS)
                }
                assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))
            }

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val epochAfterRestart = config.replayQueueHolder!!.bufferEpoch
            assertNotEquals(epochDuringRotation, epochAfterRestart)

            postHog.capture("activate_g2")
            assertEquals(epochAfterRestart, config.replayQueueHolder!!.bufferEpoch)

            releaseExecutor.countDown()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(1, capturedSnapshots.size)
            assertEquals(sessionB.toString(), capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            releaseExecutor.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `successful 200 flags reload triggering idle session rotation preserves rotation continuity and emits in-flight network record`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        var nowMs = 1_700_000_000_000L
        val fakeClock =
            object : PostHogDateProvider {
                override fun currentDate(): Date = Date(nowMs)

                override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMs + seconds * 1000L)

                override fun currentTimeMillis(): Long = nowMs

                override fun nanoTime(): Long = nowMs * 1_000_000L
            }
        PostHogSessionManager.setDateProvider(fakeClock)
        com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(fakeClock)
        PostHogSessionManager.setAppInBackground(false)

        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": true,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "version": 2,
                                        "triggerGroups": [{"id": "g1", "name": "g1", "sampleRate": 1.0, "conditions": {}}],
                                        "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        path.contains("/flags") ->
                            MockResponse().setResponseCode(200).setBody("""{"featureFlags":{"any-flag":true}}""")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        appServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestStarted.countDown()
                    assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"ok":true}""")
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "version" to 2,
                        "triggerGroups" to
                            listOf(
                                mapOf(
                                    "id" to "g1",
                                    "name" to "g1",
                                    "sampleRate" to 1.0,
                                    "conditions" to emptyMap<String, Any>(),
                                ),
                            ),
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                dateProvider = fakeClock
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val sessionA = postHog.getSessionId()!!.toString()
            val initialStopGen = config.replayNetworkState.getStopGeneration()
            val initialActGen = config.replayNetworkState.getReplayActivationGeneration()

            val requestThread =
                Thread {
                    val req =
                        Request.Builder()
                            .url(appServer.url("/idle-rotation-200").newBuilder().host("api.example.com").build())
                            .build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals("""{"ok":true}""", resp.body?.string())
                    }
                }
            requestThread.start()
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            nowMs += 31L * 60L * 1000L
            val reloadDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { reloadDone.countDown() }
            assertTrue(reloadDone.await(5, TimeUnit.SECONDS))

            val sessionB = PostHogSessionManager.peekSessionId()?.toString()
            assertTrue(sessionB != null && sessionB != sessionA)
            assertEquals(initialStopGen, config.replayNetworkState.getStopGeneration())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            assertFalse(integration.isActive())
            assertEquals(initialActGen, config.replayNetworkState.getReplayActivationGeneration())

            shadowOf(Looper.getMainLooper()).idle()
            releaseResponse.countDown()
            requestThread.join(5_000L)
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertTrue(integration.isActive())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(initialStopGen, config.replayNetworkState.getStopGeneration())
            assertEquals(initialActGen, config.replayNetworkState.getReplayActivationGeneration())
            assertEquals(1, capturedSnapshots.size)
        } finally {
            releaseResponse.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
            PostHogSessionManager.setDateProvider(PostHogDeviceDateProvider())
            com.posthog.vendor.uuid.TimeBasedEpochGenerator.setDateProvider(PostHogDeviceDateProvider())
        }
    }

    @Test
    fun `deferred session-B network record captured before advanceBufferEpoch survives rotation restart`() {
        runPreEpochAdvanceScenario(deferBeforeRestart = true, clearBufferAfterOnSessionIdChanged = false)
    }

    @Test
    fun `directly queued session-B network record captured before advanceBufferEpoch survives rotation restart`() {
        runPreEpochAdvanceScenario(deferBeforeRestart = false, clearBufferAfterOnSessionIdChanged = false)
    }

    @Test
    fun `unrelated clearBuffer still drops session-B network record captured before advanceBufferEpoch`() {
        runPreEpochAdvanceScenario(deferBeforeRestart = true, clearBufferAfterOnSessionIdChanged = true)
    }

    private fun runPreEpochAdvanceScenario(
        deferBeforeRestart: Boolean,
        clearBufferAfterOnSessionIdChanged: Boolean,
    ) {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val pausedBeforeAdvanceEpoch = CountDownLatch(1)
        val releaseBeforeAdvanceEpoch = CountDownLatch(1)
        val executorBlocked = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val initialRemoteConfigDone = CountDownLatch(1)
        val rotationThreadRef = AtomicReference<Thread?>(null)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "masking" to mapOf("mobile" to mapOf("maskAllText" to true)),
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.maskAllTextInputs = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                logger =
                    object : PostHogLogger {
                        override fun log(message: String) {
                            if (Thread.currentThread() === rotationThreadRef.get() &&
                                message.contains("The project setting turns on maskAllTextInputs")
                            ) {
                                pausedBeforeAdvanceEpoch.countDown()
                                releaseBeforeAdvanceEpoch.await(5, TimeUnit.SECONDS)
                            }
                        }

                        override fun isEnabled(): Boolean = true
                    }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        config.addIntegration(
            object : PostHogIntegration {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun onRemoteConfig(loaded: Boolean) {
                    initialRemoteConfigDone.countDown()
                }
            },
        )
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        var rotationThread: Thread? = null
        try {
            assertTrue(initialRemoteConfigDone.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val epochBeforeRotation = config.replayQueueHolder!!.bufferEpoch

            if (!deferBeforeRestart) {
                integrationExecutor.submit {
                    executorBlocked.countDown()
                    releaseExecutor.await(5, TimeUnit.SECONDS)
                }
                assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))
            }

            config.sessionReplayConfig.maskAllTextInputs = false

            val sessionB = UUID.randomUUID()
            rotationThread =
                Thread {
                    PostHogSessionManager.setSessionId(sessionB)
                }.also {
                    rotationThreadRef.set(it)
                    it.start()
                }

            assertTrue(pausedBeforeAdvanceEpoch.await(5, TimeUnit.SECONDS))
            assertEquals(sessionB.toString(), PostHogSessionManager.peekSessionId()?.toString())
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(epochBeforeRotation, config.replayQueueHolder!!.bufferEpoch)

            appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(appServer.url("/e0-gap").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { assertEquals("""{"ok":true}""", it.body?.string()) }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            if (deferBeforeRestart) {
                integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            }

            releaseBeforeAdvanceEpoch.countDown()
            rotationThread.join(5_000L)
            val epochAfterOnSessionIdChanged = config.replayQueueHolder!!.bufferEpoch
            assertNotEquals(epochBeforeRotation, epochAfterOnSessionIdChanged)

            if (clearBufferAfterOnSessionIdChanged) {
                config.replayQueueHolder!!.clearBuffer()
            }

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val epochAfterRestart = config.replayQueueHolder!!.bufferEpoch
            assertNotEquals(epochAfterOnSessionIdChanged, epochAfterRestart)

            if (!deferBeforeRestart) {
                releaseExecutor.countDown()
            }
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            if (clearBufferAfterOnSessionIdChanged) {
                assertEquals(0, capturedSnapshots.size)
            } else {
                assertEquals(1, capturedSnapshots.size)
                assertEquals(sessionB.toString(), capturedSnapshots.single().properties?.get("\$session_id"))
            }
        } finally {
            releaseBeforeAdvanceEpoch.countDown()
            releaseExecutor.countDown()
            rotationThread?.join(5_000L)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `remote config disable then re-enable during rotation drops spanning request and captures new one`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val mirrorUpdates = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()
        val replayRemotelyEnabled = AtomicBoolean(true)
        val spanningStarted = CountDownLatch(1)
        val releaseSpanning = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            if (replayRemotelyEnabled.get()) {
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody(
                                        """
                                        {
                                          "hasFeatureFlags": false,
                                          "capturePerformance": {"network_timing": true},
                                          "sessionRecording": {
                                            "endpoint": "/s/",
                                            "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                          }
                                        }
                                        """.trimIndent(),
                                    )
                            } else {
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody(
                                        """
                                        {
                                          "hasFeatureFlags": false,
                                          "capturePerformance": {"network_timing": true},
                                          "sessionRecording": false
                                        }
                                        """.trimIndent(),
                                    )
                            }
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        appServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/spanning") {
                        spanningStarted.countDown()
                        assertTrue(releaseSpanning.await(5, TimeUnit.SECONDS))
                    }
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setHeader("X-Resp", "ok")
                        .setBody("""{"path":"${request.path}"}""")
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val remoteConfigLatchRef = AtomicReference<CountDownLatch?>(null)
        config.addIntegration(
            object : PostHogIntegration {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun onRemoteConfig(loaded: Boolean) {
                    remoteConfigLatchRef.get()?.countDown()
                }
            },
        )
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        var spanningThread: Thread? = null
        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val mirrorDisabledLatch = CountDownLatch(1)
            val mirrorReenabledLatchRef = AtomicReference<CountDownLatch?>(null)
            postHog.setReplayNetworkMirrorStateListener {
                mirrorUpdates.add(it)
                if (!it.replayActive) {
                    mirrorDisabledLatch.countDown()
                } else {
                    mirrorReenabledLatchRef.get()?.countDown()
                }
            }
            assertTrue(mirrorUpdates.last().replayActive)
            val initialStopGen = config.replayNetworkState.getStopGeneration()

            spanningThread =
                Thread {
                    val req =
                        Request.Builder()
                            .url(appServer.url("/spanning").newBuilder().host("api.example.com").build())
                            .header("X-Req", "span")
                            .post("""{"req":"span"}""".toRequestBody("application/json".toMediaType()))
                            .build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals("""{"path":"/spanning"}""", resp.body?.string())
                    }
                }.apply { start() }
            assertTrue(spanningStarted.await(5, TimeUnit.SECONDS))

            // Start session rotation without draining the main looper so sessionRotationInProgress is true.
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            // Disable session recording remotely during sessionRotationInProgress.
            replayRemotelyEnabled.set(false)
            val disableDone = CountDownLatch(1)
            remoteConfigLatchRef.set(disableDone)
            config.remoteConfigHolder!!.loadRemoteConfig(postHog.distinctId(), anonymousId = null, groups = null)
            assertTrue(disableDone.await(5, TimeUnit.SECONDS))
            assertTrue(mirrorDisabledLatch.await(5, TimeUnit.SECONDS))

            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(initialStopGen + 1L, config.replayNetworkState.getStopGeneration())
            assertFalse(mirrorUpdates.last().replayActive)

            // Re-enable remotely before the main looper drains, then drain main looper.
            val mirrorReenabledLatch = CountDownLatch(1)
            mirrorReenabledLatchRef.set(mirrorReenabledLatch)
            replayRemotelyEnabled.set(true)
            val reenableDone = CountDownLatch(1)
            remoteConfigLatchRef.set(reenableDone)
            config.remoteConfigHolder!!.loadRemoteConfig(postHog.distinctId(), anonymousId = null, groups = null)
            assertTrue(reenableDone.await(5, TimeUnit.SECONDS))

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(mirrorReenabledLatch.await(5, TimeUnit.SECONDS))
            assertTrue(integration.isActive())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertTrue(mirrorUpdates.last().replayActive)

            // Complete the spanning request: must be dropped even after re-enable.
            releaseSpanning.countDown()
            spanningThread.join(5_000L)
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(0, capturedSnapshots.size)

            // A new request started after re-enable must still capture with headers and bodies.
            val afterReq =
                Request.Builder()
                    .url(appServer.url("/after-reenable").newBuilder().host("api.example.com").build())
                    .header("X-Req", "after")
                    .post("""{"req":"after"}""".toRequestBody("application/json".toMediaType()))
                    .build()
            client.newCall(afterReq).execute().use { resp ->
                assertEquals("""{"path":"/after-reenable"}""", resp.body?.string())
            }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(1, capturedSnapshots.size)
            val reqItem = extractNetworkRequests(capturedSnapshots.single()).single()
            assertTrue((reqItem["name"] as String).endsWith("/after-reenable"))
            assertEquals("""{"req":"after"}""", reqItem["requestBody"])
            assertEquals("""{"path":"/after-reenable"}""", reqItem["responseBody"])
        } finally {
            releaseSpanning.countDown()
            spanningThread?.join(5_000L)
            postHog.setReplayNetworkMirrorStateListener(null)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `routine enabled remote config refresh during rotation completes without competing start or generation bump`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": false,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val logs = CopyOnWriteArrayList<String>()
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                logger =
                    object : PostHogLogger {
                        override fun log(message: String) {
                            logs.add(message)
                        }

                        override fun isEnabled(): Boolean = true
                    }
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val remoteConfigLatchRef = AtomicReference<CountDownLatch?>(null)
        config.addIntegration(
            object : PostHogIntegration {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun onRemoteConfig(loaded: Boolean) {
                    remoteConfigLatchRef.get()?.countDown()
                }
            },
        )
        val postHog = PostHog.with(config) as PostHog

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            assertEquals(1L, config.replayNetworkState.getReplayActivationGeneration())

            PostHogSessionManager.setSessionId(UUID.randomUUID())
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            val refreshDone = CountDownLatch(1)
            remoteConfigLatchRef.set(refreshDone)
            config.remoteConfigHolder!!.loadRemoteConfig(postHog.distinctId(), anonymousId = null, groups = null)
            assertTrue(refreshDone.await(5, TimeUnit.SECONDS))

            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            assertEquals(1L, config.replayNetworkState.getReplayActivationGeneration())

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())
            assertEquals(1L, config.replayNetworkState.getReplayActivationGeneration())
            assertTrue(
                logs.none { it.contains("Remote config enabled recording. Resuming.") },
                "Expected routine refresh during rotation not to schedule competing resume, logs=$logs",
            )
        } finally {
            postHog.close()
            integrationExecutor.shutdownNow()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `remote disable firing during completingSessionRotation before decorViews claim prevents reactivation`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val replayRemotelyEnabled = AtomicBoolean(true)
        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            if (replayRemotelyEnabled.get()) {
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody(
                                        """
                                        {
                                          "hasFeatureFlags": false,
                                          "capturePerformance": {"network_timing": true},
                                          "sessionRecording": {
                                            "endpoint": "/s/",
                                            "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                          }
                                        }
                                        """.trimIndent(),
                                    )
                            } else {
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody(
                                        """
                                        {
                                          "hasFeatureFlags": false,
                                          "capturePerformance": {"network_timing": true},
                                          "sessionRecording": false
                                        }
                                        """.trimIndent(),
                                    )
                            }
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val remoteConfigLatchRef = AtomicReference<CountDownLatch?>(null)
        val injectDisableOnRotationSample = AtomicBoolean(false)
        val disableInjected = AtomicBoolean(false)
        lateinit var postHogRef: PostHog
        lateinit var configRef: PostHogAndroidConfig

        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sampleRateProvider = {
                    if (injectDisableOnRotationSample.compareAndSet(true, false)) {
                        // Fires on main thread inside canRestartForNewSession right before
                        // startRecording(completingSessionRotation = true) claims decorViews.
                        replayRemotelyEnabled.set(false)
                        val disableDone = CountDownLatch(1)
                        remoteConfigLatchRef.set(disableDone)
                        configRef.remoteConfigHolder!!.loadRemoteConfig(postHogRef.distinctId(), anonymousId = null, groups = null)
                        assertTrue(disableDone.await(5, TimeUnit.SECONDS))
                        disableInjected.set(true)
                    }
                    1.0
                }
            }
        configRef = config
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        config.addIntegration(
            object : PostHogIntegration {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun onRemoteConfig(loaded: Boolean) {
                    remoteConfigLatchRef.get()?.countDown()
                }
            },
        )
        val postHog = PostHog.with(config) as PostHog
        postHogRef = postHog

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val initialStopGen = config.replayNetworkState.getStopGeneration()

            injectDisableOnRotationSample.set(true)
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(disableInjected.get(), "Expected sampleRateProvider hook to inject remote disable during rotation")
            assertFalse(integration.isActive(), "Remote disable before decorViews claim must prevent rotation reactivation")
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(initialStopGen + 1L, config.replayNetworkState.getStopGeneration())
        } finally {
            postHog.close()
            integrationExecutor.shutdownNow()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `trigger group flag disable during sessionRotationInProgress stops rotation and does not reactivate`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val gateFlagEnabled = AtomicBoolean(true)

        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": true,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "version": 2,
                                        "triggerGroups": [
                                          {
                                            "id": "g-flag",
                                            "name": "g-flag",
                                            "sampleRate": 1.0,
                                            "conditions": {"flag": "replay-gate"}
                                          }
                                        ],
                                        "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        path.contains("/flags") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"featureFlags":{"replay-gate":${gateFlagEnabled.get()}}}""")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "version" to 2,
                        "triggerGroups" to
                            listOf(
                                mapOf(
                                    "id" to "g-flag",
                                    "name" to "g-flag",
                                    "sampleRate" to 1.0,
                                    "conditions" to mapOf("flag" to "replay-gate"),
                                ),
                            ),
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (
                (config.remoteConfigHolder?.hasRemoteConfigFetched() != true || !integration.isActive()) &&
                System.nanoTime() < deadlineInitial
            ) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            val initialStopGen = config.replayNetworkState.getStopGeneration()

            PostHogSessionManager.setSessionId(UUID.randomUUID())
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            gateFlagEnabled.set(false)
            val flagsDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { flagsDone.countDown() }
            assertTrue(flagsDone.await(5, TimeUnit.SECONDS))

            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertFalse(integration.isActive())
            assertEquals(initialStopGen + 1L, config.replayNetworkState.getStopGeneration())
            assertFalse(postHog.getReplayNetworkMirrorState().replayActive)

            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(integration.isActive())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
        } finally {
            postHog.close()
            integrationExecutor.shutdownNow()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `interceptor TOCTOU deactivate-reactivate after post-mask canRecord drops stale record and releases body budget`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val maskRan = AtomicBoolean(false)
        val injectedToctou = AtomicBoolean(false)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                sessionReplayConfig.captureNetworkHeaders = true
                sessionReplayConfig.captureNetworkBodies = true
                sessionReplayConfig.maskCapturedNetworkRequest =
                    PostHogMaskCapturedNetworkRequest { req ->
                        maskRan.set(true)
                        req
                    }
                captureNetworkHeadersProvider = {
                    if (maskRan.compareAndSet(true, false)) {
                        // Runs immediately after post-mask canRecord() and before captureReplayEvents().
                        replayNetworkState.onReplayDeactivated()
                        replayNetworkState.onReplayActivated()
                        injectedToctou.set(true)
                    }
                    sessionReplayConfig.captureNetworkHeaders
                }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                maskCapturedNetworkRequestProvider = { sessionReplayConfig.maskCapturedNetworkRequest }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            assertEquals(0L, config.replayNetworkState.getStopGeneration())

            appServer.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"payload":"sensitive-body"}"""),
            )
            val req =
                Request.Builder()
                    .url(appServer.url("/toctou-window").newBuilder().host("api.example.com").build())
                    .post("""{"req":"body"}""".toRequestBody("application/json".toMediaType()))
                    .build()
            client.newCall(req).execute().use { resp ->
                assertEquals("""{"payload":"sensitive-body"}""", resp.body?.string())
            }

            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertTrue(injectedToctou.get(), "Expected TOCTOU hook to fire between post-mask canRecord and captureReplayEvents")
            assertEquals(1L, config.replayNetworkState.getStopGeneration())
            assertEquals(0, capturedSnapshots.size, "Stale record must be dropped when stopGeneration advances before captureReplayEvents")
            assertEquals(0, config.replayNetworkCaptureProcessor.pendingRecordCount)
            drainReplayQueue(config)
            assertEquals(0L, config.replayNetworkCaptureProcessor.pendingBodyBytes)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `default timing-only capture delivers all 60 requests when replay executor is blocked`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val executorBlocked = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue("sessionReplay", mapOf("endpoint" to "/s/"))
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                // Default options: headers off, bodies off, no mask callback.
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            integrationExecutor.submit {
                executorBlocked.countDown()
                releaseExecutor.await(10, TimeUnit.SECONDS)
            }
            assertTrue(executorBlocked.await(5, TimeUnit.SECONDS))

            repeat(60) { idx ->
                appServer.enqueue(MockResponse().setBody("ok-$idx"))
                val req = Request.Builder().url(appServer.url("/timing-burst-$idx").newBuilder().host("api.example.com").build()).build()
                client.newCall(req).execute().use { resp ->
                    assertEquals("ok-$idx", resp.body?.string())
                }
            }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            val recordsWhileBlocked = config.replayNetworkCaptureProcessor.pendingRecordCount

            releaseExecutor.countDown()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(60, recordsWhileBlocked, "Expected all 60 timing-only records to remain queued while replay executor is blocked")
            val deliveredRequests = capturedSnapshots.flatMap { extractNetworkRequests(it) }
            assertEquals(60, deliveredRequests.size, "Expected all 60 timing-only network rows to be delivered")
            assertEquals(0, config.replayNetworkCaptureProcessor.pendingRecordCount)
            assertEquals(0L, config.replayNetworkCaptureProcessor.pendingBodyBytes)
        } finally {
            releaseExecutor.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `remote config raising sampleRate during failing rotation does not lose permitted resume`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        val remoteSampleRate = AtomicReference("0.5")

        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": false,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "sampleRate": "${remoteSampleRate.get()}",
                                        "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "sampleRate" to "0.5",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }

        val remoteConfigLatchRef = AtomicReference<CountDownLatch?>(null)
        val injectRefreshOnSampleOut = AtomicBoolean(false)
        val refreshInjected = AtomicBoolean(false)
        lateinit var postHogRef: PostHog
        lateinit var configRef: PostHogAndroidConfig

        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                logger =
                    object : PostHogLogger {
                        override fun log(message: String) {
                            // Fires inside makeSamplingDecision(sessionB) right before canRestartForNewSession
                            // returns false and finally calls failSessionRotation().
                            if (message.contains("will not be sent to the server.") &&
                                injectRefreshOnSampleOut.compareAndSet(true, false)
                            ) {
                                remoteSampleRate.set("1.0")
                                val refreshDone = CountDownLatch(1)
                                remoteConfigLatchRef.set(refreshDone)
                                configRef.remoteConfigHolder!!.loadRemoteConfig(
                                    postHogRef.distinctId(),
                                    anonymousId = null,
                                    groups = null,
                                )
                                assertTrue(refreshDone.await(5, TimeUnit.SECONDS))
                                refreshInjected.set(true)
                            }
                        }

                        override fun isEnabled(): Boolean = true
                    }
            }
        configRef = config
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        config.addIntegration(
            object : PostHogIntegration {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun onRemoteConfig(loaded: Boolean) {
                    remoteConfigLatchRef.get()?.countDown()
                }
            },
        )
        val postHog = PostHog.with(config) as PostHog
        postHogRef = postHog

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()

            // Ensure session A is sampled IN at 0.5 and actively recording.
            val remoteConfig = config.remoteConfigHolder!!
            if (!integration.isActive()) {
                var sessionA: UUID? = null
                repeat(200) {
                    if (sessionA == null) {
                        val candidate = UUID.randomUUID()
                        if (remoteConfig.makeSamplingDecision(candidate.toString())) {
                            sessionA = candidate
                        }
                    }
                }
                PostHogSessionManager.setSessionId(requireNotNull(sessionA))
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertTrue(integration.isActive(), "Session A must be active before rotation")

            // Pick a session B that is deterministically sampled OUT at 0.5.
            var sessionB: UUID? = null
            repeat(200) {
                if (sessionB == null) {
                    val candidate = UUID.randomUUID()
                    if (!remoteConfig.makeSamplingDecision(candidate.toString())) {
                        sessionB = candidate
                    }
                }
            }
            val targetSessionB = requireNotNull(sessionB)

            // Arm injection right before rotating to session B.
            injectRefreshOnSampleOut.set(true)
            PostHogSessionManager.setSessionId(targetSessionB)
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            // Run main looper: rotation evaluates old 0.5 sampleRate -> false, concurrent /config raises
            // sampleRate to 1.0 before failSessionRotation(), then main drains any queued resume.
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(refreshInjected.get(), "Expected /config reload to complete during rotation decision")
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertTrue(
                integration.isActive(),
                "Expected replay to recover and activate under refreshed sampleRate=1.0 after failing rotation",
            )
        } finally {
            postHog.close()
            integrationExecutor.shutdownNow()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `remote config refresh during failing rotation with sampleRateProvider resumes replay`() {
        val integrationExecutor = createReplayExecutor()
        val postHogServer = MockWebServer().apply { start() }
        postHogServer.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """
                                    {
                                      "hasFeatureFlags": false,
                                      "capturePerformance": {"network_timing": true},
                                      "sessionRecording": {
                                        "endpoint": "/s/",
                                        "networkPayloadCapture": {"recordHeaders": true, "recordBody": true}
                                      }
                                    }
                                    """.trimIndent(),
                                )
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val remoteConfigLatchRef = AtomicReference<CountDownLatch?>(null)
        val inject = AtomicBoolean(false)
        val refreshInjected = AtomicBoolean(false)
        lateinit var postHogRef: PostHog
        lateinit var configRef: PostHogAndroidConfig

        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = true
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                sampleRateProvider = {
                    if (inject.compareAndSet(true, false)) {
                        val refreshDone = CountDownLatch(1)
                        remoteConfigLatchRef.set(refreshDone)
                        configRef.remoteConfigHolder!!.loadRemoteConfig(
                            postHogRef.distinctId(),
                            anonymousId = null,
                            groups = null,
                        )
                        assertTrue(refreshDone.await(5, TimeUnit.SECONDS))
                        refreshInjected.set(true)
                        0.0
                    } else {
                        1.0
                    }
                }
            }
        configRef = config
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        config.addIntegration(
            object : PostHogIntegration {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun onRemoteConfig(loaded: Boolean) {
                    remoteConfigLatchRef.get()?.countDown()
                }
            },
        )
        val postHog = PostHog.with(config) as PostHog
        postHogRef = postHog

        try {
            val deadlineInitial = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (config.remoteConfigHolder?.hasRemoteConfigFetched() != true && System.nanoTime() < deadlineInitial) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            inject.set(true)
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(refreshInjected.get())
            assertTrue(
                integration.isActive(),
                "Expected permitted config refresh during failing rotation to resume replay",
            )
        } finally {
            postHog.close()
            integrationExecutor.shutdownNow()
            postHogServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `timing-only burst of 100 requests during session rotation delivers all 100 records`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue("sessionReplay", mapOf("endpoint" to "/s/"))
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 200
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            // Start an automatic session rotation without letting main run the restart yet.
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            repeat(100) { idx ->
                appServer.enqueue(MockResponse().setBody("ok-$idx"))
                val req =
                    Request.Builder()
                        .url(appServer.url("/rotation-timing-$idx").newBuilder().host("api.example.com").build())
                        .build()
                client.newCall(req).execute().use { resp ->
                    assertEquals("ok-$idx", resp.body?.string())
                }
            }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            // Now let main finish the rotation restart and drain deferred batches.
            shadowOf(Looper.getMainLooper()).idle()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(integration.isActive())

            val deliveredRequests = capturedSnapshots.flatMap { extractNetworkRequests(it) }
            assertEquals(
                100,
                deliveredRequests.size,
                "Expected all 100 timing-only records during rotation to be delivered (not truncated at 64)",
            )
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `64 timing-only image requests during session rotation do not starve an admitted JSON payload record`() {
        val integrationExecutor = createReplayExecutor()
        val appServer = MockWebServer().apply { start() }
        val capturedSnapshots = CopyOnWriteArrayList<PostHogEvent>()
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue("capturePerformance", mapOf("network_timing" to true))
                setValue(
                    "sessionReplay",
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 200
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
                cachePreferences = prefs
                sessionReplay = true
                // Ordinary bodies-only config: headers off, bodies on, no mask callback.
                sessionReplayConfig.captureNetworkHeaders = false
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkHeadersProvider = { sessionReplayConfig.captureNetworkHeaders }
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) capturedSnapshots.add(event)
                        event
                    },
                )
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), integrationExecutor)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()

        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())

            // Start an automatic session rotation without idling main.
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())

            // 64 binary image requests: no headers, no body captured, no mask callback -> timing-only slots.
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            repeat(64) { idx ->
                appServer.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(pngBytes)),
                )
                val req =
                    Request.Builder()
                        .url(appServer.url("/asset-$idx.png").newBuilder().host("api.example.com").build())
                        .build()
                client.newCall(req).execute().use { resp ->
                    resp.body?.bytes()
                }
            }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            // Now 1 JSON API request: hasBody=true -> admitted into payload slot 1 of 32.
            appServer.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"important":"payload"}"""),
            )
            val jsonReq =
                Request.Builder()
                    .url(appServer.url("/important-json").newBuilder().host("api.example.com").build())
                    .build()
            client.newCall(jsonReq).execute().use { resp ->
                assertEquals("""{"important":"payload"}""", resp.body?.string())
            }
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)

            // Complete rotation and drain deferred batches.
            shadowOf(Looper.getMainLooper()).idle()
            integrationExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(integration.isActive())

            val deliveredRequests = capturedSnapshots.flatMap { extractNetworkRequests(it) }
            assertEquals(65, deliveredRequests.size, "Expected 64 timing-only + 1 JSON payload record")
            val jsonDelivered = deliveredRequests.filter { it["name"].toString().contains("/important-json") }
            assertEquals(
                1,
                jsonDelivered.size,
                "Expected admitted JSON payload record to survive 64 timing-only image requests during rotation; " +
                    "totalDelivered=${deliveredRequests.size}",
            )
            assertEquals("""{"important":"payload"}""", jsonDelivered.single()["responseBody"])
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            postHog.close()
            integrationExecutor.shutdownNow()
            appServer.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    private class SubmitProbeExecutor(private val delegate: ExecutorService) : ExecutorService by delegate {
        @Volatile
        var onSubmit: () -> Unit = {}

        override fun submit(task: Runnable): Future<*> {
            onSubmit()
            return delegate.submit(task)
        }
    }

    // PostHog owns the replay queue thread, so tests block it in the connectivity check of a flush.
    private class ReplayQueueBlocker : PostHogNetworkStatus {
        private val blocked = CountDownLatch(1)
        private val gate = CountDownLatch(1)

        private var flush: () -> Unit = {}

        @Volatile
        private var armed = false

        override fun register(callback: () -> Unit) {
            flush = callback
        }

        override fun isConnected(): Boolean {
            if (armed && Thread.currentThread().name == "PostHogReplayQueueThread") {
                blocked.countDown()
                gate.await()
            }
            return false
        }

        // Starting the queue registers its own flush, which runs even while replay is buffering. A flush is
        // ignored while another one is pending.
        fun block(config: PostHogAndroidConfig) {
            assertNotNull(config.replayQueueHolder).start()
            armed = true
            assertTrue(
                (1..3_000).any {
                    flush()
                    blocked.await(10, TimeUnit.MILLISECONDS)
                },
            )
        }

        fun unblock() = gate.countDown()
    }

    // Encryption runs on the replay queue thread right as an event is written to disk.
    private class ReplayWriteProbe(private val config: PostHogAndroidConfig) : PostHogEncryption {
        val bodyBytesAtWrite = CopyOnWriteArrayList<Long>()
        val written = CopyOnWriteArrayList<String>()

        override fun decrypt(inputStream: InputStream): InputStream = inputStream

        override fun encrypt(outputStream: OutputStream): OutputStream {
            if (Thread.currentThread().name != "PostHogReplayQueueThread") return outputStream
            bodyBytesAtWrite.add(config.replayNetworkCaptureProcessor.pendingBodyBytes)
            val copy = ByteArrayOutputStream()
            return object : FilterOutputStream(outputStream) {
                override fun write(b: Int) {
                    super.write(b)
                    copy.write(b)
                }

                override fun close() {
                    super.close()
                    written.add(copy.toString("UTF-8"))
                }
            }
        }
    }

    // A buffer clear runs behind the tasks already queued on the replay queue thread. The second one also
    // covers a task that one of those queued.
    private fun drainReplayQueue(config: PostHogAndroidConfig) {
        val queue = assertNotNull(config.replayQueueHolder)
        repeat(2) {
            queue.clearBuffer(advanceEpoch = false)
            awaitCondition(timeoutMs = 30_000) { !queue.isBufferClearPending }
        }
    }

    private inner class WrapperReplay(
        val config: PostHogAndroidConfig,
        val postHog: PostHog,
        val integration: PostHogReplayIntegration,
        val replayQueueBlocker: ReplayQueueBlocker,
        private val executor: ExecutorService,
        private val snapshots: List<PostHogEvent>,
    ) {
        val replayQueue = assertNotNull(config.replayQueueHolder)
        private val gate = CountDownLatch(1)
        private val start = postHog.getReplayNetworkMirrorState()

        val deliveredRequests: List<Map<String, Any?>>
            get() = snapshots.flatMap { extractNetworkRequests(it) }

        fun blockExecutor() {
            val blocked = CountDownLatch(1)
            executor.submit {
                blocked.countDown()
                gate.await()
            }
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
        }

        fun unblockExecutor() = gate.countDown()

        fun drainExecutor() {
            executor.submit {}.get(30, TimeUnit.SECONDS)
        }

        fun beginRotation() {
            PostHogSessionManager.setSessionId(UUID.randomUUID())
            assertFalse(integration.isActive())
            assertTrue(config.replayNetworkState.isSessionRotationInProgress())
        }

        fun probeWrites() = ReplayWriteProbe(config).also { config.encryption = it }

        fun awaitMinimumDurationHold() =
            awaitCondition {
                integration.debugProperties()["\$sdk_debug_replay_flush_hold_reason"] == "below_minimum_duration"
            }

        fun send(
            body: String? = null,
            headers: Map<String, String>? = null,
        ): Boolean =
            postHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    buildMap {
                        put("name", "https://api.example.com/wrapper")
                        put("method", "GET")
                        put("timestamp", 1_000L)
                        put("duration", 5L)
                        body?.let { put("responseBody", it) }
                        headers?.let { put("responseHeaders", it) }
                    },
                eventTimestamp = 1_005L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = start.replayActivationGeneration,
                stopGenerationAtStart = start.stopGeneration,
                networkLifecycleGenerationAtStart = start.networkLifecycleGeneration,
            )

        fun assertPending(
            records: Int,
            bytes: Long,
        ) {
            assertEquals(records, config.replayNetworkCaptureProcessor.pendingRecordCount)
            assertEquals(bytes, config.replayNetworkCaptureProcessor.pendingBodyBytes)
        }
    }

    @OptIn(PostHogInternalReplayApi::class)
    private fun withWrapperReplay(
        executor: ExecutorService = createReplayExecutor(),
        minimumDurationMs: Long? = null,
        configure: PostHogAndroidConfig.() -> Unit = {},
        test: WrapperReplay.() -> Unit,
    ) {
        val snapshots = CopyOnWriteArrayList<PostHogEvent>()
        val storage = tmpDir.newFolder().absolutePath
        val replayQueueBlocker = ReplayQueueBlocker()
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                networkStatus = replayQueueBlocker
                cachePreferences =
                    PostHogMemoryPreferences().apply {
                        setValue("capturePerformance", mapOf("network_timing" to true))
                        setValue(
                            "sessionReplay",
                            mapOf(
                                "endpoint" to "/s/",
                                "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                            ),
                        )
                    }
                sessionReplay = true
                sessionReplayConfig.captureNetworkBodies = true
                captureNetworkBodiesProvider = { sessionReplayConfig.captureNetworkBodies }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (isNetworkSnapshotEvent(event)) snapshots.add(event)
                        event
                    },
                )
                configure()
            }
        val integration = PostHogReplayIntegration(context, config, MainHandler(), executor)
        integration.setSessionReplayMinimumDuration(minimumDurationMs)
        config.addIntegration(integration)
        val postHog = PostHog.with(config) as PostHog
        var replay: WrapperReplay? = null
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            replay = WrapperReplay(config, postHog, integration, replayQueueBlocker, executor, snapshots)
            replay.test()
        } finally {
            replay?.unblockExecutor()
            replayQueueBlocker.unblock()
            postHog.close()
            executor.shutdownNow()
            PostHogSessionManager.endSession()
        }
    }

    private fun assertWaitingWrapperRecordsReleasedAfter(teardown: WrapperReplay.() -> Unit) =
        withWrapperReplay {
            blockExecutor()
            assertTrue(send(body = "x".repeat(1_000)))
            assertTrue(send())

            teardown()
            assertPending(records = 2, bytes = 1_000L)

            unblockExecutor()
            drainExecutor()
            drainReplayQueue(config)
            assertPending(records = 0, bytes = 0L)
            assertEquals(0, deliveredRequests.size)
        }

    @Test
    fun `wrapper records waiting for a blocked replay executor stay inside the body byte limit`() =
        withWrapperReplay {
            val body = "x".repeat(1_000_000)
            blockExecutor()

            assertEquals(16, (1..60).count { send(body) })
            assertPending(records = 16, bytes = 16_000_000L)
            assertEquals(0, deliveredRequests.size)

            unblockExecutor()
            drainExecutor()
            drainReplayQueue(config)
            assertEquals(16, deliveredRequests.size)
            assertPending(records = 0, bytes = 0L)

            assertTrue(send(body))
            drainExecutor()
            drainReplayQueue(config)
            assertEquals(17, deliveredRequests.size)
            assertPending(records = 0, bytes = 0L)
        }

    @Test
    fun `wrapper payload records over the record cap are refused while timing-only records are accepted`() =
        withWrapperReplay {
            blockExecutor()

            repeat(32) { assertTrue(send(body = "x"), "payload record $it") }
            assertFalse(send(body = "x"))
            assertTrue(send())
            assertPending(records = 33, bytes = 32L)
        }

    private fun WrapperReplay.withOkHttp(test: (request: (path: String, body: String) -> Unit) -> Unit) {
        val appServer = MockWebServer().apply { start() }
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }
        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog))
                .build()
        try {
            test { path, body ->
                appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(body))
                val url = appServer.url(path).newBuilder().host("api.example.com").build()
                client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() }
                assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            appServer.shutdown()
        }
    }

    @Test
    fun `wrapper records share the body byte limit with the OkHttp interceptor`() =
        withWrapperReplay {
            withOkHttp { request ->
                val body = "x".repeat(1_000_000)
                blockExecutor()
                repeat(16) { assertTrue(send(body)) }
                request("/while-full", """{"ok":true}""")
                assertPending(records = 16, bytes = 16_000_000L)

                unblockExecutor()
                drainExecutor()
                drainReplayQueue(config)
                request("/after-drain", """{"ok":true}""")
                drainExecutor()
                drainReplayQueue(config)

                val okHttpNames = deliveredRequests.map { it["name"].toString() }.filterNot { it.endsWith("/wrapper") }
                assertEquals(listOf("/after-drain"), okHttpNames.map { "/" + it.substringAfterLast("/") })
                assertPending(records = 0, bytes = 0L)
            }
        }

    @Test
    fun `wrapper record bodies stay inside the byte limit until the replay queue has written them`() =
        withWrapperReplay {
            val body = "x".repeat(1_000_000)
            replayQueueBlocker.block(config)

            assertEquals(16, (1..60).count { send(body) })
            drainExecutor()
            assertEquals(16, deliveredRequests.size)
            assertPending(records = 0, bytes = 16_000_000L)

            replayQueueBlocker.unblock()
            drainReplayQueue(config)
            assertPending(records = 0, bytes = 0L)

            assertTrue(send(body))
            drainExecutor()
            assertEquals(17, deliveredRequests.size)
        }

    @Test
    fun `OkHttp record bodies stay inside the byte limit until the replay queue has written them`() =
        withWrapperReplay {
            withOkHttp { request ->
                val body = "{\"d\":\"" + "x".repeat(1_000_000 - 8) + "\"}"
                replayQueueBlocker.block(config)

                repeat(60) { request("/large-$it", body) }
                drainExecutor()
                assertEquals(16, deliveredRequests.size)
                assertPending(records = 0, bytes = 16_000_000L)

                replayQueueBlocker.unblock()
                drainReplayQueue(config)
                assertPending(records = 0, bytes = 0L)

                request("/after-drain", body)
                drainExecutor()
                assertEquals(17, deliveredRequests.size)
            }
        }

    @Test
    fun `records over the payload record cap still go through while the replay queue is blocked`() =
        withWrapperReplay {
            withOkHttp { request ->
                replayQueueBlocker.block(config)

                repeat(40) {
                    assertTrue(send(body = "x"), "wrapper record $it")
                    request("/small-$it", "x")
                    drainExecutor()
                }
                assertEquals(80, deliveredRequests.size)
                assertPending(records = 0, bytes = 80L)

                replayQueueBlocker.unblock()
                drainReplayQueue(config)
                assertPending(records = 0, bytes = 0L)
            }
        }

    @Test
    fun `records without a body go through while the replay queue holds the whole body byte limit`() =
        withWrapperReplay {
            val body = "x".repeat(1_000_000)
            replayQueueBlocker.block(config)
            repeat(16) { assertTrue(send(body)) }
            drainExecutor()
            assertFalse(send(body = "x"))

            repeat(40) {
                assertTrue(send(headers = mapOf("x-index" to "$it")), "header-only record $it")
                assertTrue(send(), "timing-only record $it")
                drainExecutor()
            }
            assertEquals(96, deliveredRequests.size)
            assertPending(records = 0, bytes = 16_000_000L)
        }

    @Test
    fun `body bytes do not change the order of other replay events written behind a blocked replay queue`() =
        withWrapperReplay {
            val writes = probeWrites()
            replayQueueBlocker.block(config)
            repeat(5) {
                assertTrue(send(body = "body-$it"))
                val log = RRPluginEvent("rrweb/console@1", mapOf("payload" to listOf("log-$it")), 1_005L)
                assertTrue(integration.captureReplayEvents(listOf(log)))
            }
            drainExecutor()

            replayQueueBlocker.unblock()
            drainReplayQueue(config)

            val order = writes.written.map { assertNotNull(Regex("(body|log)-\\d").find(it)).value }
            assertEquals((0 until 5).flatMap { listOf("body-$it", "log-$it") }, order)
            assertPending(records = 0, bytes = 0L)
        }

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `body bytes stay reserved until the write of a record whose buffering ended while it waited`() =
        withWrapperReplay(minimumDurationMs = 60_000L) {
            val writes = probeWrites()
            awaitMinimumDurationHold()
            replayQueueBlocker.block(config)
            assertTrue(send(body = "x".repeat(1_000)))
            drainExecutor()

            integration.setSessionReplayMinimumDuration(0L)
            assertEquals("active", integration.debugProperties()["\$recording_status"])
            replayQueueBlocker.unblock()
            drainReplayQueue(config)

            assertEquals(listOf(1_000L), writes.bodyBytesAtWrite)
            assertPending(records = 0, bytes = 0L)
        }

    private fun assertEachWriteFreesItsOwnBytes(minimumDurationMs: Long?) =
        withWrapperReplay(minimumDurationMs = minimumDurationMs) {
            val writes = probeWrites()
            if (minimumDurationMs != null) awaitMinimumDurationHold()
            replayQueueBlocker.block(config)
            repeat(3) { assertTrue(send(body = "x".repeat(1_000))) }
            drainExecutor()

            replayQueueBlocker.unblock()
            drainReplayQueue(config)

            assertEquals(listOf(3_000L, 2_000L, 1_000L), writes.bodyBytesAtWrite)
            assertPending(records = 0, bytes = 0L)
        }

    @Test
    fun `each body frees its bytes when it is written and not after the other waiting writes`() =
        assertEachWriteFreesItsOwnBytes(minimumDurationMs = null)

    @Test
    fun `each body frees its bytes when it is buffered and not after the other waiting writes`() =
        assertEachWriteFreesItsOwnBytes(minimumDurationMs = 60_000L)

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `a body that waited past the end of buffering stays reserved when a later one is written first`() =
        withWrapperReplay(minimumDurationMs = 60_000L) {
            val writes = probeWrites()
            awaitMinimumDurationHold()
            replayQueueBlocker.block(config)
            assertTrue(send(body = "x".repeat(1_000)))
            drainExecutor()
            integration.setSessionReplayMinimumDuration(0L)
            assertTrue(send(body = "y".repeat(10)))
            drainExecutor()

            replayQueueBlocker.unblock()
            drainReplayQueue(config)

            assertEquals(listOf('y', 'x'), writes.written.map { if ("yyy" in it) 'y' else 'x' })
            assertEquals(listOf(1_010L, 1_000L), writes.bodyBytesAtWrite)
            assertPending(records = 0, bytes = 0L)
        }

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `body bytes are released once a record is buffered and stay released when it migrates`() =
        withWrapperReplay(minimumDurationMs = 60_000L) {
            val writes = probeWrites()
            awaitMinimumDurationHold()
            assertTrue(send(body = "x".repeat(1_000)))
            drainExecutor()
            awaitCondition { config.replayNetworkCaptureProcessor.pendingBodyBytes == 0L }
            assertEquals(1, replayQueue.bufferDepth)
            assertEquals(listOf(1_000L), writes.bodyBytesAtWrite)

            integration.setSessionReplayMinimumDuration(0L)
            awaitCondition { replayQueue.size == 1 }
            assertEquals(0, replayQueue.bufferDepth)
            assertPending(records = 0, bytes = 0L)
        }

    @Test
    fun `body bytes are released when the replay buffer is cleared behind a waiting record`() =
        withWrapperReplay(minimumDurationMs = 60_000L) {
            val writes = probeWrites()
            awaitMinimumDurationHold()
            replayQueueBlocker.block(config)
            assertTrue(send(body = "x".repeat(1_000)))
            drainExecutor()
            replayQueue.clearBuffer()
            assertPending(records = 0, bytes = 1_000L)

            // Not drainReplayQueue: it clears the buffer itself.
            replayQueueBlocker.unblock()
            awaitCondition { config.replayNetworkCaptureProcessor.pendingBodyBytes == 0L && !replayQueue.isBufferClearPending }
            assertEquals(listOf(1_000L), writes.bodyBytesAtWrite)
            assertEquals(0, replayQueue.bufferDepth)
            assertEquals(0, replayQueue.size)
            assertPending(records = 0, bytes = 0L)
        }

    @Test
    fun `body bytes are released when stricter masking discards a waiting record`() =
        withWrapperReplay(
            minimumDurationMs = 60_000L,
            configure = {
                sessionReplayConfig.maskAllTextInputs = false
                sessionReplayConfig.maskAllImages = false
            },
        ) {
            awaitMinimumDurationHold()
            replayQueueBlocker.block(config)
            assertTrue(send(body = "x".repeat(1_000)))
            drainExecutor()
            val epoch = replayQueue.bufferEpoch
            config.sessionReplayConfig.maskAllTextInputs = true

            replayQueueBlocker.unblock()
            awaitCondition { config.replayNetworkCaptureProcessor.pendingBodyBytes == 0L && !replayQueue.isBufferClearPending }
            assertNotEquals(epoch, replayQueue.bufferEpoch)
            assertEquals(0, replayQueue.bufferDepth)
            assertEquals(0, replayQueue.size)
            assertPending(records = 0, bytes = 0L)
        }

    @OptIn(PostHogInternalReplayApi::class)
    @Test
    fun `body bytes are released when the replay queue drops a waiting record of a stopped recording`() =
        withWrapperReplay(minimumDurationMs = 60_000L) {
            val writes = probeWrites()
            awaitMinimumDurationHold()
            replayQueueBlocker.block(config)
            assertTrue(send(body = "x".repeat(1_000)))
            drainExecutor()
            integration.setSessionReplayMinimumDuration(0L)
            postHog.stopSessionReplay()
            assertPending(records = 0, bytes = 1_000L)

            replayQueueBlocker.unblock()
            drainReplayQueue(config)
            assertEquals(emptyList(), writes.written)
            assertPending(records = 0, bytes = 0L)
        }

    @Test
    fun `body bytes are released when a record waited past a replay buffer discard`() =
        withWrapperReplay {
            blockExecutor()
            assertTrue(send(body = "x".repeat(1_000)))
            replayQueue.clearBuffer()
            assertPending(records = 1, bytes = 1_000L)

            unblockExecutor()
            drainExecutor()
            drainReplayQueue(config)
            assertEquals(0, deliveredRequests.size)
            assertPending(records = 0, bytes = 0L)
        }

    private fun assertQueuedBodyBytesReleasedAfter(teardown: WrapperReplay.() -> Unit) =
        withWrapperReplay {
            replayQueueBlocker.block(config)
            assertTrue(send(body = "x".repeat(1_000)))
            drainExecutor()

            teardown()
            assertPending(records = 0, bytes = 1_000L)

            replayQueueBlocker.unblock()
            drainReplayQueue(config)
            assertPending(records = 0, bytes = 0L)
        }

    @Test
    fun `body bytes queued behind a blocked replay queue are released after an explicit stop`() =
        assertQueuedBodyBytesReleasedAfter { postHog.stopSessionReplay() }

    @Test
    fun `body bytes queued behind a blocked replay queue are released after opt out`() =
        assertQueuedBodyBytesReleasedAfter { postHog.optOut() }

    @Test
    fun `body bytes queued behind a blocked replay queue are released after close`() =
        assertQueuedBodyBytesReleasedAfter { postHog.close() }

    @Test
    fun `waiting wrapper records release their reservation after an explicit stop`() =
        assertWaitingWrapperRecordsReleasedAfter { postHog.stopSessionReplay() }

    @Test
    fun `waiting wrapper records release their reservation after opt out`() = assertWaitingWrapperRecordsReleasedAfter { postHog.optOut() }

    @Test
    fun `waiting wrapper records release their reservation after reset`() = assertWaitingWrapperRecordsReleasedAfter { postHog.reset() }

    @Test
    fun `waiting wrapper records release their reservation after close`() = assertWaitingWrapperRecordsReleasedAfter { postHog.close() }

    @Test
    fun `waiting wrapper records release their reservation after the replay integration is uninstalled`() =
        assertWaitingWrapperRecordsReleasedAfter { integration.uninstall() }

    @Test
    fun `wrapper records deferred by a session rotation stay inside the body byte limit until delivered`() =
        withWrapperReplay {
            val body = "x".repeat(1_000_000)
            beginRotation()

            assertEquals(16, (1..17).count { send(body) })
            drainExecutor()
            assertPending(records = 16, bytes = 16_000_000L)
            assertEquals(0, deliveredRequests.size)

            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(integration.isActive())
            drainExecutor()
            drainReplayQueue(config)
            assertEquals(16, deliveredRequests.size)
            assertPending(records = 0, bytes = 0L)
        }

    @Test
    fun `timing-only wrapper records deferred by a session rotation are not limited by the payload batch cap`() =
        withWrapperReplay {
            beginRotation()
            repeat(65) { assertTrue(send(), "timing-only record $it") }
            drainExecutor()
            assertPending(records = 65, bytes = 0L)

            shadowOf(Looper.getMainLooper()).idle()
            drainExecutor()
            assertEquals(65, deliveredRequests.size)
            assertPending(records = 0, bytes = 0L)
        }

    @Test
    fun `header-only wrapper records deferred by a session rotation are not limited by the payload batch cap`() =
        withWrapperReplay {
            beginRotation()
            repeat(65) { assertTrue(send(headers = mapOf("accept" to "*/*")), "header-only record $it") }
            drainExecutor()
            assertPending(records = 65, bytes = 0L)

            shadowOf(Looper.getMainLooper()).idle()
            drainExecutor()
            assertEquals(65, deliveredRequests.count { "responseHeaders" in it })
            assertPending(records = 0, bytes = 0L)
        }

    private fun assertDeferredWrapperRecordsReleasedAfter(endRotation: WrapperReplay.() -> Unit) =
        withWrapperReplay {
            beginRotation()
            assertTrue(send(body = "x".repeat(1_000)))
            assertTrue(send())
            drainExecutor()
            assertPending(records = 2, bytes = 1_000L)

            endRotation()
            drainReplayQueue(config)
            assertPending(records = 0, bytes = 0L)
            assertEquals(0, deliveredRequests.size)
        }

    @Test
    fun `wrapper records deferred by a session rotation release their reservation when the rotation fails`() =
        assertDeferredWrapperRecordsReleasedAfter {
            config.sessionReplay = false
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(integration.isActive())
        }

    @Test
    fun `wrapper records deferred by a session rotation release their reservation on stop`() =
        assertDeferredWrapperRecordsReleasedAfter { postHog.stopSessionReplay() }

    @Test
    fun `wrapper records deferred by a session rotation release their reservation on close`() =
        assertDeferredWrapperRecordsReleasedAfter { postHog.close() }

    @Test
    fun `wrapper record releases its reservation when the replay executor rejects it`() {
        val delegate = createReplayExecutor()
        val executor = SubmitProbeExecutor(delegate)
        withWrapperReplay(executor) {
            val heldAtSubmit = mutableListOf<Long>()
            val sender = Thread.currentThread()
            // The first remote config result can submit a buffer migration from another thread.
            executor.onSubmit = {
                if (Thread.currentThread() === sender) heldAtSubmit.add(config.replayNetworkCaptureProcessor.pendingBodyBytes)
            }
            delegate.shutdown()

            send(body = "x".repeat(1_000))

            assertEquals(listOf(1_000L), heldAtSubmit)
            drainReplayQueue(config)
            assertPending(records = 0, bytes = 0L)
        }
    }
}

private fun bitmap(image: RRWireframe): Bitmap {
    val bytes = Base64.decode(assertNotNull(image.base64).substringAfter(','), Base64.DEFAULT)
    return assertNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
}

// The dim layer is a small translucent black image the player stretches over the scene.
private fun assertDim(
    frame: RRWireframe,
    amount: Float,
) {
    assertEquals("screenshot", frame.type)
    val image = bitmap(frame)
    try {
        val pixel = image.getPixel(0, 0)
        assertTrue(kotlin.math.abs(Color.alpha(pixel) - amount * 255) <= 3, "alpha ${Color.alpha(pixel)}")
        assertTrue(Color.red(pixel) < 10 && Color.green(pixel) < 10 && Color.blue(pixel) < 10)
    } finally {
        image.recycle()
    }
}

private fun assertSolidBlack(frame: RRWireframe) {
    val image = bitmap(frame)
    try {
        for (x in 0 until image.width) {
            for (y in 0 until image.height) {
                val pixel = image.getPixel(x, y)
                assertEquals(255, Color.alpha(pixel))
                assertTrue(Color.red(pixel) < 10 && Color.green(pixel) < 10 && Color.blue(pixel) < 10)
            }
        }
    } finally {
        image.recycle()
    }
}

private const val TOUCH_IDLE_MS: Long = 500
private const val EVENT_BATCH_MAX_MS: Long = 2_000
private const val TOUCH_DISTINCT_ID: String = "touch-user"

// The crash path's wait in PostHog.
private const val CRASH_SEND_TIMEOUT_MS: Long = 300
