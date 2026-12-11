package ksp.patch

import java.io.File

public object ShaftKspIncrementalHook {

    private const val SIG_FILE_NAME = "shaft-ksp-sigs.tsv"

    @JvmStatic
    public fun filterKnownModified(
        anyChangesWildcard: File,
        baseDir: File,
        cachesDir: File,
        knownModified: List<File>,
        knownRemoved: List<File>,
        changedClasses: List<String>,
    ): List<File> {
        if (knownModified.isEmpty() && knownRemoved.isEmpty()) {
            return knownModified
        }

        val cachesUpToDate = File(cachesDir, "caches.uptodate").exists()
        val sigFile = File(cachesDir, SIG_FILE_NAME)
        val sigMap = loadSigMap(sigFile)
        var sigMapDirty = false

        for (removed in knownRemoved) {
            val key = toKey(baseDir, removed)
            if (sigMap.remove(key) != null) {
                sigMapDirty = true
            }
        }

        val isFullRebuild = !cachesUpToDate || knownModified.any { it == anyChangesWildcard }
        if (isFullRebuild) {
            for (file in knownModified) {
                if (file == anyChangesWildcard || !isSupportedSource(file) || !file.isFile) continue
                val key = toKey(baseDir, file)
                val sig = try {
                    SourceSignatureExtractor.compute(file).declHash
                } catch (e: Exception) {
                    null
                } ?: continue
                if (sigMap.put(key, sig) != sig) {
                    sigMapDirty = true
                }
            }
            if (sigMapDirty) {
                saveSigMap(sigFile, sigMap)
            }
            return knownModified
        }

        val filtered = ArrayList<File>(knownModified.size)
        var skippedCount = 0
        for (file in knownModified) {
            if (!isSupportedSource(file) || !file.isFile) {
                filtered.add(file)
                continue
            }
            val key = toKey(baseDir, file)
            val sig = try {
                SourceSignatureExtractor.compute(file).declHash
            } catch (e: Exception) {
                null
            }
            if (sig == null) {
                filtered.add(file)
                continue
            }
            val prev = sigMap[key]
            if (prev != null && prev == sig) {
                skippedCount++
            } else {
                sigMap[key] = sig
                sigMapDirty = true
                filtered.add(file)
            }
        }

        if (sigMapDirty) {
            saveSigMap(sigFile, sigMap)
        }

        if (skippedCount > 0) {
            println("i: [ksp-patch] skipped $skippedCount non-ABI/body-only modified source(s)")
        }

        return filtered
    }

    private val ANDROID_R_DOT_REGEX = Regex(
        """^.+[./]R\.(anim|animator|array|attr|bool|color|dimen|drawable|font|fraction|id|integer|interpolator|layout|menu|mipmap|navigation|plurals|raw|string|style|styleable|transition|xml)$""",
    )

    @JvmStatic
    public fun filterChangedClasses(
        cachesDir: File,
        changedClasses: List<String>,
    ): List<String> {
        if (changedClasses.isEmpty()) return changedClasses
        val cachesUpToDate = File(cachesDir, "caches.uptodate").exists()
        if (!cachesUpToDate) return changedClasses

        val filtered = ArrayList<String>(changedClasses.size)
        var skippedRCount = 0
        for (cls in changedClasses) {
            if (isAndroidResourceClass(cls)) {
                skippedRCount++
            } else {
                filtered.add(cls)
            }
        }
        if (skippedRCount > 0) {
            println("i: [ksp-patch] skipped $skippedRCount Android R class change(s)")
        }
        return filtered
    }

    internal fun isAndroidResourceClass(name: String): Boolean {
        if (name.endsWith(".R") || name.endsWith("/R") || name == "R") return true
        if (name.contains(".R$") || name.contains("/R$")) return true
        return ANDROID_R_DOT_REGEX.matches(name)
    }

    @JvmStatic
    public fun seedIfMissing(baseDir: File, cachesDir: File, sourceFiles: Iterable<File>) {
        val sigFile = File(cachesDir, SIG_FILE_NAME)
        if (sigFile.isFile) return
        val candidates = sourceFiles.filter { isSupportedSource(it) && it.isFile }
        val entries = candidates.parallelStream()
            .map { file ->
                val key = toKey(baseDir, file)
                val sig = try {
                    SourceSignatureExtractor.compute(file).declHash
                } catch (e: Exception) {
                    null
                }
                if (sig != null) key to sig else null
            }
            .toList()
        val sigMap = LinkedHashMap<String, String>(entries.size)
        for (pair in entries) {
            if (pair != null) {
                sigMap[pair.first] = pair.second
            }
        }
        if (sigMap.isNotEmpty()) {
            saveSigMap(sigFile, sigMap)
        }
    }

    private fun isSupportedSource(file: File): Boolean {
        val ext = file.extension
        return ext.equals("kt", ignoreCase = true) ||
            ext.equals("kts", ignoreCase = true) ||
            ext.equals("java", ignoreCase = true)
    }

    private fun toKey(baseDir: File, file: File): String {
        return file.relativeToOrSelf(baseDir).path.replace('\\', '/')
    }

    private fun loadSigMap(sigFile: File): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!sigFile.isFile) return map
        runCatching {
            sigFile.forEachLine(Charsets.UTF_8) { line ->
                val tab = line.indexOf('\t')
                if (tab > 0 && tab + 1 < line.length) {
                    map[line.substring(0, tab)] = line.substring(tab + 1)
                }
            }
        }
        return map
    }

    private fun saveSigMap(sigFile: File, map: Map<String, String>) {
        runCatching {
            sigFile.parentFile?.mkdirs()
            val tmp = File(sigFile.parentFile, "$SIG_FILE_NAME.tmp")
            tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                for ((k, v) in map) {
                    writer.write(k)
                    writer.write('\t'.code)
                    writer.write(v)
                    writer.newLine()
                }
            }
            if (sigFile.exists()) {
                sigFile.delete()
            }
            tmp.renameTo(sigFile)
        }
    }
}
