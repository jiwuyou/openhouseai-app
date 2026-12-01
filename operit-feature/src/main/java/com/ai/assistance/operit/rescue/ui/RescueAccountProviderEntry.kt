package com.ai.assistance.operit.rescue.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.ai.assistance.operit.R
import com.ai.assistance.operit.rescue.account.RescueAccountModelStore
import com.ai.assistance.operit.rescue.account.RescueAccountSelection

@Composable
internal fun rescueAccountSelection(): RescueAccountSelection {
    val context = LocalContext.current
    val store = remember(context) { RescueAccountModelStore(context) }
    val changes = remember(store) { store.observeSelection() }
    val selection by changes.collectAsState(initial = store.selection())
    return selection
}

@Composable
internal fun RescueAccountProviderEntry(onOpen: () -> Unit = {}) {
    val context = LocalContext.current
    val selection = rescueAccountSelection()
    val provider = stringResource(R.string.rescue_account_provider_title)
    val label = selection.modelId?.takeIf { selection.active }?.let { "$provider · $it" } ?: provider
    TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
        onOpen()
        openProvider(context)
    }) { Text(label) }
}

private fun openProvider(context: Context) {
    var owner = context
    while (owner is ContextWrapper) {
        if (owner is RescueActivity) {
            owner.openAccountProvider()
            return
        }
        val base = owner.baseContext ?: break
        if (base === owner) break
        owner = base
    }
    context.startActivity(Intent(context, RescueActivity::class.java)
        .putExtra(RescueActivity.EXTRA_OPEN_ACCOUNT_LOGIN, true)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
}
