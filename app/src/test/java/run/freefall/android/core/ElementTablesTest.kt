package run.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ElementTablesTest {
    private fun entry(n: Int, title: String) = ElementEntry(
        n = n, role = "button", title = title, x = n * 10, y = 10, w = 40, h = 20,
    )

    @Test fun storesLooksUpAndEvictsOldTables() {
        val tables = ElementTables(keep = 2)
        val t1 = ElementTable("t1", 1, 588, 1280, "com.tencent.mm", mapOf(1 to entry(1, "发送")))
        val t2 = ElementTable("t2", 2, 588, 1280, "com.tencent.mm", mapOf(1 to entry(1, "相册")))
        val t3 = ElementTable("t3", 3, 588, 1280, "com.tencent.mm", mapOf(2 to entry(2, "完成")))
        tables.put(t1); tables.put(t2); tables.put(t3)
        assertNull(tables.get("t1"))
        assertEquals("相册", tables.get("t2")?.elements?.get(1)?.title)
        assertEquals("完成", tables.get("t3")?.elements?.get(2)?.title)
        assertTrue(tables.get("t3")!!.elements[2]!!.toJson().has("title"))
    }
}
