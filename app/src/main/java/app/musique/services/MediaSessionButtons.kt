package app.musique.services

import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import app.musique.MediaSessionConstants

@UnstableApi
internal fun shuffleNotificationButton(
    enabled: Boolean,
    hasAudio: Boolean,
    displayName: String,
): CommandButton = CommandButton.Builder(
    if (enabled) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF
)
    .setDisplayName(displayName)
    .setSessionCommand(MediaSessionConstants.CommandToggleShuffle)
    .setSlots(CommandButton.SLOT_FORWARD_SECONDARY)
    .setEnabled(hasAudio)
    .build()

@UnstableApi
internal fun likeNotificationButton(
    isLiked: Boolean,
    enabled: Boolean,
    displayName: String,
): CommandButton = CommandButton.Builder(
    if (isLiked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
)
    .setDisplayName(displayName)
    .setSessionCommand(MediaSessionConstants.CommandToggleLike)
    .setSlots(CommandButton.SLOT_BACK_SECONDARY)
    .setEnabled(enabled)
    .build()

@UnstableApi
internal fun repeatNotificationButton(
    icon: Int,
    enabled: Boolean,
    displayName: String,
): CommandButton = CommandButton.Builder(icon)
    .setDisplayName(displayName)
    .setSessionCommand(MediaSessionConstants.CommandToggleRepeatMode)
    .setSlots(CommandButton.SLOT_OVERFLOW)
    .setEnabled(enabled)
    .build()

@UnstableApi
internal fun radioNotificationButton(
    enabled: Boolean,
    displayName: String,
): CommandButton = CommandButton.Builder(CommandButton.ICON_RADIO)
    .setDisplayName(displayName)
    .setSessionCommand(MediaSessionConstants.CommandToggleStartRadio)
    .setSlots(CommandButton.SLOT_OVERFLOW)
    .setEnabled(enabled)
    .build()
