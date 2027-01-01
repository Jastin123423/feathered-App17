package com.unera.social.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.unera.social.data.live.LiveComment
import com.unera.social.data.live.LiveGiftCatalog
import com.unera.social.data.live.LiveModAction
import com.unera.social.data.live.LiveRole
import com.unera.social.data.live.LiveViewerMember
import com.unera.social.ui.components.VerifiedBadge
import com.unera.social.ui.theme.InterFontFamily
import kotlinx.coroutines.launch

private val SheetBg = Color(0xF2141518)
private val SheetSurface = Color(0xFF1F2127)
private val LiveAccentRed = Color(0xFFFE2C55)

private val QuickEmojis = listOf("❤️", "🔥", "😂", "👏", "🎉", "👍", "😍", "🙌")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveChatBottomSheet(
    comments: List<LiveComment>,
    commentDraft: String,
    isSending: Boolean,
    canModerate: Boolean,
    currentUserId: Long,
    onCommentDraftChange: (String) -> Unit,
    onSendComment: () -> Unit,
    onDeleteComment: (String) -> Unit,
    onBlockUser: (Long) -> Unit,
    onDismiss: () -> Unit,
    hostId: Long = 0L,
    isHost: Boolean = false,
    onModerateUser: (Long, LiveModAction) -> Unit = { _, _ -> }
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val isAtBottom by remember {
        derivedStateOf {
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: 0
            layout.totalItemsCount == 0 || lastVisible >= layout.totalItemsCount - 2
        }
    }

    LaunchedEffect(Unit) {
        if (comments.isNotEmpty()) {
            listState.scrollToItem(comments.lastIndex)
        }
    }

    LaunchedEffect(comments.size) {
        if (comments.isNotEmpty() && isAtBottom) {
            listState.animateScrollToItem(comments.lastIndex)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SheetBg,
        contentColor = Color.White,
        dragHandle = null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 340.dp, max = 560.dp)
                .navigationBarsPadding()
                .imePadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Live Chat (${comments.size})",
                    color = Color.White,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("live_chat_close_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close live chat",
                        tint = Color.White
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                if (comments.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = "No comments yet",
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Be the first to join the conversation.",
                            color = Color.White.copy(alpha = 0.6f),
                            fontFamily = InterFontFamily,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("live_chat_list"),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(comments, key = { it.id }) { comment ->
                            val isTargetHost = comment.role == LiveRole.BROADCASTER ||
                                (hostId > 0L && comment.userId == hostId)
                            val canActOnUser = canModerate &&
                                comment.userId > 0L &&
                                comment.userId != currentUserId &&
                                !isTargetHost
                            val isTargetMod = comment.role == LiveRole.MODERATOR
                            LiveChatRow(
                                comment = comment,
                                canDelete = canModerate || (currentUserId > 0L && comment.userId == currentUserId),
                                canBlock = canActOnUser,
                                canModerateUser = canActOnUser,
                                canPromoteMod = isHost && canActOnUser,
                                onDelete = { onDeleteComment(comment.id) },
                                onToggleMod = {
                                    onModerateUser(
                                        comment.userId,
                                        if (isTargetMod) LiveModAction.DEMOTE_MOD else LiveModAction.PROMOTE_MOD
                                    )
                                },
                                onKick = { onModerateUser(comment.userId, LiveModAction.KICK) },
                                onBlock = { onBlockUser(comment.userId) }
                            )
                        }
                    }

                    if (!isAtBottom) {
                        Surface(
                            color = LiveAccentRed,
                            shape = RoundedCornerShape(50),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 10.dp)
                                .clickable {
                                    coroutineScope.launch {
                                        if (comments.isNotEmpty()) {
                                            listState.animateScrollToItem(comments.lastIndex)
                                        }
                                    }
                                }
                                .testTag("live_chat_scroll_bottom_btn")
                        ) {
                            Text(
                                text = "Latest messages ↓",
                                color = Color.White,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }

            // Quick emoji strip
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(QuickEmojis) { emoji ->
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(SheetSurface)
                            .clickable { onCommentDraftChange(commentDraft + emoji) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(text = emoji, fontSize = 20.sp)
                    }
                }
            }

            // Input bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(50))
                        .background(SheetSurface)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (commentDraft.isEmpty()) {
                        Text(
                            text = "Write a live comment…",
                            color = Color.White.copy(alpha = 0.55f),
                            fontFamily = InterFontFamily,
                            fontSize = 14.sp
                        )
                    }
                    BasicTextField(
                        value = commentDraft,
                        onValueChange = onCommentDraftChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontSize = 14.sp
                        ),
                        cursorBrush = SolidColor(Color.White),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSendComment() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_chat_sheet_input")
                    )
                }

                IconButton(
                    onClick = onSendComment,
                    enabled = commentDraft.isNotBlank() && !isSending,
                    modifier = Modifier
                        .background(
                            if (commentDraft.isNotBlank()) LiveAccentRed else SheetSurface,
                            CircleShape
                        )
                        .testTag("live_chat_sheet_send_btn")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = "Send comment",
                        tint = Color.White
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveChatRow(
    comment: LiveComment,
    canDelete: Boolean,
    canBlock: Boolean,
    canModerateUser: Boolean,
    canPromoteMod: Boolean,
    onDelete: () -> Unit,
    onToggleMod: () -> Unit,
    onKick: () -> Unit,
    onBlock: () -> Unit
) {
    val highlightBg = when {
        comment.isFollowNotice -> Color(0x221877F2)
        comment.role == LiveRole.BROADCASTER -> Color(0x26FFD166)
        comment.role == LiveRole.MODERATOR -> Color(0x2264DFDF)
        else -> Color.Transparent
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(highlightBg)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(Color(0xFF3A3B3C)),
            contentAlignment = Alignment.Center
        ) {
            if (!comment.avatarUrl.isNullOrBlank()) {
                AsyncImage(
                    model = comment.avatarUrl,
                    contentDescription = comment.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    text = (comment.displayName.firstOrNull() ?: 'V').uppercase(),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = comment.displayName,
                    color = when (comment.role) {
                        LiveRole.BROADCASTER -> Color(0xFFFFD166)
                        LiveRole.MODERATOR -> Color(0xFF64DFDF)
                        LiveRole.VIEWER -> Color.White.copy(alpha = 0.85f)
                    },
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (comment.isVerified) {
                    VerifiedBadge(size = 13.dp)
                }
                if (comment.role != LiveRole.VIEWER) {
                    Text(
                        text = if (comment.role == LiveRole.BROADCASTER) "HOST" else "MOD",
                        color = Color.Black,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(
                                if (comment.role == LiveRole.BROADCASTER) Color(0xFFFFD166) else Color(0xFF64DFDF)
                            )
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = comment.text,
                color = if (comment.isFollowNotice) Color(0xFF90CAF9) else Color.White,
                fontFamily = InterFontFamily,
                fontSize = 14.sp,
                lineHeight = 19.sp
            )
        }
        if (canPromoteMod) {
            val isTargetMod = comment.role == LiveRole.MODERATOR
            IconButton(
                onClick = onToggleMod,
                modifier = Modifier.testTag(
                    if (isTargetMod) "live_chat_demote_mod_${comment.userId}" else "live_chat_promote_mod_${comment.userId}"
                )
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = if (isTargetMod) "Remove moderator" else "Make moderator",
                    tint = if (isTargetMod) Color(0xFF64DFDF) else Color.White.copy(alpha = 0.65f),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        if (canModerateUser) {
            IconButton(
                onClick = onKick,
                modifier = Modifier.testTag("live_chat_kick_${comment.userId}")
            ) {
                Icon(
                    imageVector = Icons.Rounded.PersonRemove,
                    contentDescription = "Kick viewer",
                    tint = Color(0xFFFFD166),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        if (canDelete) {
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Delete comment",
                    tint = Color.White.copy(alpha = 0.65f),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        if (canBlock) {
            IconButton(onClick = onBlock) {
                Icon(
                    imageVector = Icons.Rounded.Block,
                    contentDescription = "Block viewer",
                    tint = Color(0xFFFF6B6B),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveGiftBottomSheet(
    walletEnabled: Boolean,
    disabledReason: String,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SheetBg,
        contentColor = Color.White,
        dragHandle = null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Gifts",
                    color = Color.White,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("live_gift_close_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close gifts panel",
                        tint = Color.White
                    )
                }
            }

            if (!walletEnabled) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF282A31))
                        .border(0.5.dp, Color(0x44FFD166), RoundedCornerShape(12.dp))
                        .padding(12.dp)
                        .testTag("live_gift_disabled_notice"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = Color(0xFFFFD166),
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = disabledReason.ifBlank {
                            "Virtual gifts and wallets are not enabled on this server yet."
                        },
                        color = Color.White.copy(alpha = 0.88f),
                        fontFamily = InterFontFamily,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(LiveGiftCatalog.previewItems, key = { it.id }) { gift ->
                    Column(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(SheetSurface)
                            .border(0.5.dp, Color.White.copy(alpha = 0.1f), RoundedCornerShape(14.dp))
                            .alpha(if (walletEnabled) 1f else 0.45f)
                            .padding(vertical = 12.dp, horizontal = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(text = gift.emoji, fontSize = 28.sp)
                        Text(
                            text = gift.name,
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${gift.coinPrice} coins",
                            color = Color(0xFFFFD166),
                            fontFamily = InterFontFamily,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = {},
                enabled = false,
                colors = ButtonDefaults.buttonColors(
                    disabledContainerColor = Color(0xFF2D3038),
                    disabledContentColor = Color.White.copy(alpha = 0.5f)
                ),
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("live_gift_send_disabled_btn")
            ) {
                Text(
                    text = "Gifting unavailable — Wallet not enabled",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveModerationBottomSheet(
    viewers: List<LiveViewerMember>,
    viewerCount: Int,
    isHost: Boolean,
    onModerateViewer: (Long, LiveModAction) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SheetBg,
        contentColor = Color.White,
        dragHandle = null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 260.dp, max = 520.dp)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Viewers & Moderation ($viewerCount)",
                    color = Color.White,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("live_mod_close_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close moderation sheet",
                        tint = Color.White
                    )
                }
            }

            if (viewers.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.55f),
                        modifier = Modifier.size(28.dp)
                    )
                    Text(
                        text = "No viewers connected yet",
                        color = Color.White,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = "Active viewer profiles appear here in real time from /api/live/:id/sync.",
                        color = Color.White.copy(alpha = 0.6f),
                        fontFamily = InterFontFamily,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(viewers, key = { it.userId }) { member ->
                        val isMod = member.role == LiveRole.MODERATOR
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(SheetSurface)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFF3A3B3C)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (!member.avatarUrl.isNullOrBlank()) {
                                        AsyncImage(
                                            model = member.avatarUrl,
                                            contentDescription = member.displayName,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    } else {
                                        Text(
                                            text = (member.displayName.firstOrNull() ?: 'V').uppercase(),
                                            color = Color.White,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Text(
                                            text = member.displayName,
                                            color = Color.White,
                                            fontFamily = InterFontFamily,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (member.isVerified) {
                                            VerifiedBadge(size = 13.dp)
                                        }
                                        if (isMod) {
                                            Text(
                                                text = "MOD",
                                                color = Color.Black,
                                                fontFamily = InterFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 9.sp,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(Color(0xFF64DFDF))
                                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                    if (member.handle.isNotBlank()) {
                                        Text(
                                            text = "@${member.handle}",
                                            color = Color.White.copy(alpha = 0.6f),
                                            fontFamily = InterFontFamily,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }

                            if (member.role != LiveRole.BROADCASTER) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (isHost) {
                                        TextButton(
                                            onClick = {
                                                onModerateViewer(
                                                    member.userId,
                                                    if (isMod) LiveModAction.DEMOTE_MOD else LiveModAction.PROMOTE_MOD
                                                )
                                            },
                                            modifier = Modifier.testTag(
                                                if (isMod) "live_demote_mod_${member.userId}" else "live_promote_mod_${member.userId}"
                                            )
                                        ) {
                                            Text(
                                                text = if (isMod) "Remove Mod" else "Make Mod",
                                                color = Color(0xFF64DFDF),
                                                fontFamily = InterFontFamily,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 12.sp
                                            )
                                        }
                                    }
                                    TextButton(
                                        onClick = { onModerateViewer(member.userId, LiveModAction.KICK) },
                                        modifier = Modifier.testTag("live_kick_${member.userId}")
                                    ) {
                                        Text(
                                            text = "Kick",
                                            color = Color(0xFFFFD166),
                                            fontFamily = InterFontFamily,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 12.sp
                                        )
                                    }
                                    TextButton(
                                        onClick = { onModerateViewer(member.userId, LiveModAction.BLOCK) },
                                        modifier = Modifier.testTag("live_block_${member.userId}")
                                    ) {
                                        Text(
                                            text = "Block",
                                            color = Color(0xFFFF6B6B),
                                            fontFamily = InterFontFamily,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
