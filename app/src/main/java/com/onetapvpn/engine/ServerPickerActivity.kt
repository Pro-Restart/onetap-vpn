package com.onetapvpn.engine

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.lifecycleScope
import com.onetapvpn.profiles.CatalogProfile
import com.onetapvpn.ui.OneTapTheme
import com.onetapvpn.ui.ServerPickerContent
import com.onetapvpn.ui.ServerPickerEntry
import com.onetapvpn.ui.catalogDisplayName
import com.onetapvpn.ui.freeTurnModeLabel
import com.onetapvpn.ui.ProcessProfileCatalog
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun canPick(state: SessionState, attempt: Long?, chosen: UUID?): Boolean =
    state.canDisconnect && state.attemptId == attempt && chosen != null && chosen != state.catalogId

class ServerPickerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val attempt = AppVpnService.pickerAttempt(intent)
        val sessions = AppVpnService.states(this)
        val state = sessions.value
        if (attempt == null || state.attemptId != attempt || !state.canDisconnect) {
            finish()
            return
        }
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val catalog = ProcessProfileCatalog.get(application)
        val displayedEntries = mutableStateOf<List<CatalogProfile>?>(null)
        setContent {
            OneTapTheme {
                ServerPickerContent(
                    profiles = displayedEntries.value?.map {
                        ServerPickerEntry(it.id, catalogDisplayName(it, catalog.profiles), freeTurnModeLabel(it))
                    },
                    activeId = state.catalogId,
                    onDismiss = ::finish,
                    onSelect = { id ->
                        if (canPick(sessions.value, attempt, id)) AppVpnService.pick(this, attempt, id)
                        finish()
                    }
                )
            }
        }
        setFinishOnTouchOutside(true)

        lifecycleScope.launch {
            sessions.collect { current ->
                if (!current.canDisconnect || current.attemptId != attempt) finish()
            }
        }
        lifecycleScope.launch {
            snapshotFlow { catalog.canChangeCatalog to catalog.profiles }
                .collectLatest { (ready, profiles) ->
                    displayedEntries.value = null
                    if (!ready) return@collectLatest
                    val entries = withContext(Dispatchers.IO) {
                        profiles.filter {
                            ensureActive()
                            it.id == state.catalogId || it.backgroundProfile(applicationContext, profiles) != null
                        }
                    }
                    displayedEntries.value = entries
                }
        }
    }
}
