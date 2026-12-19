<div align="center">
  <h1>CovePlayer TV</h1>
  <p><strong>面向 Emby 与 Jellyfin 的原生 Android TV 客户端</strong></p>
  <p>连接自己的媒体服务器，用遥控器浏览影片、选集和继续观看。</p>
  <p>
    <img alt="现代版 Android 6.0+" src="https://img.shields.io/badge/Android-6.0%2B-3DDC84?style=flat-square&amp;logo=android&amp;logoColor=white">
    <img alt="Lite Android 4.2+" src="https://img.shields.io/badge/Lite-4.2%2B-3DDC84?style=flat-square&amp;logo=android&amp;logoColor=white">
    <a href="LICENSE"><img alt="AGPL-3.0-only" src="https://img.shields.io/badge/license-AGPL--3.0--only-2563EB?style=flat-square"></a>
  </p>
</div>

> [!NOTE]
> 支持 HTTPS，局域网 HTTP 默认开启，可在账号列表或设置中关闭。HTTP 会明文传输账号和密码，请在可信网络使用。

## 版本选择

| 版本 | 最低系统 | 适用设备 |
| --- | --- | --- |
| 现代版 | Android 6.0（API 23） | 新款电视和盒子，采用 Compose 与 Material 3 for TV |
| Lite 版 | Android 4.2（API 17） | 老电视、运营商盒子和低内存设备，也可在新系统上使用 |

两个版本均可与 [CovePlayer](https://github.com/qianqi32/CovePlayer) 同时安装，各自保存账号和设置。实际播放能力取决于设备解码器和服务器转码权限。

## 核心能力

- **浏览**　切换账号与线路，按分类、排序和观看状态筛选影片，搜索人物与作品，记住媒体库位置。
- **追剧**　查询服务器播出日历、Bangumi 周表和 TVmaze 分集日期。配置自己的 Trakt 和 TMDB 应用后可查看个人日历和中文集名。
- **播放**　支持直放、直传和服务端转码。按确认键唤出底部控制栏，切换版本、画质、音轨和字幕。按返回键逐级收起菜单。
- **内核**　现代版默认使用 ExoPlayer，播放普通文件时可在「更多 → 播放内核」切换 MPV、MDK。在「设置 → 播放」调整默认内核、失败自动切换和按影片记忆。HLS、DASH 清单和 Lite 版使用 ExoPlayer。
- **续播**　同步观看进度，按剧集或队列顺序连播，可设置跳过片头片尾。
- **媒体缓存**　再次打开媒体库时优先显示已保存的内容。可在「设置 → 媒体缓存」清除当前账号的列表和详情。
- **字幕与弹幕**　加载外挂字幕、调整时间、搜索台词。现代版支持 libass 渲染，Lite 支持基础样式。在「更多」中配置 LogVar、FongMi 或弹弹Play。
- **本地视频**　打开文件、浏览授权目录和 WebDAV，播放已下载的原片。目录授权需要 Android 5.0 及以上。在「添加 SMB」输入共享目录（如 `smb://192.168.1.10/Movies/`），可直连 SMB2/3。
- **手机扫码配置**　在「已保存账号」打开二维码。同一局域网的手机扫码填写服务器地址、用户名和密码，在电视确认登录。二维码两分钟内有效，一次提交后失效。手机到电视使用明文 HTTP，需要开启「局域网 HTTP」。
- **账号与偏好**　查找局域网服务器、批量添加账号，通过 WebDAV 同步偏好。Android 4.4 起可迁移偏好、队列和片段标记。Android 8.0 起可从原版 V7 加密备份添加账号、导入偏好和观看记录。

## 本地构建

准备 JDK 17 和 Android SDK 37。现代版还需要 NDK 28.2.13676358、CMake 3.22.1 和同级 `../CovePlayer` 中的原生依赖，可用 `-PcoveSource=路径` 指定原版目录。构建前需备好以下文件。

- `third_party/fvp/android/mdk-sdk/` 中的 MDK 0.32.0 头文件与 Android 库，以及 `assets/licenses/` 中的许可声明。
- `build/media_kit_libs_android_video/v1.1.7/default-<ABI>.jar` 中的四种 Android 架构库，以及 `build/windows/x64/libmpv/include/client.h` 通用 C 接口头文件。

在项目根目录运行以下命令。

```powershell
.\gradlew.bat :app-modern:assembleDebug :app-lite:assembleDebug
```

APK 分别生成在 `app-modern` 和 `app-lite` 的 `build/outputs/apk/debug/` 目录下。

## 许可证

CovePlayer TV 自有代码采用 [GNU Affero General Public License v3.0](LICENSE)（SPDX `AGPL-3.0-only`）。第三方组件遵循各自的许可证。

AndroidX（含 Media3、Compose、TV Material 和 RecyclerView）、OkHttp、Coil 与 Picasso 采用 [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0)。现代版使用的 [Nextlib Media3 扩展](https://github.com/anilbeesetti/nextlib) 声明采用 GPL v3，随附原生库各自适用其上游许可。 现代版另使用 [libmpv Android 构建](https://github.com/media-kit/libmpv-android-video-build) 和 [MDK SDK](https://github.com/wang-bin/mdk-sdk)，相关声明随 APK 提供。
