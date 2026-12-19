package com.coveplayer.client

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.ui.text.font.FontWeight
import com.coveplayer.tv.R
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.*
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary

private val muted = Color(0xFFB6C6D7)

@Composable
internal fun Login(browser: Browser) {
    var port by remember { mutableStateOf("") }
    var server by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val first = remember { FocusRequester() }
    val submit = remember { FocusRequester() }
    Row(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Color(0xFF193347), ink))),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Image(painterResource(R.drawable.ic_launcher), null, Modifier.size(70.dp))
            Text("CovePlayer TV", color = Color.White, fontSize = 32.sp)
            Text("Emby  /  Jellyfin", color = accent, fontSize = 18.sp)
            if (!remember { FfmpegLibrary.isAvailable() }) Text("音频扩展加载失败", color = Color.Yellow)
        }
        Column(Modifier.width(410.dp).verticalScroll(rememberScrollState()).background(Color(0x14FFFFFF),
            RoundedCornerShape(24.dp)).padding(24.dp), Arrangement.spacedBy(12.dp)) {
            Text("连接媒体服务器", fontSize = 22.sp, color = Color.White)
            Field("服务器 · HTTPS 或局域网 HTTP", server, KeyboardType.Uri, Modifier.focusRequester(first)) { server = it }
            Field("端口（可选）", port, KeyboardType.Number) { port = it }
            Field("用户名", name, KeyboardType.Text) { name = it }
            Field("密码", password, KeyboardType.Password, Modifier.focusProperties { down = submit }) { password = it }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Action("登录", Modifier.focusRequester(submit).weight(1f), selected = true) {
                    browser.login(server, name, password, port)
                }
                Action("扫码配置", Modifier.weight(1f)) { browser.phoneSetup() }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Action("已保存账号", Modifier.weight(1f)) { browser.chooseAccount() }
                Action("本地与网络", Modifier.weight(1f)) { browser.localMedia() }
            }
        }
    }
    LaunchedEffect(Unit) { first.requestFocus() }
}

@Composable
private fun Field(hint: String, value: String, type: KeyboardType, modifier: Modifier = Modifier,
                  update: (String) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    BasicTextField(value, update, modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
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
        .background(Color(0xFF222C39), shape).border(2.dp, if (focused) Color.White else Color.Transparent, shape)
        .padding(14.dp), singleLine = true, cursorBrush = SolidColor(accent),
        keyboardOptions = KeyboardOptions(keyboardType = type, showKeyboardOnFocus = false),
        textStyle = TextStyle(Color.White, 17.sp),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        decorationBox = { input ->
            if (value.isEmpty()) Text(hint, color = Color.LightGray)
            input()
        })
}

@Composable
internal fun Settings(library: Library, browser: Browser) {
    val groups = remember(library) { browser.settings(library) }
    val first = remember { FocusRequester() }
    val start = remember { library.actionIndex.coerceIn(0, groups.sumOf { it.second.size } - 1) }
    Row(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Color(0x661E475C), Color.Transparent)))
        .padding(horizontal = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(0.42f).padding(end = 30.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Image(painterResource(R.drawable.ic_launcher), null, Modifier.size(68.dp))
            Text("CovePlayer TV", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
            val account = library.server.account
            Text(account.displayName, fontSize = 19.sp, color = accent, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(account.name, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.weight(0.58f).verticalScroll(rememberScrollState()).padding(bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            var index = 0
            for ((title, rows) in groups) {
                Text(title, Modifier.padding(start = 14.dp, top = 14.dp, bottom = 4.dp), color = muted,
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                for ((label, action) in rows) {
                    val position = index++
                    var focused by remember { mutableStateOf(false) }
                    val color = if (focused) ink else Color.White
                    Row(Modifier.fillMaxWidth().then(if (position == start) Modifier.focusRequester(first) else Modifier)
                        .onFocusChanged {
                            focused = it.isFocused
                            if (focused) library.actionIndex = position
                        }.background(if (focused) Color.White else Color(0x14FFFFFF), RoundedCornerShape(12.dp))
                        .clickable(onClick = action).padding(horizontal = 17.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(label.substringBefore(" · "), Modifier.weight(1f), color = color, fontSize = 16.sp)
                        Text(label.substringAfter(" · ", "›"), color = if (focused) ink else muted, fontSize = 15.sp)
                    }
                }
            }
        }
    }
    LaunchedEffect(Unit) { first.requestFocus() }
}
