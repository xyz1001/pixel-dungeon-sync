package io.github.xyz1001.pdsync.android

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pdsync.i18n.CoreMessages
import pdsync.i18n.SharedMessages
import pdsync.presentation.HistoryNode

internal enum class SharedCloudSaveAction { RENAME, KEEP, DELETE }

@Composable
internal fun SharedCloudSaveMenu(
    node: HistoryNode,
    canOpen: Boolean,
    showKeep: Boolean,
    openMenu: () -> Unit,
    open: Boolean,
    modalOpen: Boolean,
    focusRequester: FocusRequester,
    onDismiss: () -> Unit,
    onAction: (SharedCloudSaveAction) -> Unit,
) {
    val name = sharedHistoryCardTitle(node).ifBlank { SharedMessages.CLOUD_SAVE.text() }
    val description = SharedMessages.SAVE_MORE_FOR.text(name)
    var returnFocus by remember { mutableStateOf(false) }
    LaunchedEffect(open, modalOpen, canOpen) {
        if (open || modalOpen) {
            returnFocus = true
        } else if (returnFocus && canOpen) {
            // A host write can disable More until it finishes; return focus once it is usable.
            focusRequester.requestFocus()
            returnFocus = false
        }
    }
    // This narrow box anchors the same popup to the More button for every input.
    Box {
        TextButton(onClick = openMenu, enabled = canOpen,
            modifier = Modifier.heightIn(min = 42.dp).focusRequester(focusRequester)
                .cloudSaveMenuKey(canOpen, openMenu).semantics { contentDescription = description },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
            Text(SharedMessages.SAVE_MORE.text(), fontSize = 12.sp, lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold)
        }
        DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
            val first = remember { FocusRequester() }
            val focus = LocalFocusManager.current
            if (open) LaunchedEffect(Unit) { first.requestFocus() }
            for (action in SharedCloudSaveAction.entries) {
                if (action == SharedCloudSaveAction.KEEP && !showKeep) continue
                key(action) {
                    val destructive = action == SharedCloudSaveAction.DELETE
                    DropdownMenuItem(
                        onClick = { onAction(action) },
                        enabled = open,
                        modifier = (if (action == SharedCloudSaveAction.RENAME) Modifier.focusRequester(first) else Modifier)
                            .onPreviewKeyEvent { event ->
                                when (event.key) {
                                    Key.Escape -> { if (event.type == KeyEventType.KeyUp) onDismiss(); true }
                                    Key.DirectionDown, Key.DirectionUp -> {
                                        if (event.type == KeyEventType.KeyDown) {
                                            val direction = if (event.key == Key.DirectionDown) FocusDirection.Next else FocusDirection.Previous
                                            focus.moveFocus(direction)
                                        }
                                        true
                                    }
                                    else -> false
                                }
                            },
                    ) {
                        Text(
                            when (action) {
                                SharedCloudSaveAction.RENAME -> SharedMessages.RENAME.text()
                                SharedCloudSaveAction.KEEP -> SharedMessages.KEEP_CLOUD_SAVE_MENU.text()
                                SharedCloudSaveAction.DELETE -> SharedMessages.DELETE_CLOUD_SAVE_MENU.text()
                            },
                            color = if (destructive) MaterialTheme.colors.error else MaterialTheme.colors.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SharedCloudSaveDeleteDialog(node: HistoryNode, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val name = sharedHistoryCardTitle(node).ifBlank { SharedMessages.CLOUD_SAVE.text() }
    val details = listOf(name, node.time.ifBlank { CoreMessages.TIME_UNKNOWN.text() }, node.detail)
        .filter(String::isNotBlank).joinToString(" · ")
    SharedConfirmationDialog(
        SharedConfirmationState(
            token = 0,
            title = SharedMessages.DELETE_CLOUD_SAVE_TITLE.text(),
            message = SharedMessages.DELETE_CLOUD_SAVE_SCOPE.text(),
            confirmLabel = SharedMessages.DELETE_CLOUD_SAVE.text(),
            confirmEnabled = true,
            details = details,
            destructive = true,
            preferCancel = true,
        ),
        onConfirm = { onConfirm() },
        onDismiss = { onCancel() },
    )
}

private fun Modifier.cloudSaveMenuKey(enabled: Boolean, openMenu: () -> Unit): Modifier =
    onPreviewKeyEvent { event ->
        if (!enabled || !(event.key == Key.Menu || (event.key == Key.F10 && event.isShiftPressed))) {
            false
        } else {
            if (event.type == KeyEventType.KeyUp) openMenu()
            true
        }
    }

@Composable
internal fun Modifier.cloudSaveGestures(
    selected: Boolean,
    enabled: Boolean,
    openMenu: () -> Unit,
    select: () -> Unit,
): Modifier {
    val currentOpen by rememberUpdatedState(openMenu)
    return cloudSaveMenuKey(enabled, openMenu)
        .semantics { this.selected = selected }
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type != PointerEventType.Press || !event.buttons.isSecondaryPressed ||
                        event.buttons.isPrimaryPressed) continue
                    val down = event.changes.firstOrNull { it.type == PointerType.Mouse && it.pressed } ?: continue
                    // Do not offer the secondary press to the card's primary click/hold detector.
                    down.consume()
                    var stationary = true
                    while (true) {
                        val next = awaitPointerEvent(PointerEventPass.Initial)
                        val change = next.changes.firstOrNull { it.id == down.id } ?: break
                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop ||
                            next.type == PointerEventType.Scroll || next.buttons.isPrimaryPressed) stationary = false
                        if (!next.buttons.isSecondaryPressed) {
                            if (next.type == PointerEventType.Release) {
                                change.consume()
                                if (stationary && !change.pressed &&
                                    change.position.x in 0f..size.width.toFloat() &&
                                    change.position.y in 0f..size.height.toFloat()) currentOpen()
                            }
                            break
                        }
                    }
                }
            }
        }
        // Compose's touch long press yields to either scroll container's drag and suppresses the tap on release.
        .combinedClickable(
            enabled = enabled, role = Role.Button, onClick = select,
            onLongClickLabel = SharedMessages.SAVE_MORE.text(), onLongClick = openMenu,
        )
}
