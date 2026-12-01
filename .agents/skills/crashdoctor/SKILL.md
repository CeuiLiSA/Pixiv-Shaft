---
name: crashdoctor
description: >-
  [Pixiv-Shaft] 只诊断并修复最新正式版本的线上 Firebase Crashlytics 崩溃与 ANR：
  自动从 app/build.gradle 锁定最新正式版，通过 Service Account 拉取 Crashlytics 日志，
  筛选根因明确且属官方代码的可修项，完成最小根因修复、回归单测、自检与编译/Lint 校验。
  当用户调用 /crashdoctor、$crashdoctor，或要求排查/修复最新线上版本崩溃日志时使用。
---

# crashdoctor — 最新版本线上崩溃诊断与修复

形状：**锁最新版本 → 拉取日志 → 分诊筛噪 → 钉死根因 → 最小修 + 补测 → 工程自检 → 校验 → 落地汇报**。

## 核心约束

1. **只诊断修复最新正式版本**：默认从 `app/build.gradle` 读取当前 `versionName` 与 `versionCode`，拼成精确的 Crashlytics `displayName`（如 `4.9.11 (43800)`）并锁定正式包 `ceui.pixiv.pshaft`。**不拉取也不发散去修历史旧版本、`-wear*` 等实验后缀版或 debug 包**（除非用户显式指定版本号）。
2. **只修问题明显、方案明确的官方包缺陷**：外部自编分支类、三方重打包注入类、无有效堆栈的空闲 ANR、孤立旧 ROM 内存耗尽，明确写出排除依据，不盲打补丁。
3. **不吞异常、不留隐患**：修根因不修症状；所有异步与 catch 路径必须放行 `CancellationException`；禁止为了兜底在无关层加宽泛 `try-catch`。
4. **严格隔离工作区**：不触碰其他会话的在编 WIP 文件；若混合工作区被他人半编辑文件阻断编译，用干净的临时 `git worktree` 验证本次补丁；提交时按显式路径分原子 commit，绝不 `git add -A`。
5. **不泄露凭据**：绝不在仓库、日志或回复中输出 Service Account 私钥内容。

---

## Phase 1 — 锁定最新版本并拉取 Crashlytics 日志

直接使用配套的零依赖 Node.js 脚本 [fetch_crashlytics.mjs](./scripts/fetch_crashlytics.mjs)（内置 RS256 JWT 签发与重试，自动读取 `app/build.gradle` 与 `app/src/release/google-services.json`）：

```bash
# 1. 核对最新正式版事件概览
node .agents/skills/crashdoctor/scripts/fetch_crashlytics.mjs versions --filter "$(sed -nE 's/.*versionName[[:space:]]+"([^"]+)".*/\1/p' app/build.gradle | head -n1)"

# 2. 拉取最新正式版全部 FATAL / ANR 完整分诊报告（含首现版本、设备/OS、堆栈与 ANR 持锁线程）
node .agents/skills/crashdoctor/scripts/fetch_crashlytics.mjs report
```

- **凭据查找顺序**：`--key <path>` > 环境变量 `CRASHDOCTOR_SA_KEY` > 自动扫描 `$HOME/keys/pixiv-shaft/*.json` 中 `project_id == "pixiv-shaft"` 且 `client_email` 以 `firebase@` 开头的 Service Account JSON。
- 如缺密钥、网络失败或权限报错，直接停止并如实报告，不绕过限制。
- 若最新正式版事件数为 0，或仅需只看列表先扫一眼，可用 `issues` 子命令。

---

## Phase 2 — 分诊筛噪（Triage）

逐条核对脚本输出的全部 issue，明确分成两类：

### 纳入修复（必须同时满足）
- 堆栈落在官方仓代码或官方直接依赖的可控调用路径内；
- 能定位到明确触发路径与根因，且存在最小、无副作用的清晰修法；
- 确认当前 `classic` 最新代码尚未修复：先查该版本发布提交后的改动 `git log --oneline <release_commit>..HEAD -- <相关路径>`。
- 同一根因被 Crashlytics 拆成多条 issue（如同一主线程阻塞栈命中不同分组）合并跟踪，一次修全。

### 明确排除（记录证据，不动代码）
- **不在本仓的类/包**：外部实验分支（如 `ceui.pixiv.wearos.*`）或三方重打包注入（如 `RpInterceptor` / `RpAes`）——用 `grep -rn` 与 `git log --all` 核实不存在后排除。
- **主线程空闲的未知 ANR**：`main` 线程停在 `MessageQueue.nativePollOnce`（Crashlytics 常因 `Shaft.onCreate` 的 `Looper.loop()` 兜底帧将其归组到 `Shaft`）且无有效阻塞栈。
- **孤立低配/旧 ROM 系统崩溃**：单次事件、堆栈全在系统框架层且无明确应用侧单点诱因（如旧 ROM 水波纹 OOM）。

---

## Phase 3 — 追代码路径与钉死根因

对每条纳入修复的 issue：

1. **读完整文件与上下文**，不只看报错那一行；翻 `git log --oneline -n 10 -- <file>` 避免把上一个修好的 bug 修回来。
2. **查全调用方与 V2/V3 姐妹路径**：
   - V2 在 `ceui/lisa/`，V3 在 `ceui/pixiv/`；公共入口（下载、搜索、Toast、DB 等）改动前必须 `grep -rn` 搜全调用点，确认旁路行为未回归。
3. **三方库崩溃必须核验真实源码**：直接用 `find ~/.gradle/caches -name "*<lib>*-sources.jar"` + `unzip -p` 读库源码和 AAR `AndroidManifest.xml`，不凭印象猜实现。
4. 动手前能用一句话钉死根因：「`file:line` 在 Z 条件下做了 X，导致 Y」。

---

## Phase 4 — 最小修复与回归单测

- **改动范围 = 根因范围**，不夹带顺手重构或格式化；删代码顺手清掉失效 import。
- **常见高发根因修法约束**：
  - **主线程 SAF / 磁盘 / DB 阻塞 ANR**：用 `JavaAsync.run` / `JavaAsync.runDetached`（Java 侧）或 `withContext(Dispatchers.IO)`（Kotlin 侧）切 IO 线程。
  - **用户触发的落库 / 入队动作**：用 `JavaAsync.runDetached`（而非绑在页面 `lifecycleScope` 上），避免点完立刻返回/关页时静默取消用户操作；UI 弹窗/刷新回主线程后显式检查 `WeakReference`、`!isFinishing() && !isDestroyed()` 或 `getView() != null`。
  - **跨线程写实体**：传入不可变或显式拷贝后的快照，避免主线程原地改对象与 IO 线程并发读写；多次异步加载加代次号（不同区块互不误杀）防旧结果回写覆盖新状态。
  - **minSdk 24 / compileSdk 36**：调用新平台 API 必须有 `Build.VERSION.SDK_INT` 守卫（lint `NewApi` 为 fatal）。
- **补回归单测**：每个独立根因尽量补 1 组高信号 Robolectric / JVM 单测（如：Room 故意不调 `allowMainThreadQueries()` 强断言主线程零查询、断言 SAF 探针离主线程且宿主销毁不丢任务/不崩、拦截并还原 `Toaster.getInterceptor()` 并在 `tearDown` 销毁 `ActivityController` 保持测试隔离）。

---

## Phase 5 — 上线前工程自检（自我反驳）

修完后停下来，仅针对**本轮自己改过的文件**逐项反驳检查（不要卷入他人 WIP）：

1. **崩溃与生命周期**：异步回调回来时 Activity/Fragment/View 是否已销毁？有无强引用泄漏？`CancellationException` 是否放行？
2. **时序与并发**：连点、快速退页、乱序返回、主线程与 IO 线程共享可变对象是否都安全？
3. **旁路与调用方**：修改公共方法或全局初始化（如 `Shaft.onCreate`、`IllustDownload.check`）后，是否逐个核对过全部调用方与既有单测？
4. **测试隔离**：新增单测是否清理静态状态（`Shaft.sSettings`、`AppDatabase`、`DownloadsRegistry`、`Toaster` 拦截器、`ShadowDialog`）与销毁宿主？

确认的新问题当场最小修掉，不留已知隐患。

---

## Phase 6 — 编译、单测与 Lint 校验

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :app:compileGithubDebugKotlin :app:testGithubDebugUnitTest --tests "<相关测试类>"
./gradlew :app:lintGithubDebug
```

- **混合工作区阻断处理**：若主工作区存在其他会话的半编辑文件导致编译失败，**绝不修改或暂存他人文件**；改为基于 `HEAD` 创建临时 detached `git worktree`，仅拷入 `local.properties`（及存在的 `keystore.properties`）和本轮改动的文件，在干净 worktree 中跑完上述三项校验并在退出时用 `trap` 自动 `git worktree remove --force` 清理。
- 未运行的任务（如真机渲染）必须明写「未运行（原因）」。

---

## Phase 7 — 落地与收尾汇报

- **何时 commit / push**：
  - 用户明确要求提交/推送，或已授权直接落 `classic` 时才执行；否则保留在工作区等用户确认。
  - 提交前先 `git fetch origin classic` 核对远端进展；确认远端新提交与本地所有脏文件零重叠后 `git merge --ff-only origin/classic`。
  - 按独立根因拆分原子 commit，遵循 `fix(<scope>): 中文一句话`，只用显式路径 `git add -- <file1> <file2>`，每次提交前核验 `git diff --cached --name-status` 与 `git diff --cached --check`，确认零无关文件、零空白问题后再 `git commit` 和 `git push origin classic`。
- **汇报结构**：
  1. **拉取概览**：目标版本、总 issue / 事件数、实际拉取时间范围。
  2. **已修清单**：每条写清 Issue ID、一句话根因（`file:line`）、修法及姐妹路径核对。
  3. **排除清单**：未修 issue 的具体依据（非官方代码 / 孤立 ROM 异常 / 空闲未知 ANR 等）。
  4. **校验与落地**：列出实际跑过的 Gradle 任务结果（若用隔离 worktree 校验一并说明）及 commit SHA / 推送状态。
