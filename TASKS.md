# TV 自主开发队列

按顺序处理首个未完成项，验收依据见 [SPEC.md](SPEC.md)，最近结果见 [PROGRESS.md](PROGRESS.md)。

- [x] 复现两版片尾和本地队列行为，建立可重复的验证入口。
- [x] 修正 MPV 有画面仍在约 10 秒后误判首帧超时的问题，核对超过监测时长后的内核及播放状态。
- [x] 修复片末跳过和撤销，验证完播、续播点、撤销及主动定位。
- [x] 修复本地队列的连播开关、取消返回和睡眠边界，验证自动与手动下一项。
- [x] 处理双版 Lint 的 API 可用性、焦点索引、Media3 opt-in 与通知权限诊断，复查报告。

## 执行约定

1. 进入 TV 仓库，读取适用的 AGENTS.md、当前规格和进度。核对分支、暂存区、工作区及近期提交。
2. 从可复现的失败、已确认的缺陷或用户验收要求选择下一项。先加回归用例或记录复现步骤，追到真实入口后做最小修改。
3. 获得测试授权的轮次用本地 Gradle Wrapper 验证。依赖已缓存时可用以下命令，现代版需要相邻 CovePlayer 的原生 SDK 和资源。

   ```powershell
   .\gradlew.bat --offline -PtvAbi=x86 :app-modern:testDebugUnitTest :app-lite:testDebugUnitTest :app-modern:assembleDebug :app-lite:assembleDebug
   .\gradlew.bat --offline -PtvAbi=x86 :app-modern:lintDebug :app-lite:lintDebug --continue
   git diff --check
   ```

4. 核对报告中的用例数、错误、跳过项及退出码。UI 变更需用专用模拟器通过正常入口复验。独立复核本次差异和验收条件，保留失败断言。
5. 同一问题连续修复三次仍失败时停止该项，将复现条件、错误、尝试和剩余阻塞写入 BLOCKERS.md。可继续无依赖的任务。存量问题独立跟踪。
6. 验收通过后勾选任务、记录证据、检查敏感文件和暂存差异，按适用规则分阶段提交。清单完成后汇报。发布另需用户授权。

## 模拟器播放回归

准备名为 `CoveNightTV23` 的专用 Android TV API 23 x86 模拟器（1280×720，带 sqlite3），安装现代版和 Lite 的 Debug 包，各启动一次到登录页。脚本需要 Python 3.9+、adb 和带 libx264 的 ffmpeg，在空白安装或上次回归的样本队列内写入两段无声测试视频及播放选项。

```powershell
adb devices -l
python -X utf8 scripts/tv_playback.py emulator-5584 modern
python -X utf8 scripts/tv_playback.py emulator-5584 lite
```

用实际模拟器序列号替换示例值。可在版本后指定场景 `manual cancel advance undo seek stop`，现代版另有 `mpv mdk`。任一场景失败时脚本退出并返回非零状态。
