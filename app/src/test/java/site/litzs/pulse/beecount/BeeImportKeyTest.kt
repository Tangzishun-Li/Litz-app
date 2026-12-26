package site.litzs.pulse.beecount

import org.junit.Assert.assertEquals
import org.junit.Test

class BeeImportKeyTest {
    @Test fun unorderedBillsUseTheSameKeysAsDesktopEvenAtZeroSeconds() {
        // Keep in sync with desktop ledger/exchange/bills.rs. The batch ID is local.
        val source = """
            交易时间,收支,金额,币种,分类,账户,备注
            2026-04-17 09:06:00,支出,12.30,CNY,餐饮,现金,午餐|A:2
            2026-04-17 09:06:00,支出,12.30,CNY,餐饮,现金,午餐|A:2
            2026-04-17 09:06:33,支出,12.30,CNY,餐饮,现金,午餐|A:2
        """.trimIndent()
        val batch = beeTable(source.toByteArray()).plan(BeeBookData())
        assertEquals(0, batch.invalid)
        assertEquals(1, batch.duplicates)
        assertEquals(
            listOf("8b7695c1c0829e2995236fbe223e71ab", "c765de32c0a34a55b3dd9a322fa84cc4"),
            batch.rows.map { beeImportKey(it.id) },
        )
    }
}
