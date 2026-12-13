// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3 @ c42f954830ab2c36ca411dc75d88ccf590ab8ce1
// Litz, 2026-12-14: Expose the DAO bulk-delete operation for one atomic save.
package io.legado.app.data.repository

import io.legado.app.data.dao.RuleSubDao
import io.legado.app.data.entities.RuleSub
import kotlinx.coroutines.flow.Flow

class RuleSubscriptionRepository(private val dao: RuleSubDao) {
    fun observeAll(): Flow<List<RuleSub>> = dao.flowAll()
    suspend fun findByUrl(url: String): RuleSub? = dao.findByUrl(url)
    suspend fun insert(rule: RuleSub) = dao.insert(rule)
    suspend fun delete(rule: RuleSub) = dao.delete(rule)
    suspend fun deleteAll(rules: List<RuleSub>) = dao.delete(*rules.toTypedArray())
    suspend fun all(): List<RuleSub> = dao.all
    suspend fun update(vararg rules: RuleSub) = dao.update(*rules)
}
