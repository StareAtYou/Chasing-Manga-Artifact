# 追漫 Android

Kotlin + Jetpack Compose 原生客户端，对照现有 iOS 0.3.11 的四个页面与功能移植。应用版本 0.4.0，最低 Android 8.0（API 26），编译及目标 API 35。

## 构建

使用 JDK 17、Android SDK platform 35 / build-tools 35.0.0 与 Gradle Wrapper 8.9。Google Maven 与 Maven Central 为默认依赖仓库，网络需要时可通过 MANGA_MAVEN_MIRROR 指定 HTTPS Maven 镜像。

签名构建由仓库根目录 scripts/package-android.sh 执行。设置 JAVA_HOME、ANDROID_HOME、MANGA_ANDROID_KEYSTORE、MANGA_ANDROID_STORE_PASSWORD、MANGA_ANDROID_KEY_PASSWORD。keystore 的别名为 chasingmanga。请妥善保管签名密钥，后续覆盖安装使用同一签名。

应用数据、设备日志、SDK、签名密钥与密码不进入 Git。开发者自己的 local.properties 由构建脚本生成。

## 验证

从 Android 目录运行 ./gradlew testDebugUnitTest lintRelease assembleRelease。连接安卓设备或模拟器后运行 ./gradlew connectedDebugAndroidTest。

androidTest 中的来源线上探测默认跳过，通过 instrumentation 参数 live=true 单独启动 SourceLiveProbeTest。探测结果写入应用私有目录 source-live-probe.json，逐源记录失败原因。原站验证、付费、下架、网络及访问限制按实际结果提示。

## 数据与使用

书架、来源关联、历史、阅读进度、通知设置和离线队列保存在安卓本机。下载会自动加入书架，移出书架会清理该作品关联下载。自动缓存与离线章节分开管理。用户在来源管理中添加网址与作品样本，解析验证成功后保存绑定。

UI 对照 SwiftUI 原页面实现书架、推荐、发现、更新，支持浅色、深色与跟随系统。阅读器支持纵向跨话、逐页、左右阅读方向、缩放和进度恢复。

## 本次交付验收

2026-12-10 的 0.4.0/build20 使用 Android 15 / API35 ARM64 模拟器验证。31 项 JVM 测试、10 项功能设备测试通过，默认测试套件另跳过一项需显式开启的线上探测。覆盖真实本地 HTTP 下载、暂停/恢复、进程重建、离线读图、并发删除/重新下载、书架/来源/设置持久化，以及四页导航、分类收起、搜索范围和四种阅读回归。Release lint 零错误，签名和 ZIP 完整性检查通过。Android 真机与 Android8设备尚未实测。

线上来源抽样中，瓜子《一人之下》825章、包子《我！天命大反派》343章、好看《一人之下》800章，以及 xkcd、Dinosaur Comics 的首末章代表图片在安卓端解析并解码成功。章数是目录统计，不代表所有章节或所有漫画都已验证。多看图片返回403、漫画站/MangaBZ/风车存在网络或DNS限制，ComicFury 部分作品需要原站内容确认或访问超时，MangaDex 访问发生接口跳转限制，DM5 部分样本缺少公开阅读上下文。77域名当前显示无关网站内容，应用明确报错；古古延续默认停用。

APK 为独立安卓签名，用户通过同一签名的后续 APK 覆盖更新。私有签名资料位于开发者本机安全目录，未纳入源码或公开交付文件。
