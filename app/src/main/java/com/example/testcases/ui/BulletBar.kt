package com.example.testcases.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.testcases.data.Bullet

/** Поле, в котором сейчас стоит курсор. */
internal class BulletField {
    var onBullet: (Bullet) -> Unit = {}
}

/** Связывает поле с курсором и общие кнопки списка над клавиатурой. */
internal class BulletBarState {
    var field by mutableStateOf<BulletField?>(null)
}

internal val LocalBulletBar = compositionLocalOf<BulletBarState?> { null }

/** Кнопки «•», «—», «*», «1.»: видны, только пока курсор стоит в текстовом поле. */
@Composable
internal fun BulletBar(state: BulletBarState, modifier: Modifier = Modifier) {
    val field = state.field ?: return
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "Список",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Bullet.entries.forEach { bullet ->
            FilledTonalButton(
                onClick = { field.onBullet(bullet) },
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
                    .semantics { contentDescription = bullet.description },
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Text(bullet.label, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
