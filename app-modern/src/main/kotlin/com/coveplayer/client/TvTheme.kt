package com.coveplayer.client

import android.graphics.BlurMaskFilter
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.coveplayer.core.Video
import com.coveplayer.tv.R

internal object TvColors {
    val Background = Color(TvDesign.BACKGROUND)
    val BackgroundRaised = Color(TvDesign.BACKGROUND_RAISED)
    val Surface = Color(TvDesign.SURFACE)
    val SurfaceGlass = Color(TvDesign.SURFACE_GLASS)
    val SurfaceRaised = Color(TvDesign.SURFACE_RAISED)
    val SurfaceSelected = Color(TvDesign.SURFACE_SELECTED)
    val Overlay = Color(TvDesign.OVERLAY)
    val OverlayElevated = Color(TvDesign.OVERLAY_ELEVATED)
    val ScrimStrong = Color(TvDesign.SCRIM_STRONG)
    val ScrimMid = Color(TvDesign.SCRIM_MID)
    val ScrimSoft = Color(TvDesign.SCRIM_SOFT)
    val ProgressTrack = Color(TvDesign.PROGRESS_TRACK)
    val ProgressBuffer = Color(TvDesign.PROGRESS_BUFFER)
    val Outline = Color(TvDesign.OUTLINE)
    val OutlineSubtle = Color(TvDesign.OUTLINE_SUBTLE)
    val OutlineFocused = Color(TvDesign.OUTLINE_FOCUSED)
    val FocusSurface = Color(TvDesign.FOCUS_SURFACE)
    val OnFocus = Color(TvDesign.ON_FOCUS)
    val Primary = Color(TvDesign.PRIMARY)
    val PrimaryStrong = Color(TvDesign.PRIMARY_STRONG)
    val PrimaryTint = Color(TvDesign.PRIMARY_TINT)
    val OnPrimary = Color(TvDesign.ON_PRIMARY)
    val Text = Color(TvDesign.TEXT)
    val TextSecondary = Color(TvDesign.TEXT_SECONDARY)
    val TextMuted = Color(TvDesign.TEXT_MUTED)
    val Danger = Color(TvDesign.DANGER)
    val DangerSurface = Color(TvDesign.DANGER_SURFACE)
    val DangerSurfaceFocused = Color(TvDesign.DANGER_SURFACE_FOCUSED)
    val DangerOutline = Color(TvDesign.DANGER_OUTLINE)
    val OnDanger = Color(TvDesign.ON_DANGER)
    val Favorite = Color(TvDesign.FAVORITE)
    val Warning = Color(TvDesign.WARNING)
    val Success = Color(TvDesign.SUCCESS)
}

internal object TvShapes {
    val Xs = RoundedCornerShape(TvDesign.RADIUS_XS.dp)
    val Sm = RoundedCornerShape(TvDesign.RADIUS_SM.dp)
    val Md = RoundedCornerShape(TvDesign.RADIUS_MD.dp)
    val Lg = RoundedCornerShape(TvDesign.RADIUS_LG.dp)
    val Xl = RoundedCornerShape(TvDesign.RADIUS_XL.dp)
    val Pill = RoundedCornerShape(50)
}

internal enum class TvButtonVariant { Primary, Secondary, Ghost, Danger }

/** 轻量内存缓存：提取海报暗色氛围背景 + 鲜艳边缘光晕色，最多保留 64 条。 */
internal object TvAmbientCache {
    private val cache = object : LinkedHashMap<String, Color>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Color>?) = size > 64
    }
    private val glowCache = object : LinkedHashMap<String, Color>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Color>?) = size > 64
    }

    @Synchronized
    fun get(key: String): Color? = cache[key]

    @Synchronized
    fun put(key: String, color: Color) {
        cache[key] = color
    }

    @Synchronized
    fun getGlow(key: String): Color? = glowCache[key]

    @Synchronized
    fun putGlow(key: String, color: Color) {
        glowCache[key] = color
    }

    fun sampleRawColor(bitmap: android.graphics.Bitmap): Color {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return Color(0xFF9E9EA8)
        var sample = Color(bitmap.getPixel(w / 2, h / 3))
        var count = 1
        val xs = intArrayOf(w / 5, w / 2, w * 4 / 5)
        val ys = intArrayOf(h / 4, h / 2, h * 3 / 4)
        for (x in xs) for (y in ys) {
            val c = Color(bitmap.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1)))
            count++
            sample = lerp(sample, c, 1f / count)
        }
        return sample
    }

    fun sampleBitmap(bitmap: android.graphics.Bitmap, base: Color = TvColors.Background, mix: Float = 0.24f): Color {
        return lerp(base, sampleRawColor(bitmap), mix)
    }

    fun sampleGlow(bitmap: android.graphics.Bitmap): Color {
        val raw = sampleRawColor(bitmap)
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(raw.toArgb(), hsv)
        if (hsv[1] < 0.14f) {
            // 极低饱和度黑白海报使用柔和冷银白光晕
            return Color(0xFFD8DAE6)
        }
        hsv[1] = hsv[1].coerceIn(0.45f, 0.88f)
        hsv[2] = hsv[2].coerceIn(0.55f, 0.92f)
        return Color(android.graphics.Color.HSVToColor(hsv))
    }
}

/**
 * CapyPlayer TV 风格多色边缘氛围背光：
 * 在 API 31+ 上使用 layout 扩展出的 30dp 透明画布包裹模糊源图，避免 RenderNode 把高斯模糊裁成硬直角矩形。
 */
@Composable
internal fun TvArtworkAura(
    model: Any?,
    loader: ImageLoader,
    glowAlpha: Float,
    cornerRadius: Dp = TvDesign.RADIUS_MD.dp,
    modifier: Modifier = Modifier
) {
    if (Build.VERSION.SDK_INT < 31 || model == null || glowAlpha <= 0.01f) return
    val bleed = 30.dp
    val saturationBoost = remember {
        ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(1.38f) })
    }
    Box(
        modifier
            .layout { measurable, constraints ->
                val bleedPx = bleed.roundToPx()
                val w = constraints.maxWidth
                val h = constraints.maxHeight
                val expanded = Constraints.fixed(w + bleedPx * 2, h + bleedPx * 2)
                val placeable = measurable.measure(expanded)
                layout(w, h) {
                    placeable.placeRelative(-bleedPx, -bleedPx)
                }
            }
            .graphicsLayer {
                alpha = glowAlpha * 0.90f
                clip = false
            }
            .blur(18.dp, BlurredEdgeTreatment.Unbounded)
            .padding(bleed)
    ) {
        AsyncImage(
            model = model,
            contentDescription = null,
            imageLoader = loader,
            contentScale = ContentScale.Crop,
            colorFilter = saturationBoost,
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(cornerRadius))
        )
    }
}

/** 连续高斯模糊柔和外发光（无阶梯圆环），API 28+ 用 BlurMaskFilter，旧版用单层柔和径向渐变。 */
@Composable
internal fun Modifier.tvCardGlow(
    focused: Boolean,
    color: Color,
    cornerRadius: Dp = TvDesign.RADIUS_MD.dp
): Modifier {
    val intensity by animateFloatAsState(
        if (focused) 1f else 0f,
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "card-glow-alpha"
    )
    if (intensity <= 0.01f) return this
    return this.drawBehind {
        if (Build.VERSION.SDK_INT >= 28) {
            val blurPx = 18.dp.toPx()
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color.copy(alpha = 0.58f * intensity).toArgb()
                maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
            }
            val pad = 3.dp.toPx()
            val radius = cornerRadius.toPx()
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRoundRect(
                    -pad, -pad, size.width + pad, size.height + pad,
                    radius, radius, paint
                )
            }
        } else {
            val expand = 18.dp.toPx()
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(color.copy(alpha = 0.44f * intensity), Color.Transparent),
                    center = Offset(size.width / 2f, size.height / 2f),
                    radius = maxOf(size.width, size.height) * 0.65f + expand
                ),
                topLeft = Offset(-expand, -expand),
                size = androidx.compose.ui.geometry.Size(size.width + expand * 2f, size.height + expand * 2f)
            )
        }
    }
}

/** 统一以 960×540dp 为画布基准，保证 720p / 1080p / 4K 电视上布局与字号比例一致。 */
@Composable
internal fun TvViewport(
    modifier: Modifier = Modifier,
    backdrop: Brush? = null,
    content: @Composable BoxWithConstraintsScope.() -> Unit
) {
    val baseBg = if (backdrop != null) modifier.fillMaxSize().background(backdrop)
    else modifier.fillMaxSize().background(TvColors.Background)
    BoxWithConstraints(baseBg) {
        val scale = minOf(constraints.maxWidth / 960f, constraints.maxHeight / 540f).coerceAtLeast(0.5f)
        val density = Density(scale, LocalDensity.current.fontScale)
        CompositionLocalProvider(LocalDensity provides density) {
            content()
        }
    }
}

// 遥控器的按下和抬起由同一处处理，避免长按打开菜单后又触发短按。
@Composable
internal fun Modifier.cardMenu(onClick: () -> Unit, open: () -> Unit): Modifier {
    var pressed by remember { mutableStateOf(false) }
    return onFocusChanged { if (!it.isFocused) pressed = false }
        .onPreviewKeyEvent { event ->
            val native = event.nativeKeyEvent
            when (event.key) {
                Key.Menu -> if (event.type == KeyEventType.KeyDown && native.repeatCount == 0) open()
                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                    val held = native.isLongPress ||
                        native.eventTime - native.downTime >= android.view.ViewConfiguration.getLongPressTimeout()
                    if (event.type == KeyEventType.KeyDown && native.repeatCount == 0) pressed = true
                    if (pressed && (held || event.type == KeyEventType.KeyUp)) {
                        pressed = false
                        if (!native.isCanceled) {
                            if (held) open() else onClick()
                        }
                    }
                }
                else -> return@onPreviewKeyEvent false
            }
            true
        }
        .combinedClickable(interactionSource = null, indication = null, onLongClick = open, onClick = onClick)
}

@Composable
internal fun TvIcon(icon: Int, color: Color, modifier: Modifier, description: String? = null) {
    Image(painterResource(icon), description, modifier, colorFilter = ColorFilter.tint(color))
}

@Composable
internal fun TvButton(
    label: String,
    modifier: Modifier = Modifier,
    icon: Int? = null,
    variant: TvButtonVariant = TvButtonVariant.Secondary,
    selected: Boolean = false,
    compact: Boolean = false,
    click: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        if (focused) TvDesign.FOCUS_SCALE_BUTTON else 1f,
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "tv-button-scale"
    )
    val targetFill = when {
        focused && variant == TvButtonVariant.Danger -> TvColors.DangerSurfaceFocused
        focused -> TvColors.FocusSurface
        variant == TvButtonVariant.Primary -> Color(0xFFEBEBF0)
        variant == TvButtonVariant.Danger -> TvColors.DangerSurface
        selected -> Color(0x30FFFFFF)
        variant == TvButtonVariant.Ghost -> Color.Transparent
        else -> Color(0x24FFFFFF)
    }
    val targetText = when {
        focused && variant == TvButtonVariant.Danger -> TvColors.OnDanger
        focused -> TvColors.OnFocus
        variant == TvButtonVariant.Primary -> TvColors.OnPrimary
        variant == TvButtonVariant.Danger -> TvColors.Danger
        selected -> TvColors.Text
        else -> TvColors.Text
    }
    val targetBorder = when {
        focused && variant == TvButtonVariant.Danger -> TvColors.Danger
        focused -> Color.Transparent
        variant == TvButtonVariant.Danger -> TvColors.DangerOutline
        selected -> Color(0x30FFFFFF)
        else -> Color.Transparent
    }
    val fill by animateColorAsState(targetFill, tween(TvDesign.ANIM_FOCUS_MS), label = "tv-btn-fill")
    val textColor by animateColorAsState(targetText, tween(TvDesign.ANIM_FOCUS_MS), label = "tv-btn-text")
    val borderColor by animateColorAsState(targetBorder, tween(TvDesign.ANIM_FOCUS_MS), label = "tv-btn-border")
    val shape = TvShapes.Pill
    Row(
        modifier
            .scale(scale)
            .heightIn(min = 36.dp)
            .onFocusChanged { focused = it.isFocused }
            .then(if (focused) Modifier.shadow(10.dp, shape, clip = false) else Modifier)
            .clip(shape)
            .background(fill)
            .border(if (focused) 1.5.dp else 0.75.dp, borderColor, shape)
            .clickable(onClick = click)
            .padding(horizontal = if (compact) 11.dp else 16.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Image(
                painterResource(icon),
                if (compact) label else null,
                Modifier.size(17.dp),
                colorFilter = ColorFilter.tint(textColor)
            )
        }
        if (!compact) {
            Text(
                label,
                Modifier.padding(start = if (icon == null) 0.dp else 7.dp),
                color = textColor,
                fontWeight = if (variant == TvButtonVariant.Primary || focused || selected) FontWeight.Bold else FontWeight.Medium,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 磨砂圆形纯图标按钮（用于详情页收藏/已看/选版/更多等克制操作）。 */
@Composable
internal fun TvCircleIconButton(
    icon: Int,
    contentDescription: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    iconTint: Color = TvColors.Text,
    active: Boolean = false,
    click: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        if (focused) 1.07f else 1f,
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "tv-circle-scale"
    )
    val fill by animateColorAsState(
        when {
            focused -> TvColors.FocusSurface
            active -> TvColors.SurfaceSelected
            else -> TvColors.SurfaceGlass
        },
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "tv-circle-fill"
    )
    val borderColor by animateColorAsState(
        when {
            focused -> TvColors.OutlineFocused
            active -> TvColors.Outline
            else -> TvColors.OutlineSubtle
        },
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "tv-circle-border"
    )
    val resolvedTint = when {
        focused && iconTint == TvColors.Text -> TvColors.OnFocus
        else -> iconTint
    }
    Box(
        modifier
            .requiredSize(size)
            .scale(scale)
            .onFocusChanged { focused = it.isFocused }
            .then(if (focused) Modifier.shadow(12.dp, CircleShape, clip = false) else Modifier)
            .clip(CircleShape)
            .background(fill)
            .border(if (focused) 1.5.dp else 0.75.dp, borderColor, CircleShape)
            .clickable(onClick = click),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painterResource(icon),
            contentDescription,
            Modifier.size(size * 0.46f),
            colorFilter = ColorFilter.tint(resolvedTint)
        )
    }
}

/** CapyPlayer 风格精致紧凑双行播放胶囊按钮（内嵌观看进度）。 */
@Composable
internal fun TvProgressPlayButton(
    label: String,
    subtitle: String = "",
    progress: Float = 0f,
    modifier: Modifier = Modifier,
    click: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        if (focused) TvDesign.FOCUS_SCALE_BUTTON else 1f,
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "tv-play-cta-scale"
    )
    val shape = TvShapes.Pill
    val clamped = progress.coerceIn(0f, 1f)
    val showEmbeddedFill = clamped > 0.01f && clamped < 0.99f
    val fg = if (focused) TvColors.OnFocus else Color.White
    val subColor = fg.copy(alpha = if (focused) 0.72f else 0.78f)
    Box(
        modifier
            .height(46.dp)
            .widthIn(min = 144.dp, max = 210.dp)
            .scale(scale)
            .onFocusChanged { focused = it.isFocused }
            .then(if (focused) Modifier.shadow(14.dp, shape, clip = false) else Modifier)
            .clip(shape)
            .background(if (focused) TvColors.FocusSurface else Color(0x68101012))
            .border(
                if (focused) 1.5.dp else 0.75.dp,
                if (focused) TvColors.OutlineFocused else TvColors.Outline,
                shape
            )
            .clickable(onClick = click),
        contentAlignment = Alignment.CenterStart
    ) {
        if (showEmbeddedFill && !focused) {
            Spacer(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(clamped)
                    .background(Color(0x30FFFFFF))
            )
        }
        Row(
            Modifier
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                painterResource(R.drawable.detail_play),
                null,
                Modifier.size(15.dp),
                colorFilter = ColorFilter.tint(fg)
            )
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    label,
                    color = fg,
                    fontSize = 13.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        subtitle,
                        color = subColor,
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (showEmbeddedFill && focused) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .height(3.dp)
                    .clip(TvShapes.Pill)
                    .background(Color(0x28101012))
            ) {
                Spacer(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(clamped)
                        .clip(TvShapes.Pill)
                        .background(Color(0xCC101012))
                )
            }
        }
    }
}

@Composable
internal fun TvMetaChip(label: String, modifier: Modifier = Modifier, accentTone: Boolean = false) {
    Text(
        label,
        modifier
            .clip(TvShapes.Xs)
            .background(if (accentTone) TvColors.SurfaceSelected else TvColors.SurfaceGlass)
            .border(0.75.dp, if (accentTone) TvColors.Outline else TvColors.OutlineSubtle, TvShapes.Xs)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        color = if (accentTone) TvColors.Text else TvColors.TextSecondary,
        fontSize = 11.sp,
        fontWeight = if (accentTone) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
internal fun TvBadge(label: String, modifier: Modifier = Modifier, active: Boolean = false) {
    Text(
        label,
        modifier
            .clip(TvShapes.Xs)
            .background(if (active) TvColors.FocusSurface else Color(0xCC101012))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        color = if (active) TvColors.OnFocus else TvColors.Text,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1
    )
}

@Composable
internal fun TvSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionHint: String? = null,
    onClick: (() -> Unit)? = null
) {
    val clickMod = if (onClick != null) modifier.clickable(interactionSource = null, indication = null, onClick = onClick) else modifier
    Row(clickMod.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = TvColors.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        if (!actionHint.isNullOrEmpty()) {
            Text(actionHint, Modifier.padding(start = 8.dp), color = TvColors.TextMuted, fontSize = 12.sp)
        }
    }
}

/** 现代版无框海报 / 横向续播卡片（CapyPlayer TV 风格）：无外层灰盒，纯白焦点细边 + 柔和氛围背光 + 语义绿勾/红心 + 纯白进度条。 */
@Composable
internal fun TvPosterCard(
    video: Video,
    loader: ImageLoader,
    wide: Boolean,
    focused: Boolean,
    modifier: Modifier = Modifier,
    width: Dp? = null,
    overlayTitle: Boolean = false,
    onAmbientColor: ((Color) -> Unit)? = null
) {
    val context = LocalContext.current
    val scale by animateFloatAsState(
        if (focused) TvDesign.FOCUS_SCALE_CARD else 1f,
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "tv-poster-scale"
    )
    val borderColor by animateColorAsState(
        if (focused) TvColors.OutlineFocused else Color.Transparent,
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "tv-poster-border"
    )
    val shape = TvShapes.Md
    val showProgress = video.durationMs > 0 && video.positionMs > 0
    val title = when {
        wide && video.seriesId != null -> video.seriesName.ifBlank { video.title.substringBefore(" · ") }
        else -> video.title
    }
    val image = if (wide && video.seriesId == null) video.background ?: video.poster else video.poster
    val cardModifier = if (width != null) modifier.width(width) else modifier.fillMaxWidth()
    val aspect = if (wide) 16f / 9f else 2f / 3f
    var glowColor by remember(image) { mutableStateOf(TvAmbientCache.getGlow(image) ?: Color(0xFFD0D2DE)) }
    val reduced = remember(context) { context.reducedMemory() }
    val glowAlpha by animateFloatAsState(
        if (focused && !reduced) 0.56f else 0f,
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "tv-poster-glow"
    )

    LaunchedEffect(focused, image) {
        if (focused && onAmbientColor != null) {
            TvAmbientCache.get(image)?.let { onAmbientColor(it) }
        }
    }

    Column(cardModifier) {
        // 外层不裁剪：API 31+ 直接对同一海报做 Unbounded 高斯模糊实现 CapyPlayer 多色丝滑外发光
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(aspect)
                .scale(scale)
                .then(
                    if (Build.VERSION.SDK_INT < 31) Modifier.tvCardGlow(focused, glowColor, TvDesign.RADIUS_MD.dp)
                    else Modifier
                )
        ) {
            TvArtworkAura(
                model = image,
                loader = loader,
                glowAlpha = glowAlpha,
                cornerRadius = TvDesign.RADIUS_MD.dp,
                modifier = Modifier.matchParentSize()
            )
            Box(
                Modifier
                    .matchParentSize()
                    .clip(shape)
                    .background(TvColors.Surface)
                    .border(if (focused) 1.75.dp else 0.dp, borderColor, shape)
            ) {
                if (image.isNotBlank()) {
                    val request = remember(image) {
                        ImageRequest.Builder(context)
                            .data(image)
                            .size(if (wide) 320 else 220, if (wide) 180 else 330)
                            .allowHardware(false)
                            .build()
                    }
                    AsyncImage(
                        request, null, loader, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                        onSuccess = { result ->
                            val bitmap = (result.result.drawable as? BitmapDrawable)?.bitmap ?: return@AsyncImage
                            if (TvAmbientCache.getGlow(image) != null) return@AsyncImage
                            val sampled = TvAmbientCache.sampleBitmap(bitmap, TvColors.Background, 0.28f)
                            val vivid = TvAmbientCache.sampleGlow(bitmap)
                            TvAmbientCache.put(image, sampled)
                            TvAmbientCache.putGlow(image, vivid)
                            glowColor = vivid
                            if (focused) onAmbientColor?.invoke(sampled)
                        }
                    )
                } else {
                    Text(title, Modifier.align(Alignment.Center).padding(10.dp), color = TvColors.Text, fontSize = 13.sp, maxLines = 3)
                }
            if (overlayTitle) {
                Spacer(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(0.45f to Color.Transparent, 1f to TvColors.ScrimStrong)
                    )
                )
            }
            if (video.favorite || video.played) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(if (video.played && !video.favorite) TvColors.Success else Color(0xCC101012)),
                    contentAlignment = Alignment.Center
                ) {
                    TvIcon(if (video.favorite) R.drawable.nav_favorite else R.drawable.detail_seen,
                        if (video.favorite) TvColors.Favorite else Color.White, Modifier.size(12.dp),
                        if (video.favorite) "已收藏" else "已看")
                }
            }
            if (overlayTitle) {
                Text(
                    title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TvColors.Text,
                    modifier = Modifier.align(Alignment.BottomStart).padding(
                        start = 9.dp, end = 9.dp, bottom = if (showProgress) 11.dp else 9.dp
                    )
                )
            }
            if (wide && showProgress) {
                Row(Modifier.align(Alignment.BottomEnd).padding(end = 7.dp, bottom = 10.dp)
                    .background(Color(0xBA101012), TvShapes.Xs).padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    TvIcon(R.drawable.detail_play, Color.White, Modifier.size(9.dp))
                    Text(timeLabel(video.positionMs), color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            if (!wide && video.series && video.episodeCount > 0) {
                Text(
                    "${video.episodeCount} 集",
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .clip(TvShapes.Xs)
                        .background(Color(0xB8101012))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
            if (showProgress) {
                val fraction = (video.positionMs.toFloat() / video.durationMs).coerceIn(0f, 1f)
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = if (overlayTitle) 0.dp else 7.dp, vertical = if (overlayTitle) 0.dp else 6.dp)
                        .height(3.dp)
                        .clip(if (overlayTitle) RoundedCornerShape(0.dp) else TvShapes.Pill)
                        .background(TvColors.ProgressTrack)
                ) {
                    Spacer(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fraction)
                            .clip(if (overlayTitle) RoundedCornerShape(0.dp) else TvShapes.Pill)
                            .background(Color.White)
                    )
                }
            }
            }
        }
        if (!overlayTitle) {
            Text(
                title,
                Modifier.padding(top = 6.dp),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = if (focused) TvColors.Text else TvColors.TextSecondary,
                fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val sub = when {
                wide && video.seriesId != null -> video.title.substringAfter(" · ")
                wide && showProgress -> "剩余 ${((video.durationMs - video.positionMs).coerceAtLeast(0L) + 59999L) / 60000L} 分钟"
                wide && video.seriesName.isNotBlank() -> video.seriesName
                !wide -> video.year
                else -> ""
            }
            if (sub.isNotEmpty()) {
                Text(sub, color = TvColors.TextMuted, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun TvSelectionDialog(
    title: String,
    choices: List<Pair<String, () -> Unit>>,
    selected: Int = 0,
    subtitle: String? = null,
    dismiss: () -> Unit
) {
    Dialog(onDismissRequest = dismiss, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        val first = remember { FocusRequester() }
        val safeSelected = selected.coerceIn(0, choices.lastIndex.coerceAtLeast(0))
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
            Box(Modifier.matchParentSize().focusProperties { canFocus = false }
                .clickable(interactionSource = null, indication = null, onClick = dismiss))
            Column(
                Modifier.width(336.dp).fillMaxHeight().background(Color(0xF718181D))
                    .padding(horizontal = 19.dp, vertical = 26.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(title, color = TvColors.Text, fontWeight = FontWeight.Bold, fontSize = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!subtitle.isNullOrBlank()) {
                        Text(subtitle, color = TvColors.TextMuted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(1.dp).background(Color(0x1CFFFFFF)))
                LazyColumn(
                    state = rememberLazyListState(safeSelected),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    itemsIndexed(choices) { index, (raw, action) ->
                        val isChecked = index == selected || raw.startsWith("✓  ") || raw.startsWith("✓ ")
                        val clean = raw.removePrefix("✓  ").removePrefix("✓ ")
                        val mainLabel = clean.substringBefore(" · ")
                        val valueLabel = clean.substringAfter(" · ", "")
                        val danger = TvDesign.isDangerLabel(raw)
                        var focused by remember { mutableStateOf(false) }
                        val bg = when {
                            focused && danger -> TvColors.DangerSurfaceFocused
                            focused -> Color.White
                            else -> TvColors.SurfaceGlass
                        }
                        val fg = when {
                            focused && danger -> TvColors.OnDanger
                            focused -> Color(0xFF101012)
                            danger -> TvColors.Danger
                            else -> TvColors.Text
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .then(if (index == safeSelected) Modifier.focusRequester(first) else Modifier)
                                .onFocusChanged { focused = it.isFocused }
                                .clip(TvShapes.Sm)
                                .background(bg)
                                .clickable {
                                    dismiss()
                                    action()
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                mainLabel,
                                Modifier.weight(1f),
                                color = fg,
                                fontSize = 14.sp,
                                fontWeight = if (isChecked || focused) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (valueLabel.isNotEmpty()) {
                                Text(valueLabel, color = if (focused) fg.copy(alpha = 0.72f) else TvColors.TextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (isChecked) {
                                TvIcon(R.drawable.detail_seen, fg, Modifier.size(15.dp), "已选")
                            }
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) {
            withFrameNanos { }
            if (choices.isNotEmpty()) first.requestFocus()
        }
    }
}
