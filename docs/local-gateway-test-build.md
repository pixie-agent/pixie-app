# 本地测试包的网关地址开关（不领生产 key）

## 背景

Pixie APP 是零配置模型：**首次启动会自动 `POST <网关>/v1/keys` 认领一把 `gw_` key**（无凭据；
默认 20 万 token / 30 天；每 IP 每天只有 5 把，见 `src-tauri/src/pixie_gateway.rs` 模块注释）。
在模拟器/测试机上做「全新安装 + 首启」的每一次，都会从**生产网关**真实认领一把——2026-12-28
一天就因此烧掉 2 把。给本地测试包加编译期开关，让它指向一个连不上的地址，首启领不到 key 即可。

## 开关定义

网关主、备两个地址（`pixie_gateway.rs` 的 `PRIMARY_URL` / `FALLBACK_URL`）支持**编译期**
环境变量覆盖：

| 变量 | 覆盖 | 默认（不设时） |
| --- | --- | --- |
| `PIXIE_GATEWAY_PRIMARY_URL` | 主地址 | `https://gateway.1forgen.site` |
| `PIXIE_GATEWAY_FALLBACK_URL` | 备地址 | `https://model-gateway.needle.workers.dev` |

- 变量经 `option_env!` 在**编译时**读取并冻结进二进制。**运行时**没有任何途径（环境变量、
  配置文件、系统属性）能改地址——正式包一经编出，说话对象就固定了。
- **不设变量编出来的两个地址与原生产地址逐字相同**，正式包行为不变。
- 测试地址必须**连不上**：规定唯一合法测试地址为 `https://127.0.0.1:9/`（端口 9 是 discard，
  TCP 直接被拒）。**不得指向任何真实网关**。

## 本地测试包怎么编

```bash
PIXIE_GATEWAY_PRIMARY_URL=https://127.0.0.1:9/ \
PIXIE_GATEWAY_FALLBACK_URL=https://127.0.0.1:9/ \
corepack pnpm tauri android build --apk --target aarch64
```

试用包的其余临时改动（applicationId 后缀、`Pixie 试` label、debug 签名）照现行流程走，
与本开关无关。模拟器首启的验证步骤见下面「模拟器验证清单」。

## 编出来怎么验

1. **静态**：测试包的 so 里应有测试地址、没有生产地址（与正式包正好相反）：

   ```bash
   APK=<测试包.apk>
   unzip -p "$APK" 'lib/*/*.so' | grep -ac "127.0.0.1:9"        # ≥ 1
   unzip -p "$APK" 'lib/*/*.so' | grep -ac "gateway.1forgen.site" # = 0
   ```

2. **模拟器首启**：只证一件事——**没领到 key**。正式类型的包 Rust 日志不进 logcat
   （2026-12-29 实测），运行层证据不靠日志，分两层看：
   - **地址编对了**：靠第 1 步的静态 grep（产物层证据）。
   - **运行层只证没领到 key**：模拟器用 `emulator -dns-server 127.0.0.1` 启动并**全程保持**
     （两个网关域名都解析不了，但 10.0.2.2 等数字地址不受影响）；**装包前先取证**域名确实
     解析不了，例：`adb shell ping -c1 gateway.1forgen.site` 与
     `adb shell ping -c1 model-gateway.needle.workers.dev` 都应秒回 `Unknown host`；
     装完第一次启动，设置页的「AI 服务」行应显示**「未就绪」**（2026-12-29 10:51 在带
     开关的包上量到），不得出现「已自动配置」类文案。欢迎页不作为判据（其表现
     2026-12-29 未量到，不写成预期）。
3. **正式包反向核对**：`bash scripts/check-gateway-addresses.sh`（接在
   `.github/workflows/android-release.yml` 的构建步骤之后，上传/发布产物之前跑；
   本地出正式包后也手动跑一次）。它验证每个非 debug 包（APK 的 `lib/*/*.so`、
   AAB 的 `base/lib/*/*.so`）**含两个生产域名**、so+dex **不含 `127.0.0.1:9`**，且
   检查环境本身不得带 `PIXIE_GATEWAY_*`——任何一条不满足即失败。

## 正式包纪律

- **CI 的正式构建流程（android-release.yml）不设、也不许设这两个变量**；新增的
  `check-gateway-addresses.sh` 会在产物层面兜底：只要有人把变量带进正式构建，
  so 里就没有生产地址，检查必红。
- 单元测试（`cargo test`，CI 的 Rust job 会跑）：
  - `gateway_urls_default_to_production_when_env_unset`——不设变量时两个常量等于生产
    地址（**前提：编译测试时没设变量**；设了它就红，这正是绊线设计——防止把测试构建
    当正式构建）；
  - `gateway_url_resolution_prefers_the_override_when_present`——覆盖分支取变量值。
  - 测不了的部分：`option_env!` 在本 crate 编译期冻结，**同一份测试二进制无法同时
    覆盖「设了变量」的端到端情形**；该分支的解析逻辑由 `gateway_url` 单测覆盖，
    真实设变量的端到端验证靠上面第 1、2 步在产物上做。

## 模拟器验证清单

构建窗口与资源（数据盘、模拟器、与管家 001 的约定）按当时的团队规则另行安排，不在本文档；
这里只列技术步骤：

1. `cargo test --manifest-path src-tauri/Cargo.toml` 全绿（**不带变量跑**，含
   `gateway_urls_*` 两条——设了变量它们会红，这正是绊线设计）。
2. 编带开关的 arm64 测试包 → 上面「编出来怎么验」第 1 步静态 grep 过 → 按第 2 步在
   模拟器上验证。
3. 若同一窗口也要出正式包：不带变量重编 → `bash scripts/check-gateway-addresses.sh`
   过关再上传/发布。

## 出包纪律与已踩的坑（2026-12-29）

- **出包只走 Tauri CLI 的标准流程**（`pnpm tauri android build …`）。
- **为跑单测打的桩文件，出包前必须撤掉**：出包前 `git status` 必须干净。
- **新 worktree 的 `gen/android` 缺不入库的生成文件，出包前要让 tauri 的构建脚本重新生成**：
  `generated/` 下的 Kotlin 文件全部不入库。`TauriActivity.kt` 由 tauri crate 的 build.rs
  在 **Rust 编译期**从模板渲染写入（`…/tauri-2.11.5/build.rs:292-320`，模板在
  `…/tauri-2.11.5/mobile/android-codegen/TauriActivity.kt`，输出目录 =
  `WRY_ANDROID_KOTLIN_FILES_OUT_DIR`）；同一段脚本还会把官方 keep 规则渲染成
  `app/proguard-tauri.pro`（build.rs:324-333，`app/.gitignore` 本来就列了它，由
  `app/build.gradle.kts` 的 `fileTree(".") { include("**/*.pro") }` 自动吃进）。两段都
  有环境变量门控（`WRY_ANDROID_KOTLIN_FILES_OUT_DIR` / `TAURI_ANDROID_PROJECT_PATH`），
  变量缺失时**静默跳过**。干净 worktree 直接出包会在 `:app:compileUniversalReleaseKotlin`
  死于 `Unresolved reference 'TauriActivity'`（2026-12-29 实测，1m24s 即败）。
- **release 包一启动就崩，R8 删了 `getPluginManager`——根因已查清（2026-12-29 实测）**。
  特征链：装上启动秒退无 UI；logcat `PluginInitialization(…, "jni error: Java exception
  was thrown")` panic + `NoSuchMethodError: … getPluginManager` + SIGABRT "crashed
  quickly"。官方本来为这个方法专门写了 keep 规则（`tauri-2.11.5/mobile/proguard-tauri.pro`
  模板，`-keep class <包名>.TauriActivity { public app.tauri.plugin.PluginManager
  getPluginManager(); }`，由 build.rs 在构建期渲染成 `app/proguard-tauri.pro`）——**本地
  出的包缺了这个文件，R8 才删的方法**。根因（全部量到，文件/行号见括号）：
  共享 `CARGO_TARGET_DIR`（指向另一工作区的热 target）→ tauri 的 build script 指纹已
  满足不再重跑（指纹声明的两个监视路径：registry 的 android-codegen 目录
  build.rs:304、**上一个工作区**的 `generated/TauriActivity.kt` build.rs:320——实锤在
  `target/aarch64-linux-android/release/build/tauri/*/run/stdout` 第 8-9 行，脚本运行
  目录 mtime 12-28 10:48 vs 库指纹 mtime 12-29 09:38）→ `app/proguard-tauri.pro` 与
  `generated/TauriActivity.kt` 都没写进新工作区 → 前者缺失导致 R8 删方法（崩溃），后者
  缺失导致 Kotlin 编译失败（1m24s 那次）。wry 的 build.rs 没这个问题：它声明了
  `rerun-if-env-changed`（wry-0.55.1/build.rs:20-22），环境变量一换就重跑，所以 wry 的
  9 个文件每次都补。CI/GitHub 永不崩：全新检出的 `generated/` 不存在 → 指纹声明的路径
  缺失 → 脚本必重跑 → 两个文件每次都重新生成（诊断 run 52438630345 的包无任何 keep
  规则、dex 里有该方法）。手抄进工作区的那份 `TauriActivity.kt` 内容与模板渲染结果
  逐字节相同（已 diff），**内容无罪；`cp` 掩盖了缺文件的表象，没解决 `proguard-tauri.pro`
  缺失**。本地要出这类包必须让脚本重跑（不共享 target，或清 tauri 的 build-script
  指纹），出包前核验 `app/proguard-tauri.pro` 存在且含 `getPluginManager` 规则、
  `usage.txt` 里没有该方法。e542189 的 `-keep class com.pixie.app.** { *; }` 是绕过，
  标准构建不需要，不往上并。
- **在本地出包流程按上述修复并复测通过之前，测试包只从 GitHub 标准流程出**（照
  `story-g-gh-testbuild` 分支上诊断 workflow 的做法）；这些 worktree 本地出的 release
  包不发给任何人，包括主人。
