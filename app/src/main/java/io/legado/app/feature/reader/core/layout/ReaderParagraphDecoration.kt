// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3 c42f954830ab2c36ca411dc75d88ccf590ab8ce1
// Litz, 2026-12-13: extracted these two types from ReaderChapterBlockMeasurer.kt.
package io.legado.app.feature.reader.core.layout

enum class ReaderParagraphDecorationKind { QUOTE, BULLET }

data class ReaderParagraphDecoration(
    val kind: ReaderParagraphDecorationKind,
    val colorArgb: Int?,
    val sizePx: Float,
    val leadingOffsetPx: Float = 0f,
    val label: String? = null,
)
