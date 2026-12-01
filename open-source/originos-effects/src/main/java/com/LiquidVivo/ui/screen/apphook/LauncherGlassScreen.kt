package com.LiquidVivo.ui.screen.apphook

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.LiquidVivo.R
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.TextButton

/** Dedicated destination: launcher values are updated live, without a reload action. */
@Composable
fun LauncherGlassScreen(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = stringResource(R.string.launcher_settings_title),
                navigationIcon = { TextButton(text = stringResource(R.string.launcher_back), onClick = onBack) },
            )
        },
        popupHost = {},
    ) { padding ->
        LazyColumn(state = com.LiquidVivo.ui.search.rememberSearchListState(),contentPadding = padding, modifier = Modifier.padding(horizontal = 12.dp)) {
            item { LauncherGlassControlCard() }
        }
    }
}
