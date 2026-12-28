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
与本开关无关。验证用（模拟器首启）的完整步骤见下面「下一轮构建窗口交接」。

## 编出来怎么验

1. **静态**：测试包的 so 里应有测试地址、没有生产地址（与正式包正好相反）：

   ```bash
   APK=<测试包.apk>
   unzip -p "$APK" 'lib/*/*.so' | grep -ac "127.0.0.1:9"        # ≥ 1
   unzip -p "$APK" 'lib/*/*.so' | grep -ac "gateway.1forgen.site" # = 0
   ```

2. **模拟器首启**：安装后第一次启动，`adb logcat | grep "\[gateway\]"` 应看到
   `[gateway] unreachable https://127.0.0.1:9/: …`（两个地址各一条），**不得**出现
   `[gateway] loaded saved key`；欢迎页应显示「还没领到钥匙：…」，**不得**出现
   「AI 服务已自动配置好」。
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

## 下一轮构建窗口交接（模拟器验证清单）

1. 数据盘 ≥ 12 GB（与另一队的约定）后才能构建；窗口与管家 001 约。
2. `corepack pnpm tauri android build --apk --target aarch64`（带上面两个变量 = 测试包；
   不带 = 正式地址，两条都编更稳）。
3. `cargo test --manifest-path src-tauri/Cargo.toml`：`gateway_urls_*` 两条新测试 +
   既有测试全绿（**不带变量跑**）。
4. 编带开关的 arm64 测试包 → 第 1 步静态 grep 过 → 装模拟器 → 首启看 logcat：
   `unreachable … 127.0.0.1:9` 两行 + 欢迎页「还没领到钥匙」，绝无「AI 服务已自动配置好」。
5. 若同窗口出正式包：不带变量重编 → `bash scripts/check-gateway-addresses.sh` 过关
   再上传。
