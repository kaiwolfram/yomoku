package app.yomoku

import java.text.NumberFormat
import java.util.Locale

internal fun ULong.formatWordCount(locale: Locale = Locale.getDefault()): String =
    if (this < 10_000UL) toString()
    else NumberFormat.getIntegerInstance(locale).format(toString().toBigInteger())
