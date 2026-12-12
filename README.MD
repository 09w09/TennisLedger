# TennisLedger Android 本地版

在 Android 上离线管理网球账本。安装后可直接新建、改名和删除账本，管理成员和初始余额，记录充值、扣款和备注，查看历史流水并复制余额汇总。适用于 Android 7.0（API 24）及以上，需要基于 Chromium 108 或更高版本的 Android WebView。

网页版继续从 [main 分支](https://github.com/09w09/TennisLedger/tree/main) 维护。

## 安装

打开 [Android APK 构建记录](https://github.com/09w09/TennisLedger/actions/workflows/android-apk.yml?query=branch%3Aandroid-local)，选择成功的运行记录，在 **Artifacts** 下载 **TennisLedger-android-local**。解压后在 Android 上打开 `TennisLedger-android-local.apk` 安装。下载 Actions 构建产物需要登录 GitHub，产物保留 30 天。

APK 使用 Gradle 的调试签名供侧载测试。不同构建环境的签名可能不同，导致覆盖安装失败。需要更换签名时，先导出 JSON 备份，再卸载旧版、安装新版并导入备份。

## 直接从网页版导入

在右上角 **⋮ → 从网页版导入** 输入原 TennisLedger 网页的管理员邮箱和密码。应用会连接原 Supabase 项目读取账本、成员和流水，显示数量供你核对。确认后，网页版账本会添加到本机，现有账本会保留。若有账本与本机账本同名（包括已删除的账本），整批导入会失败，应用会提示冲突的账本名称。

联网和登录仅用于这一次迁移。凭据不会保存到本机，导入后仍可离线打开和记账。使用 JSON 文件迁移也可参照下文。

## 备份和迁移

- 在账本列表的菜单中导出 JSON 备份。文件包含所有账本、现有成员和历史流水，也包含已软删除的账本。JSON 备份支持最大 64 MiB。通过 Android 系统文件选择器保存到应用目录之外。备份文件保存了明文账务数据。
- 在账本列表导入 JSON 备份。导入会添加备份中的账本，并保留本机账本。若有账本与本机账本同名（包括已删除的账本），应用会显示冲突名称并拒绝整批导入。文件验证或数据库写入失败时，本机数据会保持原样。
- 在账本详情导出 CSV。CSV 供表格软件查阅当前账本的历史流水，恢复账务数据请使用 JSON。
- 从网页版迁移时，在原 Supabase 项目的 SQL Editor 运行 [只读导出脚本](scripts/export-supabase.sql)。将结果中 `tennisledger_backup` 列的单个 JSON 对象原样保存为 UTF-8 .json 文件，再通过 Android 应用导入。导出包含账本、成员和流水字段。旧数据若有负余额、流水金额不一致等异常，需要先核对再迁移。

本机数据库保存在应用私有目录。SQLite 用整数分保存金额，并在同一事务内更新余额与写入流水。初始余额和当前余额不能为负。删除账本会保留数据，删除成员会保留带姓名的历史流水。卸载应用或清除应用数据会移除本机数据库。

## 开发和构建

准备 Node.js 22、JDK 21、Android SDK Platform 36 和 Build Tools 35.0.0。将 `JAVA_HOME` 与 `ANDROID_HOME` 指向对应安装目录。

```sh
npm ci
npm run sync:android
cd android
./gradlew :app:assembleDebug
```

APK 生成于 `android/app/build/outputs/apk/debug/app-debug.apk`。在连接设备或启动模拟器后，可用 `adb install -r android/app/build/outputs/apk/debug/app-debug.apk` 安装。

## 测试

`cd android && ./gradlew :app:connectedDebugAndroidTest` 在连接的 Android 设备上运行 SQLite 仪器测试，覆盖整数分、事务回滚、备份和网页版数据迁移。

如需验证界面和 Android 文件选择器，请启动一台空的英文 Android 模拟器，在仓库根目录运行下列命令。测试会清空模拟器上的应用数据。

```sh
node tests/android-smoke.mjs android/app/build/outputs/apk/debug/app-debug.apk emulator-5554
```
