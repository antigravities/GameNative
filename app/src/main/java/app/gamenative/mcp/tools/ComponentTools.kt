package app.gamenative.mcp.tools

import android.content.Context
import app.gamenative.R
import app.gamenative.utils.ManifestComponentHelper
import app.gamenative.utils.downloader.CoreDriverDownloader
import app.gamenative.utils.downloader.DXWrapperDownloader
import app.gamenative.utils.downloader.GraphicsDriverDownloader
import com.winlator.contents.AdrenotoolsManager
import com.winlator.contents.ContentProfile.ContentType
import com.winlator.contents.ContentsManager
import com.winlator.xenvironment.ImageFs
import io.modelcontextprotocol.kotlin.sdk.server.Server
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Where a component on the device came from. */
private enum class Source(val label: String) {
    SYSTEM("system"),       // the device's own Vulkan driver
    BUNDLED("bundled"),     // shipped inside the APK (or extracted from it)
    DOWNLOADED("downloaded"), // fetched on demand into the app's download cache
    CONTENT("content"),     // installed content package (Contents manager)
    IMPORTED("imported"),   // user-imported Adrenotools driver
}

private data class Component(val version: String, val source: Source, val variant: String? = null)

private val ARCHIVE_SUFFIXES = listOf(".tar.xz", ".tzst", ".txz", ".zip")

private fun String.stripArchiveSuffix(): String =
    ARCHIVE_SUFFIXES.firstOrNull { endsWith(it) }?.let { removeSuffix(it) } ?: this

private fun Context.assetNames(dir: String): List<String> =
    runCatching { assets.list(dir)?.toList() }.getOrNull().orEmpty()

private fun File.fileNames(): List<String> =
    listFiles()?.filter { it.isFile && it.length() > 0 }?.map { it.name }.orEmpty()

/** Read-only tool listing the drivers, DXVK/VKD3D, Wine/Proton, Box64 and FEX builds on the device. */
fun Server.registerComponentTools(context: Context) {
    val appContext = context.applicationContext

    addTool(
        name = "list_installed_components",
        title = "List installed components",
        description = "Lists the emulation components actually present on the device, grouped as " +
            "graphicsDrivers, dxvk, vkd3d, wine (Wine and Proton), box64, wowbox64 and fexcore. " +
            "Each entry has version (as container configs refer to it) and source: bundled (in the " +
            "app), downloaded (download cache), content (installed content package), imported " +
            "(user-imported Adrenotools driver) or system. Versions that are only downloadable are " +
            "not included.",
        toolAnnotations = readOnly,
    ) {
        runTool("list_installed_components") {
            val groups = collectComponents(appContext)
            buildJsonObject {
                groups.forEach { (group, components) ->
                    put(
                        group,
                        JsonArray(
                            components.map { c ->
                                buildJsonObject {
                                    put("version", c.version)
                                    put("source", c.source.label)
                                    c.variant?.let { put("variant", it) }
                                }
                            },
                        ),
                    )
                }
            }
        }
    }
}

private fun collectComponents(context: Context): Map<String, List<Component>> {
    val contents = ContentsManager(context).apply { syncContents() }
    fun content(vararg types: ContentType): List<Component> = types.flatMap { type ->
        contents.getProfiles(type).orEmpty()
            .filter { it.remoteUrl == null } // installed, not merely listed remotely
            .map { Component(ManifestComponentHelper.installedProfileName(it), Source.CONTENT, type.toString()) }
    }

    // Graphics drivers
    val drivers = buildList {
        add(Component("System", Source.SYSTEM))
        AdrenotoolsManager(context).enumarateInstalledDrivers().forEach { add(Component(it, Source.IMPORTED)) }
        addAll(content(ContentType.CONTENT_TYPE_WRAPPER, ContentType.CONTENT_TYPE_TURNIP, ContentType.CONTENT_TYPE_VORTEK, ContentType.CONTENT_TYPE_VIRGL))
        File(context.filesDir, GraphicsDriverDownloader.GRAPHICS_DRIVER_CACHE_DIR).fileNames()
            .forEach { add(Component(it.stripArchiveSuffix(), Source.DOWNLOADED)) }
        File(context.filesDir, CoreDriverDownloader.CORE_DRIVERS_CACHE_DIR).fileNames()
            .forEach { add(Component(it.stripArchiveSuffix(), Source.DOWNLOADED, "core")) }
        // Legacy builds ship driver archives in the APK; modern builds have none here.
        context.assetNames("graphics_driver").forEach { add(Component(it.stripArchiveSuffix(), Source.BUNDLED)) }
    }

    // DXVK / VKD3D: bundled archives, download cache, content packages
    fun dxWrapper(type: String, contentType: ContentType): List<Component> {
        val prefix = "$type-"
        fun versions(names: List<String>) = names
            .filter { it.startsWith(prefix) && it.endsWith(".tzst") }
            .map { it.removePrefix(prefix).removeSuffix(".tzst") }
        return versions(context.assetNames("dxwrapper")).map { Component(it, Source.BUNDLED) } +
            versions(File(context.filesDir, DXWrapperDownloader.DXWRAPPER_CACHE_DIR).fileNames()).map { Component(it, Source.DOWNLOADED) } +
            content(contentType)
    }

    // Wine / Proton: built-ins only once extracted, plus installed content packages
    val wine = buildList {
        val imageFsRoot = ImageFs.find(context).rootDir
        context.resources.getStringArray(R.array.glibc_wine_entries)
            .filter { File(imageFsRoot, "opt/wine/bin").isDirectory }
            .forEach { add(Component(it, Source.BUNDLED, "glibc")) }
        context.resources.getStringArray(R.array.bionic_wine_entries)
            .filter { File(ImageFs.getSharedProtonDir(context), "$it/bin").isDirectory }
            .forEach { add(Component(it, Source.BUNDLED, "bionic")) }
        addAll(content(ContentType.CONTENT_TYPE_WINE, ContentType.CONTENT_TYPE_PROTON))
    }

    // Box64: box86_64/box64-<ver>[-bionic].tzst
    val box64 = context.assetNames("box86_64")
        .filter { it.startsWith("box64-") && it.endsWith(".tzst") }
        .map { name ->
            val version = name.removePrefix("box64-").removeSuffix(".tzst")
            if (version.endsWith("-bionic")) {
                Component(version.removeSuffix("-bionic"), Source.BUNDLED, "bionic")
            } else {
                Component(version, Source.BUNDLED, "glibc")
            }
        } + content(ContentType.CONTENT_TYPE_BOX64)

    fun bundledPrefixed(dir: String, prefix: String, contentType: ContentType): List<Component> =
        context.assetNames(dir)
            .filter { it.startsWith(prefix) && it.endsWith(".tzst") }
            .map { Component(it.removePrefix(prefix).removeSuffix(".tzst"), Source.BUNDLED) } +
            content(contentType)

    return linkedMapOf(
        "graphicsDrivers" to drivers,
        "dxvk" to dxWrapper("dxvk", ContentType.CONTENT_TYPE_DXVK),
        "vkd3d" to dxWrapper("vkd3d", ContentType.CONTENT_TYPE_VKD3D),
        "wine" to wine,
        "box64" to box64,
        "wowbox64" to bundledPrefixed("wowbox64", "wowbox64-", ContentType.CONTENT_TYPE_WOWBOX64),
        "fexcore" to bundledPrefixed("fexcore", "fexcore-", ContentType.CONTENT_TYPE_FEXCORE),
    ).mapValues { (_, list) -> list.distinct() }
}
