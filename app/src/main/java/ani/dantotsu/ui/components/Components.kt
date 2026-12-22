package ani.dantotsu.ui.components

import androidx.core.widget.NestedScrollView
import android.content.Context
import androidx.compose.foundation.layout.wrapContentHeight
import ani.dantotsu.media.roundCorners
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.basicMarquee
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.saveable.rememberSaveable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.foundation.clickable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.alpha
import ani.dantotsu.R
import ani.dantotsu.ui.tv.rememberTvEditState
import ani.dantotsu.ui.tv.tvClickToEdit
import ani.dantotsu.ui.theme.PoppinsFamily
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.SideEffect
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import ani.dantotsu.BottomSheetDialogFragment
import ani.dantotsu.loadImage
import ani.dantotsu.ui.theme.DantotsuTheme
import com.google.android.material.bottomsheet.BottomSheetBehavior

/** A bottom sheet fragment whose content is Compose. Subclasses only write [Content]. */
abstract class ComposeBottomSheetFragment : BottomSheetDialogFragment() {

    /**
     * Over the immersive readers the status bar hiding made Material slide the sheet in from the top of
     * the screen. Sheets without a text field can turn that keyboard/insets animation off.
     */
    protected open val opensOverImmersiveScreen: Boolean get() = false

    private var sheetGuardAttached = false
    private val gestureState = SheetGestureState()

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        if (opensOverImmersiveScreen) {
            // the behaviour installs the callback during the first layout, so remove it after that
            sheet.doOnLayout { ViewCompat.setWindowInsetsAnimationCallback(it, null) }
        }
        val behavior = runCatching { BottomSheetBehavior.from(sheet) }.getOrNull() ?: return
        val density = resources.displayMetrics.density
        behavior.significantVelocityThreshold = (600f * density).toInt().coerceAtLeast(1400)
        behavior.hideFriction = 0.05f
        if (!sheetGuardAttached) {
            sheetGuardAttached = true
            behavior.addBottomSheetCallback(SheetDismissThresholdCallback(behavior, density))
        }
    }

    override fun onDestroyView() {
        sheetGuardAttached = false
        super.onDestroyView()
    }

    /** The sheet in Compose. Sheets built from views override [onCreateView] instead. */
    @Composable
    open fun Content() {}

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val handleZonePx = (64f * resources.displayMetrics.density).toInt()
        val composeView = ComposeView(ctx).apply {
            // Keep ComposeView itself non-nested-scrolling so BottomSheetBehavior.findScrollingChild
            // binds directly to the inner AndroidComposeView that NestedScrollInteropConnection uses.
            isNestedScrollingEnabled = false
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                DantotsuTheme {
                    val hostView = LocalView.current
                    SideEffect { hostView.isNestedScrollingEnabled = true }
                    val interop = rememberNestedScrollInteropConnection(hostView)
                    val density = LocalDensity.current
                    val pullDeadZonePx = with(density) { 40.dp.toPx() }
                    val bridge = remember(interop, pullDeadZonePx) {
                        SheetNestedScrollBridge(
                            interop = interop,
                            gestureState = gestureState,
                            pullDeadZonePx = pullDeadZonePx,
                            isSheetExpanded = {
                                val sheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                                val state = sheet?.let { runCatching { BottomSheetBehavior.from(it).state }.getOrNull() }
                                state == null || state == BottomSheetBehavior.STATE_EXPANDED
                            },
                        )
                    }
                    Box(Modifier.fillMaxWidth().nestedScroll(bridge)) {
                        this@ComposeBottomSheetFragment.Content()
                    }
                }
            }
        }
        return SheetTouchHost(
            context = ctx,
            handleZonePx = handleZonePx,
            gestureState = gestureState,
            getSheetView = { dialog?.findViewById(com.google.android.material.R.id.design_bottom_sheet) },
            onDismiss = { dismissAllowingStateLoss() },
        ).apply {
            addView(
                composeView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }
}

private class SheetGestureState {
    var scrolledContentInGesture: Boolean = false
    var pullDownDeadZonePx: Float = 0f
    var draggedSheetPx: Float = 0f
    var forwardedToInterop: Boolean = false

    fun reset() {
        scrolledContentInGesture = false
        pullDownDeadZonePx = 0f
        draggedSheetPx = 0f
        forwardedToInterop = false
    }
}

/**
 * Prevents BottomSheetBehavior's ViewDragHelper from intercepting upward scrolls inside the sheet body,
 * while making the top handle/header bar smoothly draggable with a deliberate dismiss threshold
 * (since AndroidComposeView covers the entire sheet and otherwise stops BottomSheetBehavior from
 * dragging the header directly).
 */
private class SheetTouchHost(
    context: Context,
    private val handleZonePx: Int,
    private val gestureState: SheetGestureState,
    private val getSheetView: () -> View?,
    private val onDismiss: () -> Unit,
) : FrameLayout(context) {
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private val density = context.resources.displayMetrics.density
    private var inHeader = false
    private var draggingHeader = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawY = 0f
    private var lastEventTimeMs = 0L
    private var velocityY = 0f

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureState.reset()
                inHeader = ev.y <= handleZonePx
                draggingHeader = false
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawY = ev.rawY
                lastEventTimeMs = ev.eventTime
                velocityY = 0f
                if (!inHeader) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else {
                    super.dispatchTouchEvent(ev)
                    // Keep receiving ACTION_MOVE/ACTION_UP even when dragging empty header/pill space.
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (inHeader) {
                    val dy = ev.rawY - downRawY
                    val dx = ev.rawX - downRawX
                    if (!draggingHeader && dy > touchSlop && dy > kotlin.math.abs(dx)) {
                        draggingHeader = true
                        // Cancel any pending button press in the header so dragging doesn't click it.
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (draggingHeader) {
                        val dtSec = (ev.eventTime - lastEventTimeMs) / 1000f
                        if (dtSec > 0.004f) {
                            velocityY = (ev.rawY - lastRawY) / dtSec
                        }
                        lastRawY = ev.rawY
                        lastEventTimeMs = ev.eventTime
                        getSheetView()?.translationY = dy.coerceAtLeast(0f)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingHeader) {
                    draggingHeader = false
                    inHeader = false
                    val sheet = getSheetView()
                    if (sheet != null) {
                        val draggedPx = sheet.translationY.coerceAtLeast(0f)
                        val minDismissPx = (sheet.height * 0.28f).coerceIn(72f * density, 220f * density)
                        val fastFling = ev.actionMasked == MotionEvent.ACTION_UP &&
                            velocityY > 1500f * density && draggedPx > 48f * density
                        if (ev.actionMasked == MotionEvent.ACTION_UP && (draggedPx >= minDismissPx || fastFling)) {
                            sheet.animate()
                                .translationY(sheet.height.toFloat())
                                .setDuration(180L)
                                .withEndAction { onDismiss() }
                                .start()
                        } else {
                            sheet.animate().translationY(0f).setDuration(180L).start()
                        }
                    }
                    return true
                }
                inHeader = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}

/**
 * Gives Compose scrollables (LazyColumn / verticalScroll) first priority on downward finger swipes
 * (scrolling UP), and only forwards pull-to-dismiss to BottomSheetBehavior after a fresh drag starts
 * at the very top of the list and clears [pullDeadZonePx].
 */
private class SheetNestedScrollBridge(
    private val interop: NestedScrollConnection,
    private val gestureState: SheetGestureState,
    private val pullDeadZonePx: Float,
    private val isSheetExpanded: () -> Boolean,
) : NestedScrollConnection {

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        if (available.y < 0f) {
            // Finger moving UP: return sheet toward expanded if we pulled it down or it isn't expanded yet.
            if (gestureState.draggedSheetPx > 0f || !isSheetExpanded()) {
                gestureState.forwardedToInterop = true
                val consumed = interop.onPreScroll(available, source)
                gestureState.draggedSheetPx = (gestureState.draggedSheetPx + available.y).coerceAtLeast(0f)
                return consumed
            }
        }
        // Finger moving DOWN (available.y > 0f): never let BottomSheetBehavior steal upward list scrolling.
        return Offset.Zero
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        if (kotlin.math.abs(consumed.y) > 0.5f) {
            gestureState.scrolledContentInGesture = true
            return Offset.Zero
        }
        // Only start dragging the sheet down on a fresh pull at the very top past the dead-zone.
        if (!gestureState.scrolledContentInGesture && available.y > 0f) {
            val prev = gestureState.pullDownDeadZonePx
            val next = prev + available.y
            gestureState.pullDownDeadZonePx = next
            if (next > pullDeadZonePx) {
                val excessY = if (prev >= pullDeadZonePx) available.y else (next - pullDeadZonePx)
                gestureState.forwardedToInterop = true
                gestureState.draggedSheetPx += excessY
                return interop.onPreScroll(Offset(0f, excessY), source)
            }
        }
        return Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (gestureState.draggedSheetPx <= 0f) return Velocity.Zero
        return interop.onPreFling(available)
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (!gestureState.forwardedToInterop) return Velocity.Zero
        gestureState.forwardedToInterop = false
        return interop.onPostFling(consumed, available)
    }
}

/**
 * Enforces a deliberate downward drag/fling closing threshold even when `skipCollapsed = true`
 * (Material's BottomSheetBehavior.shouldHide unconditionally returns true when skipCollapsed is set).
 */
private class SheetDismissThresholdCallback(
    private val behavior: BottomSheetBehavior<View>,
    private val density: Float,
) : BottomSheetBehavior.BottomSheetCallback() {

    private var lastStableState: Int = BottomSheetBehavior.STATE_EXPANDED
    private var wasDragging: Boolean = false
    private var dragStartTop: Int = 0
    private var lastTop: Int = 0
    private var lastTopTimeNs: Long = 0L
    private var lastVelocityPxPerSec: Float = 0f

    override fun onStateChanged(bottomSheet: View, newState: Int) {
        when (newState) {
            BottomSheetBehavior.STATE_DRAGGING -> {
                wasDragging = true
                dragStartTop = bottomSheet.top
                lastTop = bottomSheet.top
                lastTopTimeNs = System.nanoTime()
                lastVelocityPxPerSec = 0f
            }
            BottomSheetBehavior.STATE_SETTLING -> {
                if (wasDragging) {
                    wasDragging = false
                    val draggedDownPx = (bottomSheet.top - dragStartTop).coerceAtLeast(0)
                    val minDismissPx = (bottomSheet.height * 0.32f).coerceIn(72f * density, 220f * density)
                    val fastDownwardFling = lastVelocityPxPerSec > 1800f * density && draggedDownPx > 48f * density
                    if (draggedDownPx > 0 && draggedDownPx < minDismissPx && !fastDownwardFling) {
                        behavior.state = lastStableState
                    }
                }
            }
            BottomSheetBehavior.STATE_EXPANDED,
            BottomSheetBehavior.STATE_COLLAPSED,
            BottomSheetBehavior.STATE_HALF_EXPANDED -> {
                lastStableState = newState
                wasDragging = false
            }
            BottomSheetBehavior.STATE_HIDDEN -> {
                wasDragging = false
            }
        }
    }

    override fun onSlide(bottomSheet: View, slideOffset: Float) {
        if (!wasDragging) return
        val now = System.nanoTime()
        val dtSec = (now - lastTopTimeNs) / 1_000_000_000f
        val curTop = bottomSheet.top
        if (dtSec > 0.004f) {
            lastVelocityPxPerSec = (curTop - lastTop) / dtSec
            lastTop = curTop
            lastTopTimeNs = now
        }
    }
}

/** Compose content to place inside a sheet that is otherwise built from views. */
fun Context.sheetCompose(content: @Composable () -> Unit) = ComposeView(this).apply {
    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
    setContent { DantotsuTheme { content() } }
}

/**
 * A scrolling sheet body built the way the XML sheets were. A bottom sheet only shares drags with a
 * view scroller: with a Compose `verticalScroll` inside it, scrolling back drags the whole sheet.
 */
fun Context.sheetScroller(content: @Composable () -> Unit) = NestedScrollView(this).apply {
    isFillViewport = true
    overScrollMode = View.OVER_SCROLL_NEVER
    addView(sheetCompose(content))
}

/** The sheet surface (rounded top, theme surface) with the accent drag handle on top. */
@Composable
fun SheetSurface(handle: Boolean = true, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
            .background(MaterialTheme.colorScheme.surface),
    ) {
        if (handle) {
            Box(
                Modifier
                    .padding(top = 14.dp)
                    .align(Alignment.CenterHorizontally)
                    .size(width = 32.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
        content()
    }
}

/** The background androidx CardView gave itself; the old cards that set no colour used it. */
@Composable
fun cardViewColor(): Color = if (MaterialTheme.colorScheme.background.luminance() > 0.5f) Color.White else Color(0xFF424242)

/** A remote or local image loaded with the app's Glide setup (headers, proxy URL, caching). */
@Composable
fun NetworkImage(
    url: String?, modifier: Modifier = Modifier, scaleType: ImageView.ScaleType = ImageView.ScaleType.CENTER_CROP,
    size: Int = 0,
) {
    AndroidView(
        factory = { ctx -> ImageView(ctx).apply { this.scaleType = scaleType } },
        update = { it.loadImage(url, size) },
        // Compose does not clip embedded views, so a centre-cropped image would paint past its box
        modifier = modifier.clipToBounds(),
    )
}

/**
 * The app's outlined input: 16dp corners, a leading icon, the label as hint, Poppins bold text; the
 * outline is the primary container colour and turns primary when focused. [password] adds the reveal toggle.
 */
@Composable
fun LabeledField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    icon: Int? = null,
    enabled: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    error: String? = null,
    imeAction: androidx.compose.ui.text.input.ImeAction = androidx.compose.ui.text.input.ImeAction.Default,
    onImeAction: (() -> Unit)? = null,
) {
    var revealed by rememberSaveable { mutableStateOf(false) }
    // on TV the field stays read-only while focus passes it, so the keyboard opens only on OK or a click
    val tvEdit = rememberTvEditState()
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        readOnly = tvEdit.readOnly,
        singleLine = true,
        label = { Text(label, style = TextStyle(fontFamily = PoppinsFamily)) },
        leadingIcon = icon?.let { { Icon(painterResource(it), contentDescription = null) } },
        trailingIcon = if (password) {
            {
                Icon(
                    painterResource(R.drawable.ic_round_remove_red_eye_24),
                    contentDescription = null,
                    modifier = Modifier.clickable(enabled = enabled) { revealed = !revealed },
                )
            }
        } else null,
        visualTransformation = if (password && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(
            keyboardType = if (password) KeyboardType.Password else keyboardType,
            imeAction = imeAction,
        ),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onAny = {
            // a TV keyboard covers the screen: close it so the buttons under the field can be reached
            if (tvEdit.isTv) {
                tvEdit.deactivate()
                keyboard?.hide()
            }
            onImeAction?.invoke()
        }),
        textStyle = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 14.sp),
        shape = RoundedCornerShape(16.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = MaterialTheme.colorScheme.primary,
            unfocusedBorderColor = MaterialTheme.colorScheme.primaryContainer,
            disabledBorderColor = MaterialTheme.colorScheme.primaryContainer,
        ),
        modifier = modifier.heightIn(min = 56.dp).alpha(if (enabled) 1f else 0.5f).tvClickToEdit(tvEdit),
    )
}

/** The outlined 56dp action button with 16dp corners used at the bottom of the app's input sheets. */
@Composable
fun OutlinedActionButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primaryContainer),
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp),
    ) {
        Text(text, style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 16.sp))
    }
}

/** One dropdown entry as `item_dropdown` styled it: Poppins bold, secondary text colour, one marquee line. */
@Composable
fun DropdownLabel(text: String) {
    androidx.compose.material3.Text(
        text, maxLines = 1, softWrap = false,
        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        fontFamily = ani.dantotsu.ui.theme.PoppinsFamily,
        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
        // item_dropdown rows were 56dp tall
        modifier = Modifier.heightIn(min = 56.dp).wrapContentHeight().basicMarquee(iterations = Int.MAX_VALUE),
    )
}

/**
 * A [NetworkImage] that can be carried into the next screen by a shared-element transition: the view
 * has a [transitionName], rounds itself (see [roundCorners]) and reports itself through [onView].
 */
@Composable
fun TransitionImage(url: String?, transitionName: String, modifier: Modifier = Modifier, onView: (ImageView) -> Unit = {}) {
    AndroidView(
        factory = { ctx ->
            ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                this.transitionName = transitionName
                roundCorners(16f)
                onView(this)
            }
        },
        update = { view ->
            // the transition hides its source view; a reused one must not stay blank
            view.visibility = android.view.View.VISIBLE
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) view.transitionAlpha = 1f
            view.loadImage(url)
        },
        modifier = modifier.clipToBounds(),
    )
}

/** Starts [intent], sharing [image] with the next screen when there is one. */
fun startWithSharedImage(context: android.content.Context, intent: android.content.Intent, image: ImageView?) {
    val activity = context as? android.app.Activity
    val options = if (activity != null && image != null) {
        androidx.core.app.ActivityOptionsCompat
            .makeSceneTransitionAnimation(activity, image, image.transitionName).toBundle()
    } else null
    context.startActivity(intent, options)
}

/** The 1dp line the XML layouts drew with `?android:attr/listDivider`, much fainter than a Material divider. */
@Composable
fun ListDivider(modifier: Modifier = Modifier) {
    AndroidView(
        factory = { ctx ->
            android.view.View(ctx).apply {
                val attrs = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.listDivider))
                background = attrs.getDrawable(0)
                attrs.recycle()
            }
        },
        modifier = modifier.fillMaxWidth().height(1.dp),
    )
}
