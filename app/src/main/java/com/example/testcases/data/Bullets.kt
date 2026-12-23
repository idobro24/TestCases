package com.example.testcases.data

/** Знаки списка, которые можно поставить кнопкой над клавиатурой. */
enum class Bullet(val label: String, val description: String) {
    DOT("•", "Список с точками"),
    DASH("—", "Список с тире"),
    STAR("*", "Список со звёздочками"),
    NUMBER("1.", "Нумерованный список")
}

/** Текст поля и выделение в нём (если ничего не выделено, start == end). */
data class EditedText(val text: String, val start: Int, val end: Int)

/** Списки в обычном тексте: знак в начале строки, без особой разметки. Поэтому они видны везде: у клиента, в PDF и в Excel. */
object Bullets {

    private val sign = Regex("^([•*—–-])[ \\t]+")
    private val number = Regex("^(\\d{1,3})\\.[ \\t]+")

    private fun markerLength(line: String): Int =
        (sign.find(line) ?: number.find(line))?.value?.length ?: 0

    private fun numberOf(line: String): Int? = number.find(line)?.groupValues?.get(1)?.toInt()

    private fun has(line: String, bullet: Bullet): Boolean = when (bullet) {
        Bullet.DOT -> line.startsWith("• ")
        Bullet.DASH -> line.startsWith("— ")
        Bullet.STAR -> line.startsWith("* ")
        Bullet.NUMBER -> numberOf(line) != null
    }

    /**
     * Ставит знак в начало текущей строки или всех выделенных строк.
     * Другой знак заменяет на новый, а если такой уже стоит — убирает.
     */
    fun toggle(value: EditedText, bullet: Bullet): EditedText {
        val text = value.text
        val from = minOf(value.start, value.end)
        val to = maxOf(value.start, value.end)
        val blockStart = if (from == 0) 0 else text.lastIndexOf('\n', from - 1) + 1
        // Если выделение кончается сразу после перевода строки, следующую строку не трогаем
        val lastChar = if (to > from && text[to - 1] == '\n') to - 1 else to
        val blockEnd = text.indexOf('\n', lastChar).let { if (it < 0) text.length else it }

        val lines = text.substring(blockStart, blockEnd).split('\n')
        val several = lines.size > 1
        // Пустые строки между пунктами при выделении пропускаем
        val targets = lines.filter { !several || it.isNotBlank() }
        val remove = targets.isNotEmpty() && targets.all { has(it, bullet) }

        val before = if (blockStart == 0) "" else text.substring(0, blockStart - 1).substringAfterLast('\n')
        var next = (numberOf(before) ?: 0) + 1

        val changed = lines.map { line ->
            if (several && line.isBlank()) return@map line
            val body = line.substring(markerLength(line))
            when {
                remove -> body
                bullet == Bullet.NUMBER -> "${next++}. $body"
                else -> "${bullet.label} $body"
            }
        }
        val block = changed.joinToString("\n")
        val result = text.substring(0, blockStart) + block + text.substring(blockEnd)

        if (from != to) return EditedText(result, blockStart, blockStart + block.length)
        // Курсор остаётся у той же буквы
        val inBody = (from - blockStart - markerLength(lines[0])).coerceAtLeast(0)
        val cursor = blockStart + markerLength(changed[0]) + inBody
        return EditedText(result, cursor, cursor)
    }

    /**
     * Вызывается после каждого изменения текста. Если нажали Enter в пункте списка,
     * начинает следующий пункт; если пункт был пустой — заканчивает список.
     */
    fun afterInput(oldText: String, new: EditedText): EditedText {
        val text = new.text
        val cursor = new.start
        if (new.start != new.end || cursor == 0 || text[cursor - 1] != '\n') return new
        if (text.count { it == '\n' } != oldText.count { it == '\n' } + 1) return new
        // Убеждаемся, что добавили именно перевод строки, а не вставили готовый текст
        if (text.length - oldText.length > 1) return new

        val lineEnd = cursor - 1
        val lineStart = text.lastIndexOf('\n', lineEnd - 1).let { if (lineEnd == 0) 0 else it + 1 }
        val line = text.substring(lineStart, lineEnd)
        val length = markerLength(line)
        if (length == 0) return new

        if (line.length == length) {
            // Пустой пункт: убираем знак и лишний перевод строки
            return EditedText(text.substring(0, lineStart) + text.substring(cursor), lineStart, lineStart)
        }

        val n = numberOf(line)
        val marker = if (n != null) "${n + 1}. " else line.substring(0, length)
        val tail = text.substring(cursor)
        val rest = if (n != null) renumber(tail, n + 2) else tail
        return EditedText(text.substring(0, cursor) + marker + rest, cursor + marker.length, cursor + marker.length)
    }

    /** Сдвигает номера пунктов, которые идут сразу после нового. */
    private fun renumber(tail: String, first: Int): String {
        val lines = tail.split('\n')
        var next = first
        val result = lines.toMutableList()
        for (i in 1 until lines.size) {
            if (numberOf(lines[i]) == null) break
            result[i] = "${next++}. " + lines[i].substring(markerLength(lines[i]))
        }
        return result.joinToString("\n")
    }

    /**
     * Шаги одним текстом с номерами. Строки внутри шага сдвинуты вправо:
     * так видно, к какому шагу они относятся, и импорт не примет их за новые шаги.
     */
    fun numberedSteps(steps: List<String>): String =
        steps.mapIndexed { i, s -> "${i + 1}. " + s.replace("\n", "\n$INNER") }.joinToString("\n")

    const val INNER = "   "
}
