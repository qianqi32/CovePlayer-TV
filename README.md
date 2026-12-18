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
> 请使用电视信任的 HTTPS 地址，连接自己拥有或获授权访问的媒体服务器。

## 版本选择

| 版本 | 最低系统 | 适用设备 |
| --- | --- | --- |
| 现代版 | Android 6.0（API 23） | 新款电视和盒子，采用 Compose 与 Material 3 for TV |
| Lite 版 | Android 4.2（API 17） | 老电视、运营商盒子和低内存设备，也可在新系统上使用 |

两个版本均可与 [CovePlayer](https://github.com/qianqi32/CovePlayer) 同时安装，各自保存账号和设置。实际播放能力取决于设备解码器和服务器转码权限。

## 核心能力

- **浏览**　切换服务器和账号，按分类、排序和观看状态筛选影片，搜索、收藏和选集。
- **播放**　支持直放、直传和服务端转码，可切换媒体版本、画质、音轨和字幕。
- **续播**　同步观看进度，从上次停止的位置继续播放，支持自动播放下一集。

## 本地构建

准备 JDK 17 和 Android SDK 37，在项目根目录运行以下命令。

```powershell
.\gradlew.bat :app-modern:assembleDebug :app-lite:assembleDebug
```

APK 分别生成在 `app-modern` 和 `app-lite` 的 `build/outputs/apk/debug/` 目录下。

## 许可证

CovePlayer TV 自有代码采用 [GNU Affero General Public License v3.0](LICENSE)（SPDX `AGPL-3.0-only`）。第三方组件遵循各自的许可证。
