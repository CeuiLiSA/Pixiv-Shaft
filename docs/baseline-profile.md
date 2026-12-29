# Baseline Profile & Startup Profile 运维说明

本仓已接入 `:baselineprofile` 模块（`androidx.baselineprofile` 1.5.0）与运行时 `androidx.profileinstaller:1.4.1`，并开启 R8 `dexLayoutOptimization = true`：

- **Baseline Profile（`baseline-prof.txt`）**：在安装阶段指导 ART 预先 AOT 编译冷启动与核心浏览路径的热点方法，减少首次启动和滑动卡顿。
- **Startup Profile（`startup-prof.txt`）**：在 Release 构建期指导 R8 将 `Shaft` / Hilt 启动链与 `MainActivity` 首屏类优先排进主 `classes.dex`，减少冷启动 DEX 页缺页开销。
- **构建隔离**：`app/build.gradle` 配置了 `automaticGenerationDuringBuild = false`，常规 CI 与 Release 打包直接复用入库的 profile 文件，不依赖真机/模拟器。

## 生成并更新 Profile（提交进 Git）

1. **推荐：使用 Gradle Managed Device（不碰个人手机数据）**

   - ARM64 主机（Apple Silicon / Mac Studio）：
     ```sh
     ./gradlew :app:generateGithubBaselineProfile
     ```
   - x86_64 主机（Linux / Intel）：
     ```sh
     ./gradlew :app:generateGithubBaselineProfile -PSHAFT_TEST_ABI=x86_64
     ```

2. **使用专用 API 33+ 测试真机**（⚠️ 请勿在装有个人正式版 `ceui.pixiv.pshaft` 数据的主力机上执行，生成过程会安装 `nonMinifiedRelease` 变体）：
   ```sh
   ./gradlew :app:generateGithubBaselineProfile -Pshaft.baselineprofile.useConnectedDevices=true
   ```

生成产物会合并写入 `app/src/main/generated/baselineProfiles/`（`baseline-prof.txt` 与 `startup-prof.txt`，`github` 与 `google` 渠道共享），核对 diff 后随版本提交即可。

## 验证冷启动收益（Macrobenchmark）

在专用物理测试机上对比无预编译与启用 Baseline Profile 的冷启动耗时：

```sh
./gradlew :baselineprofile:connectedGithubBenchmarkReleaseAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=ceui.pixiv.baselineprofile.StartupBenchmarks
```
