package dev.amautomix.automix.catalog

import java.io.InputStream
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * In-memory catalog of transition styles, loaded from the unmodified 27.2.1
 * TransitionStyles.json. The 287 KB resource is intentionally NOT vendored in
 * this repo; callers stream it from their asset pipeline:
 *
 *   StyleCatalog.load(FileInputStream(".../TransitionStyles.json"))
 *
 * Tests use small synthetic JSON fixtures through [parse].
 */
class StyleCatalog private constructor(
    private val styles: Map<Int, StyleDef>
) {
    fun byId(styleId: Int): StyleDef? = styles[styleId]

    fun all(): Map<Int, StyleDef> = styles

    fun styleIds(): Set<Int> = styles.keys

    val size: Int get() = styles.size

    companion object {
        const val DEFAULT_RESOURCE_PATH: String = "automix/TransitionStyles.json"

        val EMPTY: StyleCatalog = StyleCatalog(emptyMap())

        private val json: Json = Json {
            ignoreUnknownKeys = true
        }

        /** Parses the top-level JSON array into a catalog. */
        fun parse(text: String): StyleCatalog {
            val dtos = json.decodeFromString<List<StyleDto>>(text)
            return fromDtos(dtos)
        }

        /** Streams a catalog and closes the stream. */
        fun load(input: InputStream): StyleCatalog =
            input.bufferedReader(Charsets.UTF_8).use { reader ->
                parse(reader.readText())
            }

        /** Loads the bundled stylesheet from classpath resources using [classLoader]. */
        fun loadFromClasspath(
            classLoader: ClassLoader? = StyleCatalog::class.java.classLoader,
            resourcePath: String = DEFAULT_RESOURCE_PATH,
        ): StyleCatalog {
            val stream = (classLoader ?: ClassLoader.getSystemClassLoader())
                .getResourceAsStream(resourcePath)
                ?: throw IllegalStateException("AutoMix stylesheet resource not found: $resourcePath")
            return load(stream)
        }

        internal fun fromDtos(dtos: List<StyleDto>): StyleCatalog {
            val mapped = LinkedHashMap<Int, StyleDef>(dtos.size * 2)
            for (dto in dtos) {
                val def = dto.toDomain()
                mapped[def.id] = def
            }
            return StyleCatalog(mapped)
        }

        /** Builds a catalog from already parsed domain definitions (tests). */
        fun of(styles: List<StyleDef>): StyleCatalog =
            StyleCatalog(styles.associateBy { it.id })
    }
}
