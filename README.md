# 枢（Shu）

枢是一款 Android 多功能应用，将网页浏览、文件管理、音乐播放与视频下载集中在一起，方便在日常使用中切换。

[下载最新版](https://github.com/suiyunzou/CleanARecoveryApp/releases/latest) · [查看版本记录](https://github.com/suiyunzou/CleanARecoveryApp/releases) · [反馈问题](https://github.com/suiyunzou/CleanARecoveryApp/issues)

## 主要功能

点击各功能首页左上角的三横线打开侧栏，切换文件恢复、音乐、浏览器与设置。点当前项或空白处可关闭侧栏。浏览器下方的「视频下载」可直接打开下载页，也可从浏览器首页右上角进入。设置里的「启动后打开」独立保存默认入口。

- **数据恢复**支持查看回收站和保护副本。点击首页的文件夹插图可扫描所有类型，也可分别查找图片、视频、音频和文档。右上角的小文件夹打开文件管理。扫描选项可以只读打开用户选择的 FAT32 分区镜像，查找已删除且连续区域仍空闲的照片、视频和 PDF 候选。文件名和内容可能不完整。
- **网页浏览**支持书签、浏览历史、离线网页、隐身浏览、脚本管理和扫码。
- **音乐播放**支持歌单、队列、迷你播放器和桌面歌词。
- **视频下载**支持粘贴链接、选择清晰度、管理下载任务。部分地址解析失败时，可在内置浏览器打开网页，再把选定的地址带回原任务确认。

文件恢复能力受 Android 权限、存储加密及文件状态影响，无法保证找回已经彻底删除的数据。网页与下载使用设备的网络连接。浏览器不会把登录信息交给视频下载器。

## 下载与安装

1. 打开 [最新版本页面](https://github.com/suiyunzou/CleanARecoveryApp/releases/latest)。
2. 在 **Assets（资源）** 中下载以 `.apk` 结尾的安装包，不要选择 Source code 压缩包。
3. 打开 APK，按 Android 提示允许当前来源安装应用，并完成安装。

项目最低支持 Android 7.0（内置 yt-dlp 的 Python/QuickJS 运行库要求 API 24；实际功能可用性受系统版本和设备权限影响）。安装包名称为 `CleanARecovery-<版本编号>.apk`。

### 浏览器起始页

底部地址框可以搜索或打开网址，右端图标用于扫码。顶部可查看下载、切换标签或打开更多工具。点「快速访问」旁的加号添加常用网站，只需填写网址。名称可选，网站图标取本地名称的首字，无需向外部图标服务提交网址。长按已添加的网站可以移除。

内置首页展示最近添加的 32 个常用网站。主页设为书签时显示最近的 32 个书签。首页添加时遇到相同网址会保留原记录。点击「隐私保护」下的状态可以管理广告拦截规则。旧版首页皮肤、Logo 和自定义 CSS 不再加载，原有书签和指定的主页网址保留。

### 视频下载

在下载页粘贴视频链接或分享文案，每批最多 20 条。解析后可为每条视频选择实际提供的画质、编码或纯音频，再开始下载。下载按顺序执行，单条失败不会中止其他条目；暂停后可继续，返回页面仍可查看进度、已下载量及已知的总大小。输入为空时显示粘贴图标。有内容时，点上箭头解析，点叉号清空。已有批次需要保留时，可先保存下一批草稿。右上方的文件夹打开浏览器下载记录。

下载使用 yt-dlp 和 QuickJS 获取公开资源，支持点播 HLS 分片与 DASH 音视频合并。[精简版 FFmpeg](app/src/mediaTools/README.md) 用于本地媒体封装和音轨提取。需要 FFmpeg 直接连接远端的来源暂不支持。平台可用性受登录、会员、地区和站点验证影响。如果解析失败，可在该条任务中点指南针进入内置浏览器。

1. 在网页上找到目标视频，按需在播放器里选择公开画质。点「选择视频来源」图标查看当前可见的视频，或点「返回当前网页」交回页面地址。
2. 核对来源域名与画面尺寸。回到下载页后点「解析此来源」，仅重试对应条目。新来源解析失败时会保留旧任务和断点，选择格式后才能开始下载。
3. 来源列表支持顶层网页播放器及其直接引用的公开视频，包含没有扩展名的地址。播放清单还需与当前文档的实际请求匹配。仅有临时 blob 地址、隐藏播放器或跨域嵌入的页面可能没有可选来源。浏览器不会把登录状态交给下载器，隐身页面不能交回媒体。站点没有标明分辨率时，应用会显示「分辨率未知」。

开始下载前，应用分别检查暂存目录和保存目录的可用空间，计入分轨合并和复制所需的额外空间。空间不足时保留原断点，释放空间后可继续。站点没有提供文件大小时，估算可能偏低。

此前版本的验收记录中，YouTube、B站已有多画质、不同编码及纯音频的实际下载验证；抖音已验证两档竖屏画质、分享页及短链，短链样本完整时长超过 5 分钟。三平台混合批量已在 Release 页面选画质后完成下载，并检查实际分辨率、音轨和时长。扩展的微博、X/Twitter 视频及 SoundCloud 音频也已完成 Release 实际下载验证。

抖音通过独立插件补充请求签名，按分辨率和编码保留稳定选择，并检查同档候选地址；某档不可用时不自动降画质。插件来源、修改说明及许可证见 APK 的 `assets/ytdlp/NOTICE.txt`。平台支持不代表全部链接、地区或账号状态均可下载；Vimeo、TikTok 的早期样本受站点客户端限制，未列入已验证平台。直播、整个合集和受保护内容不在本轮支持范围。

抖音优先选取同画质的无平台水印播放源；仅确认的格式标记“无水印”，不会为此自动降低画质。B站已接入可选 TV 无水印源检测，但当前真实接口返回 `-400`，仅确认网页源下载正常，无水印源尚未实测通过。此功能不消除作者已嵌入画面的文字或 Logo。

文件保存到设置中的下载目录，同名文件自动另存；“打开文件”进入应用内部的文件所在目录。下载任务及选择保存在本机，进程重启后由用户继续未完成任务；不自动重启网络下载。点击右上角的刷新图标，确认后可更新 yt-dlp。内置版本、来源和校验摘要见 APK 的 `assets/ytdlp/NOTICE.txt`。

### 更新应用

在应用设置中选择 **检查更新**。发现新版后，可在应用内下载，或点击 **前往 GitHub 下载** 打开对应版本页面；尚未获取版本信息时，该按钮打开最新发布页。

应用也会定期检查新版。下载完成后仍需在 Android 系统安装界面确认安装。如果检查或下载失败，可以直接访问上方的下载链接。更新时请使用同一发布渠道的安装包，通常无需卸载已有应用。

## 问题反馈

请在 [Issues](https://github.com/suiyunzou/CleanARecoveryApp/issues) 中描述问题，并尽量提供：

- 应用版本、手机型号和 Android 版本。
- 出现问题的操作步骤，以及预期与实际表现。
- 有助于定位的截图或录屏；提交前请遮挡账号、令牌等个人信息。

## 从源码构建

开发环境需要 **JDK 17** 和 **Android SDK 35**。克隆仓库后，在本地 `local.properties` 中配置 SDK 路径，例如：

```properties
sdk.dir=D:/Android/SDK
```

构建 Release APK：

```powershell
# Windows PowerShell
.\gradlew.bat :app:assembleRelease --console=plain
```

```sh
# Linux / macOS
sh gradlew :app:assembleRelease --console=plain
```

输出文件为 `app/build/outputs/apk/release/app-release.apk`。

当前构建沿用 Android Debug 证书签署 Release 包，以保持现有安装的更新兼容性。Release 是构建类型，并不代表使用了正式发布证书。本地默认读取 `~/.android/debug.keystore`，也可以通过 `RELEASE_KEYSTORE_PATH` 指定兼容密钥；构建前需确保密钥存在。自行构建时，不同签名的 APK 无法直接覆盖官方发布包。

本地默认版本为 `0.1.2 (3)`。需要覆盖已安装的云端版本时，使用 `-PreleaseVersionCode=<更高编号>` 指定版本编号，并保持应用 ID 和签名一致。

### 测试

运行与持续集成相同的单元测试：

```powershell
.\gradlew.bat :app:testReleaseUnitTest -PexternalServiceTests=false --console=plain
```

将 `externalServiceTests` 设为 `true` 可额外运行依赖第三方服务的联网检查。这些检查可能受登录状态、地区限制或网络延迟影响。

### 代码结构

| 路径 | 内容 |
| --- | --- |
| `app/src/main/` | 应用代码与资源 |
| `app/src/test/` | 本地单元测试 |
| `app/src/androidTest/` | Android 设备测试 |
| `app/build.gradle` | 应用构建配置 |
| `.github/workflows/android.yml` | 持续集成与发布流程 |

## 参与开发与发布

项目级协作规则保存在 [AGENTS.md](AGENTS.md)，新会话开始时应先读取。本机开发脚本（如 `scripts/android/emulator.ps1`）保持 Git 忽略，不随克隆分发；其调用与缺失处理遵循 AGENTS.md，不能仅因共享规则引用了脚本就将它上传。用户要求提交并推送时，提交说明需按实际涉及的“修改、优化、增加、删除”写明具体功能、实现效果和验证结果；提交后核对远端 SHA，不能将本地提交成功等同于推送或发布成功。

日常开发使用 `codex/*` 分支。推送后自动构建和测试，成功后创建（或复用）Pull Request、合入 `main`，并自动启动新版发布，无需逐次点击 Compare、Create PR 和 Merge。

如果 main 有新提交，流程会先同步开发分支并重新测试。构建失败、合并冲突、草稿 PR、要求修改的审查或未解决的审查讨论会停止自动合并，需处理问题后重新推送或重跑任务。旧提交的构建不会合并较新的未验证代码。其他分支及外部贡献者的 PR 仍按手动流程处理。

- **开发分支**：推送后自动构建 Release APK 并运行测试，构建产物保留 14 天。
- **Pull Request**：构建用于验证，不读取发布签名密钥，产物不作为用户更新包。
- **main**：构建和测试成功后发布 GitHub Release，包含四种架构 APK、通用备用 APK、SHA-256 校验文件及应用更新清单。

### 选择安装包

| 文件名 | 适用设备 |
| --- | --- |
| `CleanARecovery-<版本号>-arm64-v8a.apk` | 64 位 ARM 手机 |
| `CleanARecovery-<版本号>-armeabi-v7a.apk` | 32 位 ARM 设备 |
| `CleanARecovery-<版本号>-x86_64.apk` | 64 位 x86 模拟器或设备 |
| `CleanARecovery-<版本号>-x86.apk` | 32 位 x86 模拟器或设备 |
| `CleanARecovery-<版本号>.apk` | 通用备用包；不确定架构或使用旧版更新客户端时选择 |

各架构包只省去其他 CPU 架构的二进制文件，保留本架构的 yt-dlp、Python、FFmpeg 和原有资源。新版应用内更新按设备支持的架构优先选择安装包，缺失时回退通用包；旧版客户端仍能通过原文件名升级。首次从旧版应用内更新时仍下载通用包，升级后才自动选择小包。

本地 `assembleRelease` 同时生成 `app-<架构>-release.apk` 和 `app-release.apk`（通用包），各包沿用相同的版本号与签名。CI 对五个 APK 分别检查签名、版本和架构，并确认分架构包内容与通用包的对应部分一致；全部上传且哈希校验通过后才公开 Release。

给用户安装的版本以 [Releases](https://github.com/suiyunzou/CleanARecoveryApp/releases) 为准。

<details>
<summary>维护者配置：签名、版本编号与自动推送</summary>

首次启用自动 PR 需要在仓库 Settings → Actions → General 勾选 **Allow GitHub Actions to create and approve pull requests**。默认工作流权限仍可保持只读；仅自动集成任务声明写入代码、PR 和触发 Actions 所需的权限。脚本不会自动批准审查，也不会绕过仓库的合并规则。

自动合并使用 GitHub 内置令牌，并显式触发 `main` 的 `workflow_dispatch` 发布任务，因此不需要额外存储个人访问令牌。关闭自动集成可移除 `.github/workflows/android.yml` 中的 `integrate` 任务。

发布签名保存在仓库 Actions Secret `ANDROID_KEYSTORE_BASE64` 中，不应提交到源码。工作流会校验签名，缺少密钥或证书不匹配时不会发布。

云端版本编号为 `100000 + GITHUB_RUN_NUMBER`，版本名为 `0.1.2.<运行序号>`。迁移工作流时，必须保证新版本编号高于所有已发布版本；同一次运行重试不会覆盖已公开的安装包。

仓库提供可选的提交后自动推送钩子。新电脑克隆后，确认已具备 GitHub 推送权限，再在仓库目录执行：

```sh
git config --local core.hooksPath .githooks
git config --local shu.autoPush true
```

Windows 使用 Git for Windows 即可。启用后，提交会自动推送当前分支到 `origin`；失败时保留本地提交，解决网络、权限或分支问题后可手动执行 `git push`。钩子不会强推，变基过程中及 detached HEAD 状态下不自动推送。

使用 `git config --local shu.autoPush false` 可关闭自动推送。无论是否启用钩子，手动推送都会触发 GitHub 上的构建流程。

</details>
