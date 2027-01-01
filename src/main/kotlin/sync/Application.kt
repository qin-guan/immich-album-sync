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
data class Settings(
    val left: Endpoint?,
    val right: Endpoint?,
    val dryRun: Boolean = true,
    val instances: List<Endpoint> = emptyList(),
) {
    val endpoints = instances.ifEmpty { listOfNotNull(left, right) }

    init {
        require(instances.isEmpty() || (left == null && right == null)) {
            "Configure either sync.instances or sync.left and sync.right"
        }
        require(endpoints.size >= 2) { "Configure at least two Immich instances" }
        require(endpoints.distinctBy { it.url.trimEnd('/') to it.key }.size == endpoints.size) {
            "Duplicate Immich endpoint and API key"
        }
    }
}

class Endpoint(val url: String, val key: String) {
    init {
        require(url.startsWith("https://") || url.startsWith("http://"))
        require(key.isNotBlank())
    }
}

@Component
class AlbumSync(settings: Settings) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val clients = settings.endpoints.map(::Immich)
    private val dryRun = settings.dryRun

    @Scheduled(fixedDelayString = "\${sync.interval:PT15M}")
    fun poll() {
        log.info("Starting sync across {} instances, dry run = {}", clients.size, dryRun)
        val catalogs = try {
            clients.associateWith { it.albums() }
        } catch (e: Exception) {
            log.error("Listing albums failed: {}", e.javaClass.simpleName)
            return
        }

        for (name in catalogs.values.flatMap { it.keys }.toSet()) {
            val matches = catalogs.mapValues { it.value[name].orEmpty() }
            if (matches.values.any { albums -> albums.size > 1 || albums.any { !it.privateAlbum } }) {
                log.warn("Skipping shared or ambiguous album {}", name)
                continue
            }
            try {
                syncAlbum(name, matches.mapValues { it.value.singleOrNull() })
            } catch (e: Exception) {
                log.error("Reading album {} failed: {}", name, e.javaClass.simpleName)
            }
        }
        log.info("Poll complete")
    }

    private fun syncAlbum(name: String, albums: Map<Immich, Album?>) {
        val snapshots = albums.mapValues { (client, album) -> album?.let(client::assets).orEmpty() }
        val sources = mutableMapOf<String, Immich>()
        for ((client, assets) in snapshots) {
            for (checksum in assets.keys) sources.putIfAbsent(checksum, client)
        }

        for ((target, existing) in albums) {
            val missing = sources - snapshots.getValue(target).keys
            if (existing != null && missing.isEmpty()) continue
            log.info("Album {} on {}: create={}, missing={}", name, target.url, existing == null, missing.size)
            if (dryRun) continue
            try {
                val album = existing ?: target.create(name)
                // Keep each check batch within one instance's asset ID namespace.
                for ((source, entries) in missing.entries.groupBy { it.value }) {
                    val assets = snapshots.getValue(source)
                    copy(source, target, album, entries.map { assets.getValue(it.key) })
                }
            } catch (e: Exception) {
                log.error("Album {} on {} failed: {}", name, target.url, e.javaClass.simpleName)
            }
        }
    }

    private fun copy(source: Immich, target: Immich, album: Album, missing: List<Asset>) {
        for (batch in missing.chunked(100)) {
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
