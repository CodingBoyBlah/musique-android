package app.musique.ui.components.bottomsheet.jam

import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.core.jam.JamLinks
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.jam.JamBusy
import app.musique.ui.viewmodel.jam.JamViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Join a Jam without tapping its link: paste the invite, take a photo of its code, or pick a
 * screenshot of it. A code is decoded on the phone (ZXing); the link inside then goes through
 * the same preview-and-join sheet as a tapped invite.
 */
@Composable
internal fun JamJoinLinkDialog(
    viewModel: JamViewModel,
    onDismiss: () -> Unit,
    onToken: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val busy by viewModel.busy.collectAsState()
    var text by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    val notJam = stringResource(R.string.jam_link_invalid)
    val noCode = stringResource(R.string.jam_scan_failed)
    val resolving = busy == JamBusy.Resolving

    LaunchedEffect(Unit) { viewModel.clearError() }

    fun submit(value: String) {
        if (value.isBlank() || resolving) return
        message = null
        scope.launch {
            val token = viewModel.resolveToken(value, notJam)
            if (token != null) onToken(token) else message = notJam
        }
    }

    fun scanned(bitmap: Bitmap?) {
        if (bitmap == null) return
        scope.launch {
            val content = JamLinks.decodeQr(bitmap)
            if (content == null) {
                message = noCode
            } else {
                text = content
                submit(content)
            }
        }
    }

    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        scanned(bitmap)
    }
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { scanned(loadBitmap(context, uri)) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MusiqueColors.cardRaised,
        iconContentColor = MusiqueColors.textPrimary,
        titleContentColor = MusiqueColors.textPrimary,
        textContentColor = MusiqueColors.textSecondary,
        icon = { Icon(Icons.Rounded.QrCode2, contentDescription = null) },
        title = { Text(stringResource(R.string.jam_join_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.jam_join_body), style = MusiqueType.body)
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        message = null
                    },
                    singleLine = true,
                    label = { Text(stringResource(R.string.jam_join_link_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { submit(text) }),
                    trailingIcon = {
                        IconButton(onClick = {
                            scope.launch {
                                val pasted = clipboard.getClipEntry()?.clipData
                                    ?.takeIf { it.itemCount > 0 }
                                    ?.getItemAt(0)?.coerceToText(context)?.toString()
                                if (!pasted.isNullOrBlank()) text = pasted
                            }
                        }) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = null)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                message?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MusiqueType.caption)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            try {
                                camera.launch(null)
                            } catch (_: ActivityNotFoundException) {
                                message = noCode
                            }
                        },
                        enabled = !resolving,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.PhotoCamera, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.jam_scan_camera), color = MusiqueColors.textPrimary, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        enabled = !resolving,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.jam_scan_photo), color = MusiqueColors.textPrimary, maxLines = 1)
                    }
                }
                Text(stringResource(R.string.jam_scan_tip), style = MusiqueType.caption, color = MusiqueColors.textTertiary)
            }
        },
        confirmButton = {
            TextButton(onClick = { submit(text) }, enabled = text.isNotBlank() && !resolving) {
                if (resolving) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                } else {
                    Text(stringResource(R.string.jam_join_continue), color = MusiqueColors.textPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.jam_cancel), color = MusiqueColors.textSecondary)
            }
        },
    )
}

/** A picked image, sampled down so a full-resolution photo cannot exhaust memory. */
private suspend fun loadBitmap(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
    try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1600) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    } catch (_: Exception) {
        null
    }
}
