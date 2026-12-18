package com.example.carwithin

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.carwithin.ui.theme.NiuColors

private val ControlBackdrop = NiuColors.Ink
private val ControlAccentText = NiuColors.HeroBrandText
private val ControlSecondaryText = NiuColors.HeroMuted
private val ControlMutedSurface = Color(0xFF182634)

@Composable
internal fun NiuControl(
    service: ProjectionService,
    state: ProjectionState,
    host: LocalCarLifeHost?,
    onOpenHost: () -> Unit,
    onStandby: () -> Unit,
    onEnd: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val preferences = remember(context) {
        context.getSharedPreferences("niu_control", Context.MODE_PRIVATE)
    }
    var landscape by remember { mutableStateOf(preferences.getBoolean("landscape", true)) }
    var fullscreen by remember { mutableStateOf(false) }
    // Digital zoom: enlarge the preview surface (content scales up) and pan with two fingers.
    var zoom by remember { mutableStateOf(1f) }
    var panX by remember { mutableStateOf(0f) }
    var panY by remember { mutableStateOf(0f) }
    var showPhoneInputHelp by remember { mutableStateOf(false) }
    val density = LocalDensity.current.density
    val controller = remember(activity) {
        activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
    }

    BackHandler {
        if (fullscreen) fullscreen = false else onBack()
    }

    if (showPhoneInputHelp) {
        AlertDialog(
            onDismissRequest = { showPhoneInputHelp = false },
            title = { Text("在手机上输入") },
            text = {
                Text("将切到手机上的 ${host?.title ?: "车联组件"}：请用手机键盘正常打字，仪表会继续同步画面。\n\n输完按系统返回键，回到这里继续投屏。")
            },
            confirmButton = {
                TextButton(onClick = { showPhoneInputHelp = false; onOpenHost() }) { Text("去输入") }
            },
            dismissButton = {
                TextButton(onClick = { showPhoneInputHelp = false }) { Text("取消") }
            },
        )
    }

    DisposableEffect(activity, controller) {
        val previousOrientation = activity?.requestedOrientation
        val previousBehavior = controller?.systemBarsBehavior
        val lightStatus = controller?.isAppearanceLightStatusBars
        val lightNavigation = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        onDispose {
            if (previousBehavior != null) controller?.systemBarsBehavior = previousBehavior
            if (lightStatus != null) controller?.isAppearanceLightStatusBars = lightStatus
            if (lightNavigation != null) controller?.isAppearanceLightNavigationBars = lightNavigation
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (previousOrientation != null) activity?.requestedOrientation = previousOrientation
        }
    }

    LaunchedEffect(activity, landscape) {
        activity?.requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    DisposableEffect(controller, fullscreen) {
        val behavior = controller?.systemBarsBehavior
        if (fullscreen) {
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (behavior != null) controller?.systemBarsBehavior = behavior
        }
    }

    val ready = state.carLifeRunning && state.pictureReady && !state.exiting
    Surface(Modifier.fillMaxSize(), color = ControlBackdrop) {
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .then(if (fullscreen) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing)),
        ) {
            val compact = maxWidth > maxHeight || maxHeight < 480.dp
            val singleBar = compact && maxWidth >= 680.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val status = when {
                state.exiting -> "正在退出投屏"
                ready -> "CarLife · 单指点击或拖动"
                state.carLifeRunning -> "等待 CarLife 画面"
                else -> "CarLife 未运行"
            }
            val textColors = ButtonDefaults.textButtonColors(contentColor = ControlAccentText)
            Column(
                Modifier.fillMaxSize().padding(
                    horizontal = if (fullscreen) 0.dp else 12.dp,
                    vertical = if (fullscreen || compact) 0.dp else 8.dp,
                ),
                verticalArrangement = if (fullscreen || compact) Arrangement.Top else Arrangement.spacedBy(8.dp),
            ) {
                if (!fullscreen) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "返回投屏页",
                                tint = ControlAccentText,
                            )
                        }
                        if (!compact || host == null || singleBar) {
                            Text(
                                text = if (compact) status else "CarLife",
                                modifier = Modifier.weight(1f).padding(start = 4.dp),
                                style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (compact && host != null) {
                            TextButton(
                                onClick = { showPhoneInputHelp = true },
                                enabled = !state.exiting,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                colors = textColors,
                            ) {
                                Text("在手机上输入", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        TextButton(
                            onClick = {
                                landscape = !landscape
                                preferences.edit().putBoolean("landscape", landscape).apply()
                            },
                            modifier = Modifier.heightIn(min = 48.dp).semantics {
                                contentDescription = if (landscape) "切换为竖屏布局" else "切换为横屏布局"
                            },
                            colors = textColors,
                        ) {
                            Text(if (landscape) "竖屏" else "横屏", maxLines = 1)
                        }
                        TextButton(
                            onClick = { fullscreen = true },
                            modifier = Modifier.heightIn(min = 48.dp),
                            colors = textColors,
                        ) {
                            Text("全屏", maxLines = 1)
                        }
                        if (singleBar) {
                            TextButton(onClick = onStandby, enabled = !state.exiting, colors = textColors) {
                                Text("回到待机")
                            }
                            TextButton(
                                onClick = onEnd,
                                enabled = !state.exiting,
                                colors = ButtonDefaults.textButtonColors(contentColor = NiuColors.DarkError),
                            ) {
                                Text("结束投屏")
                            }
                        }
                    }
                    if (!compact) {
                        Text(
                            if (ready) "手机画面已就绪 · 单指点击或拖动，地图缩放请用 +/−" else status,
                            modifier = Modifier.padding(horizontal = 12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = ControlSecondaryText,
                        )
                    }
                }

                BoxWithConstraints(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    val aspectRatio = (state.width.toFloat() / state.height.coerceAtLeast(1))
                        .coerceIn(0.5f, 2.5f)
                    val frameWidth = minOf(maxWidth, maxHeight * aspectRatio)
                    val frameHeight = frameWidth / aspectRatio
                    val zoomedW = frameWidth * zoom
                    val zoomedH = frameHeight * zoom
                    val maxPanX = ((zoomedW - frameWidth) / 2f).value.coerceAtLeast(0f)
                    val maxPanY = ((zoomedH - frameHeight) / 2f).value.coerceAtLeast(0f)
                    val clampedPanX = panX.coerceIn(-maxPanX, maxPanX)
                    val clampedPanY = panY.coerceIn(-maxPanY, maxPanY)
                    Box(
                        Modifier.size(frameWidth, frameHeight)
                            .then(if (fullscreen) Modifier else Modifier.clip(RoundedCornerShape(12.dp)))
                            .background(Color.Black),
                    ) {
                        Box(
                            Modifier.size(zoomedW, zoomedH)
                                .offset(x = clampedPanX.dp, y = clampedPanY.dp),
                        ) {
                            AndroidView(
                                factory = {
                                    NiuControlPreviewView(it, service) { dxPx, dyPx ->
                                        panX += dxPx / density
                                        panY += dyPx / density
                                    }
                                },
                                update = { it.isEnabled = ready },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    if (ready) {
                        Row(
                            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = { zoom = (zoom - 0.5f).coerceAtLeast(1f) },
                                colors = ButtonDefaults.textButtonColors(contentColor = ControlAccentText),
                            ) { Text("－") }
                            Text("${(zoom * 100).toInt()}%", color = Color.White,
                                style = MaterialTheme.typography.labelMedium)
                            TextButton(
                                onClick = { zoom = (zoom + 0.5f).coerceAtMost(3f) },
                                colors = ButtonDefaults.textButtonColors(contentColor = ControlAccentText),
                            ) { Text("＋") }
                            TextButton(
                                onClick = { zoom = 1f; panX = 0f; panY = 0f },
                                colors = ButtonDefaults.textButtonColors(contentColor = ControlAccentText),
                            ) { Text("重置") }
                            Text("双指拖动平移", color = ControlSecondaryText,
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    if (!ready) {
                        Column(
                            modifier = Modifier.fillMaxSize().background(ControlBackdrop).padding(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = status,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = if (host == null) {
                                    "请返回投屏页，选择已安装的车联组件。"
                                } else {
                                    "在 ${host.title} 完成无线连接后，画面会显示在这里。"
                                },
                                modifier = Modifier.padding(top = 8.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = ControlAccentText,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }

                if (!fullscreen && !singleBar) {
                    if (!compact && host != null) {
                        OutlinedButton(
                            onClick = onOpenHost,
                            enabled = !state.exiting,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ControlAccentText),
                        ) {
                            Text("打开 ${host.title}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { showPhoneInputHelp = true },
                            enabled = !state.exiting && ready,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ControlAccentText),
                        ) {
                            Text("在手机上输入（用手机键盘）")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = onStandby,
                            enabled = !state.exiting,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ControlAccentText),
                        ) {
                            Text("回到待机")
                        }
                        OutlinedButton(
                            onClick = onEnd,
                            enabled = !state.exiting,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = NiuColors.DarkError),
                        ) {
                            Text("结束投屏")
                        }
                    }
                }
            }

            if (fullscreen) {
                IconButton(
                    onClick = { fullscreen = false },
                    modifier = Modifier.align(Alignment.TopEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(12.dp).size(48.dp)
                        .background(ControlMutedSurface.copy(alpha = 0.78f), RoundedCornerShape(12.dp)),
                ) {
                    Icon(Icons.Outlined.Close, contentDescription = "退出全屏", tint = Color.White)
                }
            }
        }
    }
}

private class NiuControlPreviewView(
    context: Context,
    private val service: ProjectionService,
    private val onPan: ((Float, Float) -> Unit)? = null,
) : SurfaceView(context), SurfaceHolder.Callback {
    private var downSent = false
    private var panning = false
    private var lastPanX = 0f
    private var lastPanY = 0f

    init {
        holder.addCallback(this)
        contentDescription = "CarLife 画面与触控区域"
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        service.attachPreview(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        if (Build.VERSION.SDK_INT >= 29 && width > 0 && height > 0) {
            systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        downSent = false
        service.detachPreview(holder.surface)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !service.state.value.pictureReady) {
            downSent = false
            return true
        }
        if (width <= 0 || height <= 0) return false
        // Two-finger drag pans the enlarged preview; one finger keeps controlling CarLife.
        if (event.pointerCount >= 2 && onPan != null) {
            downSent = false
            val cx = (event.getX(0) + event.getX(1)) / 2f
            val cy = (event.getY(0) + event.getY(1)) / 2f
            if (panning) onPan.invoke(cx - lastPanX, cy - lastPanY)
            panning = true
            lastPanX = cx
            lastPanY = cy
            if (event.actionMasked == MotionEvent.ACTION_POINTER_UP ||
                event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                panning = false
            }
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            panning = false
            return true
        }
        val x = (event.x / width).coerceIn(0f, 1f)
        val y = (event.y / height).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                downSent = service.touch(MotionEvent.ACTION_DOWN, x, y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (downSent) service.touch(MotionEvent.ACTION_MOVE, x, y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (downSent) service.touch(MotionEvent.ACTION_UP, x, y)
                downSent = false
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (downSent) service.touch(MotionEvent.ACTION_UP, x, y)
                downSent = false
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
