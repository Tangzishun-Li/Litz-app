// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3 @ c42f954830ab2c36ca411dc75d88ccf590ab8ce1
// Litz, 2026-12-14: Keep the model and DAO contract. Replace Room annotations with an encrypted local store.
package io.legado.app.data.entities


/**
 * 类型常量
 */
object RuleSubType {
    const val BOOK_SOURCE = 0    // 书源
    const val RSS_SOURCE = 1     // 订阅源
    const val REPLACE_RULE = 2   // 替换规则
    const val AUTO = 3           // 自动识别
}

data class RuleSub(
    val id: Long = System.currentTimeMillis(),
    var name: String = "",
    var url: String = "",
    var type: Int = RuleSubType.BOOK_SOURCE,
    var customOrder: Int = 0,
    var autoUpdate: Boolean = false,
    var update: Long = System.currentTimeMillis()
)
