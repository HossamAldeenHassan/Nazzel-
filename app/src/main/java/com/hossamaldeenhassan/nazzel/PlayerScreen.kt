package com.hossamaldeenhassan.nazzel

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

@Composable
fun PlayerScreen(onOpenLog: () -> Unit) {
    val ctx = LocalContext.current
    var files by remember { mutableStateOf<List<Playable>>(emptyList()) }
    var current by remember { mutableStateOf<Playable?>(null) }
    var query by remember { mutableStateOf("") }

    fun reload() {
        files = Engine.listPlayables(ctx)
        AppLog.add("LIST", "found " + files.size + " files in Movies/" + Engine.FOLDER)
    }

    LaunchedEffect(Unit) {
        val u = PendingPlay.uri
        if (u != null) {
            current = Playable(u, PendingPlay.name, 0L, true)
            PendingPlay.uri = null
        }
    }

    LaunchedEffect(current) { if (current == null) reload() }

    val now = current
    if (now != null) {
        PlayerSurface(now) { current = null; reload() }
    } else {
        LazyColumn(
            Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.player_title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = NazzelColors.Petrol)
                    OutlinedButton(onClick = { reload() }) {
                        Text(stringResource(R.string.action_refresh))
                    }
                }
            }
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.player_search_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (files.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.player_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = NazzelColors.Muted
                    )
                }
            }
            items(files.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }) { f ->
                Card(
                    Modifier.fillMaxWidth().clickable { current = f },
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = NazzelColors.Card),
                    border = androidx.compose.foundation.BorderStroke(1.dp, NazzelColors.CardEdge)
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(f.name, style = MaterialTheme.typography.bodyLarge)
                        val mb = f.sizeBytes / (1024L * 1024L)
                        Text(
                            (if (f.isVideo) "video" else "audio") + " · " + mb + " MB",
                            style = MaterialTheme.typography.bodySmall,
                            color = NazzelColors.Muted
                        )
                    }
                }
            }
            item {
                OutlinedButton(onClick = onOpenLog) { Text(stringResource(R.string.settings_log)) }
            }
        }
    }
}

@Composable
private fun PlayerSurface(file: Playable, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var speed by remember { mutableStateOf(1f) }
    var repeat by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    val exo = remember(file.uri) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(file.uri))
            prepare()
            playWhenReady = true
        }
    }

    DisposableEffect(exo) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                failed = true
                AppLog.error("PLAYER", "playback error for " + file.name, error)
            }
        }
        exo.addListener(listener)
        onDispose {
            exo.removeListener(listener)
            exo.release()
        }
    }

    LaunchedEffect(speed) { exo.playbackParameters = PlaybackParameters(speed) }
    LaunchedEffect(repeat) {
        exo.repeatMode = if (repeat) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    Column(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(240.dp)
                .background(Color.Black)
        ) {
            AndroidView(
                factory = { c ->
                    PlayerView(c).apply {
                        player = exo
                        useController = true
                    }
                },
                update = { it.player = exo },
                modifier = Modifier.fillMaxSize()
            )
        }

        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(file.name, style = MaterialTheme.typography.titleSmall)
            if (failed) {
                Text(
                    stringResource(R.string.player_error),
                    color = NazzelColors.Danger,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Text(stringResource(R.string.player_speed), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { s ->
                    FilterChip(
                        selected = speed == s,
                        onClick = { speed = s },
                        label = { Text(s.toString() + "x") }
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { repeat = !repeat }) {
                    Text(
                        stringResource(
                            if (repeat) R.string.player_repeat_on else R.string.player_repeat_off
                        )
                    )
                }
                OutlinedButton(onClick = onClose) { Text(stringResource(R.string.action_close)) }
            }
        }
    }
}
