package dev.xitee.sleeptimer.feature.timer.settings.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.xitee.sleeptimer.core.data.model.FadeOutMethod
import dev.xitee.sleeptimer.feature.timer.R

@Composable
fun FadeOutMethodDialog(
    selected: FadeOutMethod,
    onVolumeStepsSelected: () -> Unit,
    onShizukuSelected: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.GraphicEq, contentDescription = null) },
        title = { Text(stringResource(R.string.fade_out_method_dialog_title)) },
        text = {
            Column {
                ModeOption(
                    icon = Icons.AutoMirrored.Filled.VolumeDown,
                    title = stringResource(FadeOutMethod.VolumeSteps.titleRes),
                    description = stringResource(R.string.fade_out_method_volume_steps_description),
                    isSelected = selected == FadeOutMethod.VolumeSteps,
                    onClick = { onVolumeStepsSelected(); onDismiss() },
                )
                Spacer(Modifier.height(8.dp))
                ModeOption(
                    icon = Icons.Default.Security,
                    title = stringResource(FadeOutMethod.Shizuku.titleRes),
                    description = stringResource(R.string.fade_out_method_shizuku_description),
                    isSelected = selected == FadeOutMethod.Shizuku,
                    onClick = { onShizukuSelected(); onDismiss() },
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.shizuku_action_cancel))
            }
        },
    )
}

@get:StringRes
val FadeOutMethod.titleRes: Int
    get() = when (this) {
        FadeOutMethod.VolumeSteps -> R.string.fade_out_method_volume_steps_title
        FadeOutMethod.Shizuku -> R.string.fade_out_method_shizuku_title
    }
