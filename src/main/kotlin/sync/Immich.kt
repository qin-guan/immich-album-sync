package sync

import org.springframework.core.io.FileSystemResource
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.net.http.HttpClient
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64

data class Album(
    val id: String,
    val albumName: String,
    val shared: Boolean,
    val hasSharedLink: Boolean,
    val assets: List<Asset>? = null,
) {
    val privateAlbum get() = !shared && !hasSharedLink
}

data class Asset(
    val id: String,
    val checksum: String,
    val originalFileName: String,
    val fileCreatedAt: String,
    val fileModifiedAt: String,
    val isTrashed: Boolean,
)

data class CheckResult(
    val id: String,
    val action: String,
    val reason: String?,
    val assetId: String?,
    val isTrashed: Boolean?,
)

private data class Checks(val results: List<CheckResult>)
private data class Upload(val id: String, val status: String)
private data class Addition(val id: String, val success: Boolean, val error: String?)

class Immich(endpoint: Endpoint) {
    val url = endpoint.url.trimEnd('/')
    private val client = RestClient.builder()
        .baseUrl(url)
        .defaultHeader("x-api-key", endpoint.key)
        .requestFactory(JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
        ).apply { setReadTimeout(Duration.ofMinutes(10)) })
        .build()

    fun albums() = client.get().uri("/albums").retrieve().body<List<Album>>()!!
        .groupBy(Album::albumName)

    fun assets(album: Album): Map<String, Asset> {
        val detail = client.get().uri("/albums/{id}", album.id).retrieve().body<Album>()!!
        check(detail.privateAlbum && detail.albumName == album.albumName)
        return requireNotNull(detail.assets).filterNot(Asset::isTrashed).associateBy(Asset::checksum)
    }

    fun create(name: String) = client.post().uri("/albums").body(mapOf("albumName" to name))
        .retrieve().body<Album>()!!.also { check(it.privateAlbum) }

    fun check(batch: List<Asset>): Map<String, CheckResult> {
        val items = batch.map { mapOf("id" to it.id, "checksum" to it.checksum) }
        return client.post().uri("/assets/bulk-upload-check").body(mapOf("assets" to items))
            .retrieve().body<Checks>()!!.results.associateBy(CheckResult::id)
    }

    fun transfer(asset: Asset, target: Immich): String {
        val file = Files.createTempFile("immich-", ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-1")
            client.get().uri("/assets/{id}/original", asset.id).exchange { _, response ->
                check(response.statusCode.is2xxSuccessful)
                DigestInputStream(response.body, digest).use { input ->
                    Files.newOutputStream(file).use { input.copyTo(it) }
                }
            }
            check(Base64.getEncoder().encodeToString(digest.digest()) == asset.checksum)
            val form = MultipartBodyBuilder().apply {
                part("assetData", FileSystemResource(file)).filename(asset.originalFileName)
                part("deviceId", "immich-album-sync")
                part("deviceAssetId", asset.checksum)
                part("fileCreatedAt", asset.fileCreatedAt)
                part("fileModifiedAt", asset.fileModifiedAt)
            }
            val upload = target.client.post().uri("/assets").body(form.build())
                .retrieve().body<Upload>()!!
            check(upload.status in setOf("created", "duplicate"))
            return upload.id
        } finally {
            Files.deleteIfExists(file)
        }
    }

    fun add(album: Album, ids: List<String>) {
        val results = client.put().uri("/albums/{id}/assets", album.id)
            .body(mapOf("ids" to ids)).retrieve().body<List<Addition>>()!!
        check(results.size == ids.size && results.all { it.success || it.error == "duplicate" })
    }
}
