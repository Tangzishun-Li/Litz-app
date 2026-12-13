// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3 @ c42f954830ab2c36ca411dc75d88ccf590ab8ce1
// Litz, 2026-12-14: Keep the model and DAO contract. Replace Room annotations with an encrypted local store.
package io.legado.app.data.dao

import io.legado.app.data.entities.RuleSub
import kotlinx.coroutines.flow.Flow

interface RuleSubDao {

    val all: List<RuleSub>

    fun flowAll(): Flow<List<RuleSub>>

    val maxOrder: Int

    fun findByUrl(url: String): RuleSub?

    fun insert(vararg ruleSub: RuleSub)

    fun delete(vararg ruleSub: RuleSub)

    fun update(vararg ruleSub: RuleSub)
}
