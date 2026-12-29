package ceui.pixiv.sticker

import java.net.URI

/** Independent remote sticker pack sources, each installed and gated on demand. */
enum class StickerSource {
    SHAFT_CHAN,
    WEAVER,
}

data class StickerVersion(val name: String, val version: String)
data class StickerVersions(val list: List<StickerVersion>)
data class StickerResource(val width: Int, val height: Int, val url: String)
data class StickerMedia(val baseUrl: String, val resourceList: List<StickerResource>)
data class Sticker(val stickerId: Long, val name: String, val media: StickerMedia)
data class StickerGroup(val name: String, val stickerList: List<Sticker>)
data class StickerPackage(
    val width: Int,
    val height: Int,
    val url: String,
    val path: String,
    val size: Long,
    val sha256: String,
)
data class StickerPack(
    val pkgList: List<StickerPackage>,
    val groupList: List<StickerGroup>?,
    val stickerList: List<Sticker>?,
) {
    // Weaver duplicates animation's first group into the legacy flat list.
    fun stickers(): List<Sticker> =
        (groupList.orEmpty().flatMap { it.stickerList } + stickerList.orEmpty()).distinctBy { it.stickerId }
}

/** Remote JSON contract for first-party CDN sticker packs hosted on dl.pixshaft.com. */
data class RemoteStickerResource(val width: Int, val height: Int, val path: String?)
data class RemoteStickerEntry(
    val stickerId: Long,
    val key: String?,
    val name: String?,
    val resources: List<RemoteStickerResource>?,
)
data class RemoteStickerPackage(val url: String?, val size: Long, val sha256: String?)
data class RemoteStickerCatalog(
    val schemaVersion: Int,
    val packId: String?,
    val version: String?,
    val title: String?,
    val baseUrl: String?,
    val pkg: RemoteStickerPackage?,
    val stickers: List<RemoteStickerEntry>?,
) {
    fun toStickerCatalog(): StickerCatalog {
        require(schemaVersion == 1) { "Unsupported remote sticker schema version: $schemaVersion" }
        val resolvedPackId = requireNotNull(packId) { "Missing remote sticker packId" }
        require(resolvedPackId == StickerCatalog.SHAFT_CHAN_TYPE) { "Unexpected remote sticker pack: $resolvedPackId" }
        val resolvedVersion = requireNotNull(version?.takeIf { it.isNotBlank() }) { "Missing remote sticker version" }
        val resolvedBaseUrl = requireNotNull(baseUrl?.takeIf { it.isNotBlank() }) { "Missing remote sticker baseUrl" }
        val resolvedPkg = requireNotNull(pkg) { "Missing remote sticker package" }
        val pkgUrl = requireNotNull(resolvedPkg.url?.takeIf { it.isNotBlank() }) { "Missing remote sticker package URL" }
        val pkgSha256 = requireNotNull(resolvedPkg.sha256?.takeIf { it.isNotBlank() }) { "Missing remote sticker package sha256" }
        val entries = requireNotNull(stickers?.takeIf { it.isNotEmpty() }) { "Empty remote sticker pack" }

        val converted = entries.map { entry ->
            require(StickerCatalog.isShaftChanStickerId(entry.stickerId)) {
                "Invalid Shaft-chan sticker ID: ${entry.stickerId}"
            }
            val rawResources = requireNotNull(entry.resources?.takeIf { it.isNotEmpty() }) {
                "Missing resources for sticker ${entry.stickerId}"
            }
            val resources = rawResources.map { resource ->
                val relPath = requireNotNull(resource.path) { "Missing remote sticker asset path" }
                require(StickerCatalog.isSafeCdnArchivePath(relPath, resource.width)) {
                    "Invalid remote sticker asset path: $relPath"
                }
                StickerResource(
                    width = resource.width,
                    height = resource.height,
                    url = "https://${StickerCatalog.CDN_HOST}/$relPath",
                )
            }
            val label = entry.name?.takeIf { it.isNotBlank() }
                ?: entry.key?.takeIf { it.isNotBlank() }
                ?: entry.stickerId.toString()
            Sticker(
                stickerId = entry.stickerId,
                name = label,
                media = StickerMedia(baseUrl = resolvedBaseUrl, resourceList = resources),
            )
        }
        val archive = StickerPackage(
            width = 512,
            height = 512,
            url = pkgUrl,
            path = "",
            size = resolvedPkg.size,
            sha256 = pkgSha256,
        )
        return StickerCatalog(
            versions = StickerVersions(listOf(StickerVersion(StickerCatalog.SHAFT_CHAN_TYPE, resolvedVersion))),
            packs = mapOf(
                StickerCatalog.SHAFT_CHAN_TYPE to StickerPack(
                    pkgList = listOf(archive),
                    groupList = listOf(StickerGroup(title?.takeIf { it.isNotBlank() } ?: resolvedPackId, converted)),
                    stickerList = null,
                ),
            ),
        ).also { it.validate(StickerSource.SHAFT_CHAN) }
    }
}

data class StickerCatalog(val versions: StickerVersions, val packs: Map<String, StickerPack>) {
    fun packages(): List<StickerPackage> = packs.values.flatMap { it.pkgList }.distinctBy { it.url }

    fun validate(source: StickerSource = StickerSource.WEAVER) {
        when (source) {
            StickerSource.WEAVER -> validateWeaver()
            StickerSource.SHAFT_CHAN -> validateShaftChan()
        }
    }

    private fun validateWeaver() {
        require(versions.list.map { it.name }.toSet() == TYPES.toSet()) { "Incomplete sticker versions" }
        require(versions.list.size == TYPES.size && versions.list.all { it.version.isNotBlank() })
        require(packs.keys == TYPES.toSet()) { "Incomplete sticker catalog" }
        val entries = packs.values.flatMap { it.pkgList }
        entries.groupBy { it.url }.values.forEach { require(it.distinct().size == 1) { "Conflicting shared ZIP" } }
        for (pack in packs.values) {
            require(pack.pkgList.map { it.width }.toSet() == setOf(64, 128)) { "Missing ZIP resolution" }
            require(pack.stickers().isNotEmpty()) { "Empty sticker pack" }
            pack.stickers().forEach { require(it.stickerId > 0 && it.media.resourceList.isNotEmpty()) }
        }
        for (pkg in entries) {
            require(pkg.size in 1..MAX_ZIP_BYTES && pkg.sha256.matches(SHA256_REGEX)) { "Missing ZIP integrity information" }
            val uri = URI(pkg.url)
            require(isAllowedWirePackageUri(uri, pkg.sha256)) { "Invalid sticker package URL" }
            require(pkg.path.matches(Regex("(?:emoji|sticker/animation)/(?:64|128)"))) { "Invalid sticker package path" }
        }
    }

    private fun validateShaftChan() {
        require(versions.list.size == 1 && versions.list.single().name == SHAFT_CHAN_TYPE && versions.list.single().version.isNotBlank()) {
            "Incomplete Shaft-chan sticker version"
        }
        require(packs.keys == setOf(SHAFT_CHAN_TYPE)) { "Incomplete Shaft-chan sticker catalog" }
        val pack = packs.getValue(SHAFT_CHAN_TYPE)
        require(pack.pkgList.size == 1) { "Expected single Shaft-chan archive package" }
        val pkg = pack.pkgList.single()
        require(pkg.size in 1..MAX_ZIP_BYTES && pkg.sha256.matches(SHA256_REGEX)) { "Missing Shaft-chan ZIP integrity information" }
        require(pkg.path.isEmpty()) { "Unexpected Shaft-chan package root prefix" }
        require(isAllowedCdnPackageUri(URI(pkg.url))) { "Invalid Shaft-chan package URL" }
        val stickers = pack.stickers()
        require(stickers.isNotEmpty()) { "Empty Shaft-chan sticker pack" }
        require(stickers.map { it.stickerId }.distinct().size == stickers.size) { "Duplicate Shaft-chan sticker IDs" }
        for (sticker in stickers) {
            require(isShaftChanStickerId(sticker.stickerId)) { "Out-of-range Shaft-chan sticker ID" }
            val widths = sticker.media.resourceList.map { it.width }.toSet()
            require(widths.containsAll(SHAFT_CHAN_SIZES)) { "Missing Shaft-chan resolution tiers" }
            sticker.media.resourceList.forEach { resource ->
                val rel = URI(resource.url).path?.removePrefix("/").orEmpty()
                require(isSafeCdnArchivePath(rel, resource.width)) { "Invalid Shaft-chan resource path" }
            }
        }
    }

    companion object {
        val TYPES = listOf("customized", "static", "animation")
        const val SHAFT_CHAN_TYPE = "shaft-chan"
        val SHAFT_CHAN_SIZES = setOf(128, 256, 512)
        const val SHAFT_CHAN_ID_MIN = 900_001_000_001L
        const val SHAFT_CHAN_ID_MAX = 900_001_000_999L
        const val CDN_HOST = "dl.pixshaft.com"
        const val SHAFT_CHAN_PATH_PREFIX = "/stickers/shaft-chan/"
        const val SHAFT_CHAN_CATALOG_URL = "https://$CDN_HOST${SHAFT_CHAN_PATH_PREFIX}catalog.json"
        const val COS_HOST = "shaft-1300933917.cos.ap-osaka.myqcloud.com"
        const val PUBLIC_STORAGE_HOST = "api.pixshaft.com"
        const val PUBLIC_STORAGE_PREFIX = "/pixshaft-public/public/stickers/"
        const val MAX_ZIP_BYTES = 128L * 1024 * 1024
        private val SHA256_REGEX = Regex("[a-f0-9]{64}")
        private val SAFE_ARCHIVE_PATH_REGEX = Regex("(?:128|256|512)/[a-z0-9_.-]+\\.(?:webp|png)")

        fun isShaftChanStickerId(stickerId: Long): Boolean =
            stickerId in SHAFT_CHAN_ID_MIN..SHAFT_CHAN_ID_MAX

        fun sourceFor(stickerId: Long): StickerSource =
            if (isShaftChanStickerId(stickerId)) StickerSource.SHAFT_CHAN else StickerSource.WEAVER

        internal fun isSafeCdnArchivePath(path: String, width: Int): Boolean =
            path.startsWith("$width/") && ".." !in path && SAFE_ARCHIVE_PATH_REGEX.matches(path)

        internal fun isAllowedCdnPackageUri(uri: URI): Boolean {
            if (uri.scheme != "https" || uri.port != -1 || uri.userInfo != null || uri.query != null || uri.fragment != null) {
                return false
            }
            val path = uri.path ?: return false
            val rawPath = uri.rawPath ?: return false
            return uri.host == CDN_HOST &&
                rawPath == path &&
                '%' !in rawPath &&
                path.startsWith(SHAFT_CHAN_PATH_PREFIX) &&
                path.endsWith(".zip") &&
                ".." !in path &&
                "//" !in path
        }

        /**
         * Wire/cache identity validation only; ZIP bytes are never fetched from [pkg.url]
         * (see [StickerDownloadSource], which resolves GitHub release assets by sha256).
         * Accepts both legacy Osaka COS URLs (persisted on older installs) and current
         * Singapore public-storage URLs rewritten by `STICKER_PACKAGE_ORIGIN`.
         */
        internal fun isAllowedWirePackageUri(uri: URI, sha256: String): Boolean {
            if (uri.scheme != "https" || uri.port != -1 || uri.userInfo != null || uri.fragment != null) return false
            val path = uri.path ?: return false
            if (!path.endsWith(".zip")) return false
            return when (uri.host) {
                COS_HOST -> uri.query == null && path.startsWith("/public/stickers/")
                PUBLIC_STORAGE_HOST -> path.startsWith(PUBLIC_STORAGE_PREFIX) &&
                    (uri.query == null || uri.query == "v=${sha256.take(16)}")
                else -> false
            }
        }
    }
}

/** A dedicated Glide model: never a URL and never eligible for a network loader. */
data class LocalSticker(val stickerId: Long, val generation: String, val resourceSize: Int = 128)
