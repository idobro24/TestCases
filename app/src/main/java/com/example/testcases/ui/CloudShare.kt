package com.example.testcases.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.testcases.data.CloudState
import com.example.testcases.data.CloudSync
import com.example.testcases.data.Project
import com.example.testcases.data.ServerProject
import com.example.testcases.data.SharedProject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val CLIENT_URL = "https://idobro24.github.io/TestCases/client/"

/** Окно «Общий доступ»: вход, приглашение заказчика в текущий проект и состояние синхронизации. */
@Composable
fun CloudShareDialog(vm: TestCaseViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val state by CloudSync.state.collectAsStateWithLifecycle()
    val projects by vm.projects.collectAsStateWithLifecycle()
    val currentId by vm.currentProjectId.collectAsStateWithLifecycle()
    val cases by vm.all.collectAsStateWithLifecycle()
    val project = projects.firstOrNull { it.id == currentId }
    val shared = state.find(project)

    var confirmClose by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<ServerProject?>(null) }

    LaunchedEffect(Unit) { CloudSync.refreshExtra(context) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Общий доступ") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                when {
                    state.email == null -> SignInForm(state)
                    project == null -> Text("Проект загружается…")
                    shared == null -> ShareForm(project, cases.orEmpty().size, state)
                    else -> SharedInfo(project, shared, state, onClose = { confirmClose = true })
                }

                if (state.email != null) {
                    if (state.extra.isNotEmpty()) {
                        CloudLabel("Ещё на сервере")
                        CloudHint("Эти проекты не связаны с проектами на этом устройстве, но приглашённые их видят.")
                        state.extra.forEach { p ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(p.name.ifEmpty { "Без названия" }, Modifier.weight(1f))
                                TextButton(enabled = !state.busy, onClick = { confirmDelete = p }) { Text("Удалить") }
                            }
                        }
                    }
                    CloudLabel("Аккаунт")
                    Text(state.email.orEmpty())
                    TextButton(enabled = !state.busy, onClick = { CloudSync.signOut(context) }) { Text("Выйти") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } }
    )

    if (confirmClose && project != null) {
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            title = { Text("Закрыть доступ к «${project.name}»?") },
            text = {
                Text(
                    "Проект удалится с сервера, и заказчик больше не увидит его. " +
                        "В приложении останутся все кейсы, статусы и баги, в том числе отмеченные заказчиком."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClose = false
                    CloudSync.unshare(context, project)
                }) { Text("Закрыть доступ", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClose = false }) { Text("Отмена") } }
        )
    }

    confirmDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Удалить «${p.name}» с сервера?") },
            text = { Text("Удалятся кейсы этого проекта на сервере вместе со статусами и багами. Отменить это нельзя.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    CloudSync.deleteExtra(context, p)
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Отмена") } }
        )
    }
}

@Composable
private fun SignInForm(state: CloudState) {
    val context = LocalContext.current
    var email by rememberSaveable { mutableStateOf("") }
    // Пароль не сохраняем даже на время поворота экрана
    var password by remember { mutableStateOf("") }

    Text("Войдите с той же почтой и паролем, с которыми вы зарегистрировались на странице для заказчика.")
    CloudField(email, "Почта", KeyboardType.Email) { email = it }
    CloudField(password, "Пароль", KeyboardType.Password) { password = it }
    Button(
        enabled = !state.busy && email.isNotBlank() && password.isNotEmpty(),
        onClick = { CloudSync.signIn(context, email, password) },
        modifier = Modifier.fillMaxWidth()
    ) { Text("Войти") }
    CloudHint("Забыли пароль? На странице для заказчика нажмите «Не помню пароль».")
}

@Composable
private fun ShareForm(project: Project, caseCount: Int, state: CloudState) {
    val context = LocalContext.current
    var client by rememberSaveable { mutableStateOf("") }

    Text(
        "Проект «${project.name}» ($caseCount ${plural(caseCount, "кейс", "кейса", "кейсов")}) загрузится на сервер. " +
            "Приглашённый увидит только этот проект, сможет ставить статусы и описывать баги. Скриншоты не загружаются."
    )
    CloudField(client, "Почта заказчика", KeyboardType.Email) { client = it }
    Button(
        enabled = !state.busy && isEmail(client),
        onClick = { CloudSync.share(context, project, listOf(client)) },
        modifier = Modifier.fillMaxWidth()
    ) { Text("Открыть доступ") }
}

@Composable
private fun SharedInfo(project: Project, shared: SharedProject, state: CloudState, onClose: () -> Unit) {
    val context = LocalContext.current
    var client by rememberSaveable { mutableStateOf("") }

    Text("Проект «${project.name}» открыт. Обновляется сам, пока приложение на экране.")
    if (shared.error != null) {
        if (shared.error != state.error) {
            Text("Не синхронизировано. ${shared.error}", color = MaterialTheme.colorScheme.error)
        }
    } else if (shared.syncedAt > 0) {
        val time = SimpleDateFormat("dd.MM, HH:mm:ss", Locale.getDefault()).format(Date(shared.syncedAt))
        CloudHint("Синхронизировано: $time")
    }
    TextButton(enabled = !state.busy, onClick = { CloudSync.syncNow(context) }) { Text("Синхронизировать сейчас") }

    CloudLabel("Приглашены")
    if (shared.members.isEmpty()) CloudHint("Пока никого")
    shared.members.forEach { m ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(m, Modifier.weight(1f))
            TextButton(
                enabled = !state.busy,
                onClick = { CloudSync.setMembers(context, project, shared.members - m) }
            ) { Text("Убрать") }
        }
    }
    CloudField(client, "Пригласить ещё, почта", KeyboardType.Email) { client = it }
    TextButton(
        enabled = !state.busy && isEmail(client),
        onClick = {
            CloudSync.setMembers(context, project, shared.members + client)
            client = ""
        }
    ) { Text("Пригласить") }

    Button(onClick = { shareLink(context, project.name) }, modifier = Modifier.fillMaxWidth()) {
        Text("Отправить ссылку")
    }
    TextButton(enabled = !state.busy, onClick = onClose) {
        Text("Закрыть доступ", color = MaterialTheme.colorScheme.error)
    }
}

private fun isEmail(text: String) = text.trim().matches(Regex("[^\\s@,;]+@[^\\s@,;]+\\.[^\\s@,;]+"))

private fun shareLink(context: Context, projectName: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(
            Intent.EXTRA_TEXT,
            "Тест-кейсы проекта «$projectName»: $CLIENT_URL\n\n" +
                "При первом входе нажмите «Я здесь впервые, зарегистрироваться», укажите почту, на которую вас пригласили, " +
                "и подтвердите её по ссылке из письма."
        )
    }
    context.startActivity(Intent.createChooser(send, "Отправить ссылку"))
}

@Composable
private fun CloudLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp)
    )
}

@Composable
private fun CloudHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun CloudField(value: String, label: String, type: KeyboardType, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        label = { Text(label) },
        shape = RoundedCornerShape(12.dp),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, keyboardType = type),
        modifier = Modifier.fillMaxWidth()
    )
}
