# 二柄开屏跳过

适配二柄 `com.diershoubing.erbing` 9.7.9（`versionCode 185`）。目标环境是 Android 16、LSPosed 2.2.1（7912）和 Xposed API 102。等待期间显示二柄自带的本地启动封面，隐藏广告容器与视频层，并拦截开屏期间的触摸。

启动时优先让二柄走自身的穿山甲不开屏分支。若开屏仍出现，模块在穿山甲或二柄的原生跳过按钮可用时尝试点击一次。参考了 [Fuck-AD 的二柄 Hook](https://github.com/hujiayucc/Fuck-AD/blob/a9daf31b64c1e2ad178ef13aeef295dd690fbd43/app/src/main/java/com/hujiayucc/hook/hooker/app/ErBing.kt) 和 [GKD 的二柄规则](https://raw.githubusercontent.com/gkd-kit/subscription/main/src/apps/com.diershoubing.erbing.ts)。

二柄在 `MainReActivity.loadedSplashAd` 安排消息 `27`，默认在 4 秒后执行原生开屏退出。穿山甲开屏判断已触发且启动封面仍在时，模块将这条消息的延时缩短到 250 毫秒，随后由二柄执行原有退出回调和动画。命中时，LSPosed 日志会记录 `Native splash exit delay shortened`。

原生开屏退出后，模块按当前可见的系统栏边距检查实际顶部导航的位置和尺寸。导航布局稳定约 150 毫秒后移除封面。

## 构建

需要 JDK 17 或 21、Android SDK Platform 36 和 Build Tools 35.0.0。通过 `ANDROID_HOME` 或项目根目录的 `local.properties` 指定 Android SDK。使用项目自带的 Gradle Wrapper。

在 Android Studio 顶部的运行配置中选择 **Build Module APK**，再点击运行。这个 Gradle 配置执行 `:app:assembleDebug`，完成后可自行安装生成的 APK。模块由 LSPosed 加载，Android Studio 的普通 Android App 运行配置会提示 `Default Activity not found`。

也可以在项目目录运行下面的命令。

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
```

输出为 `app/build/outputs/apk/debug/app-debug.apk`。构建只需要模块源码和构建依赖。

## 安装与验收

1. 安装 APK 前，手动强行停止二柄再打开，确认能复现开屏广告。偶尔不出现时，可记录多次冷启动作为对照。
2. 把模块 APK 传到手机并安装。已安装旧版时直接覆盖更新。在 LSPosed 管理器的模块页启用「二柄开屏跳过」，确认作用域里勾选了二柄。
3. 在手机设置中强行停止二柄，再从桌面图标打开。等待时应显示普通启动封面，可以点按或滑动检查是否会跳转广告。首页出现时检查顶部导航是否从一开始就正常，并确认首页能够接收手势。
4. 在 LSPosed 日志中查找 `ErbingSplashSkip` 的 `Startup cover released` 记录。`processToMainMs`、`nativeSplashMs` 和 `layoutWaitMs` 分别记录进入首页 Activity、等待原生开屏退出和之后的布局等待。`adGateFromProcessMs` 记录穿山甲开屏判断的首次调用时点，`skipAtMs` 记录封面上的等待时间，`-1` 表示对应路径未触发。`skipSource` 和 `skipHandled` 记录按钮来源及其点击结果。如果封面持续停留，也可查看单独记录的 `Native splash ended`、`Native skip` 和 `Pangle splash predicate` 日志。
5. 回退时，在 LSPosed 管理器停用模块，然后强行停止并重新打开二柄。对照确认二柄恢复原有启动行为。

插屏和信息流广告尚未复现，当前版本只适配开屏。真机结果以目标手机上的对照测试为准。
