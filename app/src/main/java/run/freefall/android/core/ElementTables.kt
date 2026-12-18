package run.freefall.android.core

/** One accessibility element from an ax.elements table (frame-pixel bounds). */
data class ElementEntry(
    val n: Int,
    val role: String,
    val title: String? = null,
    val label: String? = null,
    val placeholder: String? = null,
    val id: String? = null,
    val value: String? = null,
    val enabled: Boolean = true,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
        put("n", n)
        put("role", role.take(64))
        title?.takeIf { it.isNotBlank() }?.let { put("title", it.take(200)) }
        label?.takeIf { it.isNotBlank() }?.let { put("label", it.take(200)) }
        placeholder?.takeIf { it.isNotBlank() }?.let { put("placeholder", it.take(200)) }
        id?.takeIf { it.isNotBlank() }?.let { put("id", it.take(200)) }
        value?.takeIf { it.isNotBlank() }?.let { put("value", it.take(200)) }
        if (!enabled) put("enabled", false)
        put("x", x).put("y", y).put("w", w).put("h", h)
    }
}

data class ElementTable(
    val id: String,
    val frameSeq: Int,
    val width: Int,
    val height: Int,
    val packageName: String?,
    val elements: Map<Int, ElementEntry>,
    val truncated: Boolean = false,
)

/** Last N element tables sent to the brain, resolved by id when `#N` commands come back. */
class ElementTables(private val keep: Int = 128) {
    private val tables = ArrayDeque<ElementTable>()

    @Synchronized
    fun put(table: ElementTable) {
        tables.removeAll { it.id == table.id }
        tables.addLast(table)
        while (tables.size > keep) tables.removeFirst()
    }

    @Synchronized
    fun get(id: String): ElementTable? = tables.firstOrNull { it.id == id }

    @Synchronized
    fun clear() = tables.clear()
}
