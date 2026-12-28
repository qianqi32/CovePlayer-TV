package com.coveplayer.client

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary

@Composable
internal fun Login(browser: Browser, adding: Boolean, status: String) {
    val form = browser.serverForm
    var scan by remember { mutableStateOf(form.scan) }
    var server by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    var edited by remember(status) { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    val user = remember { FocusRequester() }
    val submit = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun editForm() {
        browser.cancelLoading()
        edited = true
    }
    LaunchedEffect(form) {
        first.requestFocus()
        form.bind({ scan = it }) { address, account ->
            editForm()
            server = address
            password = account?.password.orEmpty()
            alias = account?.alias.orEmpty()
            name = account?.name.orEmpty()
            keyboard?.hide()
            (if (account == null) user else submit).requestFocus()
        }
    }
    DisposableEffect(form) {
        onDispose { form.unbind() }
    }
    val card = Modifier.clip(TvShapes.Xl).background(TvColors.SurfaceGlass)
        .border(0.75.dp, TvColors.OutlineSubtle, TvShapes.Xl).padding(22.dp)
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(TvColors.BackgroundRaised, TvColors.Background)))
        .padding(horizontal = 46.dp, vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("添加服务器", Modifier.weight(1f), color = TvColors.Text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            if (!remember { FfmpegLibrary.isAvailable() }) TvMetaChip("音频扩展加载失败")
            if (adding) TvButton("取消") { browser.back() }
            else TvButton("已保存账号") { browser.chooseAccount() }
        }
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            Column(Modifier.width(340.dp).fillMaxHeight().then(card), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween) {
                Text("扫码或用浏览器添加", color = TvColors.Text, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Text("请将设备与电视连接到同一可信局域网", fontSize = 12.sp, color = TvColors.TextSecondary)
                Box(Modifier.size(if (scan.multiple && !adding) 152.dp else 176.dp).clip(TvShapes.Md).background(TvColors.SurfaceRaised), contentAlignment = Alignment.Center) {
                    val code = scan.code
                    if (code != null) Image(code.asImageBitmap(), "扫码填写服务器", Modifier.fillMaxSize())
                    else TvButton("刷新二维码") { form.refresh() }
                }
                if (scan.origin.isNotEmpty()) Text("${scan.origin}  配对码 ${scan.pairCode}", fontSize = 13.sp, color = TvColors.Text)
                Text(scan.message, color = TvColors.TextSecondary, fontSize = 12.sp, maxLines = 1)
                if (scan.multiple) TvButton("切换网卡") { form.refresh(next = true) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvButton("局域网发现") { browser.findServers() }
                    TvButton("恢复备份") { browser.restoreServers() }
                }
                if (!adding) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvButton("本地与网络", variant = TvButtonVariant.Ghost) { browser.localMedia() }
                    TvButton("TMDB 发现", variant = TvButtonVariant.Ghost) { browser.tmdbDiscovery() }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight().then(card), verticalArrangement = Arrangement.SpaceBetween) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("服务器地址", Modifier.weight(1f), color = TvColors.TextSecondary, fontSize = 13.sp)
                    TvBadge(form.protocol(server))
                }
                Field("192.168.1.10:8096 或完整 URL", server, KeyboardType.Uri, Modifier.focusRequester(first)) { server = it; editForm() }
                Text("用户名", color = TvColors.TextSecondary, fontSize = 13.sp)
                Field("请输入用户名", name, KeyboardType.Text, Modifier.focusRequester(user)) { name = it; editForm() }
                Text("密码", color = TvColors.TextSecondary, fontSize = 13.sp)
                Field("无密码可留空", password, KeyboardType.Password) { password = it; editForm() }
                Text("名称（可选）", color = TvColors.TextSecondary, fontSize = 13.sp)
                Field("默认使用服务器名称", alias, KeyboardType.Text, Modifier.focusProperties { down = submit }) { alias = it.take(80); editForm() }
                Text(if (edited) "" else status, Modifier.fillMaxWidth().height(34.dp), maxLines = 2, fontSize = 12.sp,
                    color = if (status.startsWith("✓") || status.startsWith("正在")) TvColors.Text else TvColors.Danger)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvButton("连接并登录", Modifier.focusRequester(submit).weight(1f), variant = TvButtonVariant.Primary) {
                        edited = false
                        browser.login(server, name, password, alias)
                    }
                    TvButton("测试连接") { edited = false; browser.probe(server) }
                }
            }
        }
    }
}

@Composable
private fun Field(
    hint: String,
    value: String,
    type: KeyboardType,
    modifier: Modifier = Modifier,
    update: (String) -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = TvShapes.Md
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    BasicTextField(
        value,
        update,
        modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        if (event.changes.any { it.changedToUpIgnoreConsumed() }) {
                            keyboard?.show()
                        }
                    }
                }
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> focus.moveFocus(FocusDirection.Down)
                    Key.DirectionUp -> focus.moveFocus(FocusDirection.Up)
                    Key.DirectionCenter, Key.Enter -> {
                        keyboard?.show()
                        true
                    }
                    else -> false
                }
            }
            .clip(shape)
            .background(if (focused) TvColors.SurfaceRaised else TvColors.Surface)
            .border(if (focused) 1.5.dp else 0.75.dp, if (focused) TvColors.OutlineFocused else TvColors.Outline, shape)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        singleLine = true,
        cursorBrush = SolidColor(TvColors.Primary),
        keyboardOptions = KeyboardOptions(keyboardType = type, showKeyboardOnFocus = false),
        textStyle = TextStyle(TvColors.Text, 16.sp),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        decorationBox = { input ->
            if (value.isEmpty()) Text(hint, color = TvColors.TextMuted, fontSize = 14.sp)
            input()
        }
    )
}
