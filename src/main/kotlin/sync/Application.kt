package sync

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@SpringBootApplication(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(Settings::class)
class Application

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}

@ConfigurationProperties("sync")
data class Settings(val left: Endpoint, val right: Endpoint, val dryRun: Boolean = true)

class Endpoint(val url: String, val key: String) {
    init {
        require(url.startsWith("https://") || url.startsWith("http://"))
        require(key.isNotBlank())
    }
}

@Component
class AlbumSync(settings: Settings) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val left = Immich(settings.left)
    private val right = Immich(settings.right)
    private val dryRun = settings.dryRun

    @Scheduled(fixedDelayString = "\${sync.interval:PT15M}")
    fun poll() {
        log.info("Starting sync, dry run = {}", dryRun)
        try {
            val a = left.albums()
            val b = right.albums()
            for (name in a.keys + b.keys) {
                val first = a[name].orEmpty()
                val second = b[name].orEmpty()
                if (first.size > 1 || second.size > 1 || (first + second).any { !it.privateAlbum }) {
                    log.warn("Skipping shared or ambiguous album {}", name)
                    continue
                }
                try {
                    val x = first.singleOrNull()?.let { left.assets(it) }
                    val y = second.singleOrNull()?.let { right.assets(it) }
                    if (x != null) copy(name, left, right, second.singleOrNull(), x - y.orEmpty().keys)
                    if (y != null) copy(name, right, left, first.singleOrNull(), y - x.orEmpty().keys)
                } catch (e: Exception) {
                    log.error("Album {} failed, retrying next poll: {}", name, e.javaClass.simpleName)
                }
            }
            log.info("Poll complete")
        } catch (e: Exception) {
            log.error("Listing albums failed: {}", e.javaClass.simpleName)
        }
    }

    private fun copy(
        name: String,
        source: Immich,
        target: Immich,
        existing: Album?,
        missing: Map<String, Asset>,
    ) {
        if (existing != null && missing.isEmpty()) return
        log.info("Album {} on {}: create={}, missing={}", name, target.url, existing == null, missing.size)
        if (dryRun) return
        val album = existing ?: target.create(name)
        for (batch in missing.values.chunked(100)) {
            val checks = target.check(batch)
            val ids = batch.mapNotNull { asset ->
                try {
                    val result = checks.getValue(asset.id)
                    when {
                        result.isTrashed == true -> null
                        result.reason == "duplicate" -> requireNotNull(result.assetId)
                        result.action == "accept" -> source.transfer(asset, target)
                        else -> error("Rejected asset")
                    }
                } catch (e: Exception) {
                    log.error("Asset {} failed: {}", asset.id, e.javaClass.simpleName)
                    null
                }
            }
            if (ids.isNotEmpty()) target.add(album, ids)
        }
    }
}
