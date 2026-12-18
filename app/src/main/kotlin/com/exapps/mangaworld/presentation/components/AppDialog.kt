package com.exapps.mangaworld.presentation.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.exapps.mangaworld.presentation.theme.LocalComponentTokens
import com.exapps.mangaworld.presentation.theme.MangaColors

/**
 * Single shared dialog language (audit §10.2 catalogue).
 *
 * Wraps Material3 [AlertDialog] with the system surface, title treatment and
 * 16.dp shape every migrated dialog already used, so call sites only declare
 * their title, body and actions instead of repeating container/shape/title
 * styling.
 *
 * The destructive variant is expressed through [confirmColor] — pass
 * `MaterialTheme.colorScheme.error` — following the existing destructive
 * TextButton dialogs (e.g. Downloads cancel-all).
 *
 * When [buttons] is non-null it replaces the confirm-button slot wholesale
 * (e.g. DownloadOptionsDialog's stacked full-width buttons, whose cancel is
 * part of the stack); [confirmText]/[onConfirm] are then ignored and callers
 * should leave [dismissText] null for the same reason. Otherwise the confirm
 * button renders only when both [confirmText] and [onConfirm] are supplied,
 * and the dismiss button only when [dismissText] is supplied, defaulting its
 * action to [onDismissRequest] when [onDismiss] is null.
 */
@Composable
fun AppDialog(
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    confirmText: String? = null,
    onConfirm: (() -> Unit)? = null,
    confirmColor: Color = MangaColors.Primary,
    dismissText: String? = null,
    onDismiss: (() -> Unit)? = null,
    buttons: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        containerColor = MangaColors.Surface,
        // Component token (16.dp at shape scale 1 — the previous literal).
        shape = LocalComponentTokens.current.dialogShape,
        title = {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MangaColors.OnSurface
            )
        },
        text = content,
        confirmButton = {
            if (buttons != null) {
                buttons()
            } else if (confirmText != null && onConfirm != null) {
                TextButton(onClick = onConfirm) {
                    Text(confirmText, color = confirmColor)
                }
            }
        },
        dismissButton = {
            if (dismissText != null) {
                TextButton(onClick = onDismiss ?: onDismissRequest) {
                    Text(dismissText, color = MangaColors.Muted)
                }
            }
        }
    )
}
