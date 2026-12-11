# KSP2 性能瓶颈排查与内部轻量补丁备忘

> 适用版本：Kotlin `2.2.21` · AGP `9.0.1` · Gradle `9.1.0` · KSP `2.3.15`（`KspAATask`）

## 1. 现象与实测数据

在 `:app:testGithubDebugUnitTest` 定向单测中，前置任务 `:app:kspGithubDebugKotlin` 出现以下典型耗时特征（总 CPU 利用率极低、几乎无磁盘 I/O）：

| 场景 | `:app:kspGithubDebugKotlin` 耗时 | 脏文件范围（`kspDirtySet.log`） |
|---|---:|---|
| 零改动复跑 | `0s` (`UP-TO-DATE`) | `0%` |
| 仅改 1 个零被依赖叶子文件（注释） | `~30s` | `0.06%` (1/1710) |
| 仅改公共类 `ObjectPool.kt` 1 行注释 | `2m 01s ~ 2m 02s` | `23.92%` (409/1710) |
| 资源 `strings.xml` 变更触发 `ceui.lisa.R.string` | `2m 07s` | `24.74%` (424/1710) |
| 跨分支切换触发 `classpathStructure` 变化 | `3m 51s ~ 4m 24s` | `100.00%` (1710/1710) |

## 2. 根因拆解

对 Gradle Daemon 抓取 `jstack` 线程栈显示，`:app:kspGithubDebugKotlin` 全程串行运行在单条 `"WorkerExecutor Queue"` 线程上，并非死锁或磁盘 I/O 卡顿，而是由三层叠加导致：

1. **PSI / Stub 解析（`KtFileStubBuilder.buildStubTree` / `PsiBuilderImpl`）**：对标脏文件构建完整 IntelliJ PSI/Stub 树。
2. **Kotlin Analysis API / FIR 单线程引擎（`PsiRawFirBuilder` / `LLFirFileBuilder` / `KaFirFileSymbol`）**：KSP 2.3.x 已移除 KSP1，直接将 81MB 的 IDE 级 standalone Analysis API（`symbol-processing-aa-embeddable`）塞入 Gradle Worker。由于 `MockProject` / `LLFirModuleResolveState` 非线程安全，整个解析过程只能单线程运行，且每次非早退执行都有 ~20~30s 的会话初始化固定成本。
3. **非 ABI 感知增量扩散 + 16 个处理器多轮扫描**：KSP 的 `IncrementalContextBase` 按文件级 `symbolLookups` 扩散脏集，不区分注释/方法体与声明 ABI；`:app` 同时挂载 Glide + Room + 14 个 Hilt 处理器共 16 个 Provider，极易把单文件改动放大为 409~1710 个文件的单线程重扫（`google/ksp #2282`、`google/dagger #4855` 均确认了 KSP2 相对 KSP1 的 1.5x~2x 退化）。

## 3. 已落地的内部轻量补丁（`shaft-ksp-patch-v4`）

为避免向仓库提交 81MB 二进制 jar，采用 `buildSrc` + 运行期 ASM 字节码注入方案：

- **[KspJarPatcher.kt](file:///R:/Pixiv-Shaft-1/buildSrc/src/main/kotlin/ksp/patch/KspJarPatcher.kt)**：
  - 在 `KspAATask` 懒解析 `kspClasspath` 时，对本地缓存的 `symbol-processing-aa-embeddable-2.3.15.jar` 注入钩子，输出带版本后缀的 `build/ksp-patched/symbol-processing-aa-embeddable-2.3.15-shaft-ksp-patch-v4.jar`（带版本号后缀以规避 Windows 下 Gradle Daemon `IsolatedClassLoaderCache` 的文件锁冲突）。
- **[SourceSignatureExtractor.kt](file:///R:/Pixiv-Shaft-1/buildSrc/src/main/kotlin/ksp/patch/SourceSignatureExtractor.kt)**：
  - 单遍词法扫描 `.kt` / `.java`，剥离注释、空白、不含 `@` 的函数/构造/getter/setter/`init` 的 `{ ... }` 方法体，以及不带 `@` 注解且无 `=` 表达式体的 `private fun (...) { ... }`，生成声明级 `declHash`（保留 class/object/interface 声明、注解、字段、签名、`= ...` 表达式体与含 `@` 的块）。
- **[ShaftKspIncrementalHook.kt](file:///R:/Pixiv-Shaft-1/buildSrc/src/main/kotlin/ksp/patch/ShaftKspIncrementalHook.kt)**：
  - 在 `IncrementalContextBase.<init>` 拦截 `knownModified`：当 `caches.uptodate` 有效且非全量重建时，对比 `cachesDir/shaft-ksp-sigs.tsv` 中的 `declHash`，跳过纯注释/方法体/无注解私有函数改动并打印 `i: [ksp-patch] skipped N non-ABI/body-only modified source(s)`，直接触发 KSP 2.3.15 的 `tryEarlyExitIfClean`（实测 `ObjectPool.kt` 注释改动由 `2m 02s` 降至 **`3s`**）。
  - 拦截 `changedClasses`：过滤 `*.R` / `*.R$*` / `*.R.<type>` 等 Android 资源类变更，避免 `strings.xml` 等资源改动标脏数百个 Kotlin 文件。
  - `KspAATask.doLast` 通过 `seedIfMissing` 并行预置基线签名。
- **[build.gradle](file:///R:/Pixiv-Shaft-1/build.gradle) & [gradle.properties](file:///R:/Pixiv-Shaft-1/gradle.properties)**：
  - 对非 `:app` 子模块的非 Release `KotlinCompile` 任务追加 `-Xno-source-debug-extension`（缓解 KSP #3279 上游行号变动触发 `:app` 全量 KSP）。
  - 开启 `ksp.classloader.cache.processors=true` 跨模块/跨构建复用处理器 ClassLoader。

## 4. 维护与排查提示

- **修改 `buildSrc` 补丁逻辑后**：同步递增 `KspJarPatcher.PATCH_VERSION`（例如 `v4` → `v5`），确保生成新文件名并刷新 Gradle Daemon 中的 `IsolatedClassLoaderCache`。
- **需要强制重置补丁签名基线时**：删除 `app/build/kspCaches/<variant>/shaft-ksp-sigs.tsv` 即可。
- **频繁跨分支开发**：由于 Gradle `FROM-CACHE` 会清空标记为 `@LocalState` 的 `kspCaches`，在同目录频繁来回切换含不同资源/子模块改动的分支仍可能触发全量 KSP；对长期并行分支建议使用固定 `git worktree` 隔离各自的 `kspCaches`。
