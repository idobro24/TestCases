package com.example.testcases.ui

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.example.testcases.data.AppDatabase
import com.example.testcases.data.Block
import com.example.testcases.data.Project
import com.example.testcases.data.Section
import com.example.testcases.data.Status
import com.example.testcases.data.TestCase
import kotlinx.coroutines.launch

/** Пункт «Новый проект» в списке. Настоящие id проектов всегда больше нуля. */
private const val NEW_PROJECT = 0L

/** Куда и как копировать разделы. */
data class CopyRequest(
    /** null — создать новый проект с названием [newProjectName]. */
    val projectId: Long?,
    val newProjectName: String,
    /** Вкладка в проекте назначения; null — «Без вкладки». */
    val blockId: Long?,
    val find: String,
    val replaceWith: String
)

data class CopyResult(val projectId: Long, val projectName: String, val sections: Int, val cases: Int)

/**
 * Замена слова без учёта регистра. Меняется только отдельное слово:
 * «iOS» не заденет «kiosk».
 */
internal fun replaceWord(text: String, find: String, replaceWith: String): String {
    val word = find.trim()
    if (word.isEmpty() || text.isEmpty()) return text
    val regex = Regex("(?<!\\p{L})" + Regex.escape(word) + "(?!\\p{L})", RegexOption.IGNORE_CASE)
    return regex.replace(text) { replaceWith.trim() }
}

/**
 * Копирует разделы [ids] вместе с кейсами. Исходные разделы не меняются.
 * Копии чистые: статус «Не запущен», без багов и скриншотов.
 * [onDone] получает null, если скопировать не удалось.
 */
fun TestCaseViewModel.copySections(ids: Set<Long>, request: CopyRequest, onDone: (CopyResult?) -> Unit) {
    val db = AppDatabase.get(getApplication<Application>())
    viewModelScope.launch {
        val result = try {
            db.withTransaction {
                val sources = db.sections().getAll().filter { it.id in ids }
                val sourceCases = sources.map { it.projectId }.distinct()
                    .flatMap { db.dao().getByProject(it) }
                    .groupBy { it.sectionId }

                val project = if (request.projectId == null) {
                    val draft = Project(name = request.newProjectName.trim())
                    draft.copy(id = db.projects().insert(draft))
                } else {
                    db.projects().getAll().first { it.id == request.projectId }
                }

                fun change(text: String) = replaceWord(text, request.find, request.replaceWith)

                val existing = db.sections().getByProject(project.id)
                val usedNames = existing.map { it.name }.toMutableSet()
                var order = existing.maxOfOrNull { it.sortOrder } ?: 0
                var number = db.dao().maxNumber(project.id)
                var copied = 0
                val now = System.currentTimeMillis()

                sources.forEach { source ->
                    // Раздел с таким названием уже есть — помечаем копию, чтобы не перепутать
                    var name = change(source.name)
                    while (name in usedNames) name += " (копия)"
                    usedNames += name
                    order += 1
                    val sectionId = db.sections().insert(
                        Section(name = name, sortOrder = order, projectId = project.id, blockId = request.blockId)
                    )
                    val copies = sourceCases[source.id].orEmpty().map { c ->
                        number += 1
                        TestCase(
                            title = change(c.title),
                            description = change(c.description),
                            preconditions = change(c.preconditions),
                            steps = change(c.steps),
                            expectedResult = change(c.expectedResult),
                            priority = c.priority,
                            status = Status.NOT_RUN,
                            sectionId = sectionId,
                            createdAt = now,
                            updatedAt = now,
                            number = number,
                            projectId = project.id
                        )
                    }
                    db.dao().insertAll(copies)
                    copied += copies.size
                }
                CopyResult(project.id, project.name, sources.size, copied)
            }
        } catch (e: Exception) {
            null
        }
        onDone(result)
    }
}

/** Окно «Копировать разделы»: проект, вкладка и замена слова (например, iOS на Android). */
@Composable
fun CopySectionsDialog(
    vm: TestCaseViewModel,
    sectionCount: Int,
    caseCount: Int,
    onConfirm: (CopyRequest) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val projects by vm.projects.collectAsStateWithLifecycle()
    val currentId by vm.currentProjectId.collectAsStateWithLifecycle()

    var projectId by remember { mutableStateOf(currentId) }
    var newName by remember { mutableStateOf("") }
    var blockId by remember { mutableStateOf<Long?>(null) }
    var find by remember { mutableStateOf("") }
    var replaceWith by remember { mutableStateOf("") }
    var allBlocks by remember { mutableStateOf<List<Block>>(emptyList()) }

    LaunchedEffect(Unit) { allBlocks = AppDatabase.get(context).blocks().getAll() }
    val blocks = allBlocks.filter { it.projectId == projectId }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Копировать разделы") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    "Разделов: $sectionCount, кейсов: $caseCount. Исходные останутся на месте. " +
                        "В копиях статусы сброшены, багов и скриншотов нет."
                )

                CopyLabel("В какой проект")
                projects.forEach { p ->
                    CopyChoice(
                        text = if (p.id == currentId) "${p.name} (текущий)" else p.name,
                        selected = projectId == p.id
                    ) {
                        projectId = p.id
                        blockId = null
                    }
                }
                CopyChoice("Новый проект", projectId == NEW_PROJECT) {
                    projectId = NEW_PROJECT
                    blockId = null
                }
                if (projectId == NEW_PROJECT) {
                    CopyField(newName, "Название проекта") { newName = it }
                }

                if (blocks.isNotEmpty()) {
                    CopyLabel("В какую вкладку")
                    CopyChoice("Без вкладки", blockId == null) { blockId = null }
                    blocks.forEach { b ->
                        CopyChoice(b.name, blockId == b.id) { blockId = b.id }
                    }
                }

                CopyLabel("Заменить слово в копиях (необязательно)")
                CopyField(find, "Что найти, например iOS") { find = it }
                CopyField(replaceWith, "На что заменить, например Android") { replaceWith = it }
            }
        },
        confirmButton = {
            TextButton(
                enabled = (projectId != NEW_PROJECT || newName.isNotBlank()) &&
                    (find.isBlank() || replaceWith.isNotBlank()),
                onClick = {
                    onConfirm(
                        CopyRequest(
                            projectId = if (projectId == NEW_PROJECT) null else projectId,
                            newProjectName = newName,
                            blockId = blockId,
                            find = find,
                            replaceWith = replaceWith
                        )
                    )
                }
            ) { Text("Копировать") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
private fun CopyLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 12.dp)
    )
}

@Composable
private fun CopyChoice(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun CopyField(value: String, label: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        label = { Text(label) },
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    )
}
