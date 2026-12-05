package com.onetapvpn.engine

import android.os.Bundle
import android.view.Gravity
import android.view.View.MeasureSpec
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.lifecycleScope
import com.onetapvpn.ui.profileDisplayName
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
        title = "Выберите сервер"
        val catalog = ProcessProfileCatalog.get(application)
        val list = object : ListView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = resources.displayMetrics.heightPixels * 2 / 3
                val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
                    else minOf(limit, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }
        val hint = TextView(this).apply {
            gravity = Gravity.CENTER
            text = "Загрузка профилей…"
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        setContentView(FrameLayout(this).apply {
            addView(list)
            addView(hint)
        })
        list.emptyView = hint
        setFinishOnTouchOutside(true)

        lifecycleScope.launch {
            sessions.collect { current ->
                if (!current.canDisconnect || current.attemptId != attempt) finish()
            }
        }
        lifecycleScope.launch {
            snapshotFlow { Triple(catalog.canChangeCatalog, catalog.profiles, catalog.freeTurnMode) }
                .collectLatest { (ready, profiles, mode) ->
                    list.adapter = null
                    hint.text = "Загрузка профилей…"
                    if (!ready) return@collectLatest
                    val entries = withContext(Dispatchers.IO) {
                        profiles.filter {
                            ensureActive()
                            it.id == state.catalogId || it.backgroundProfile(applicationContext, mode) != null
                        }
                    }
                    hint.text = "Доступных профилей нет"
                    list.adapter = ArrayAdapter(this@ServerPickerActivity, android.R.layout.simple_list_item_1,
                        entries.map {
                            val name = profileDisplayName(it.profile.label)
                            if (it.id == state.catalogId) "✓ $name · активен" else name
                        })
                    list.setOnItemClickListener { _, _, index, _ ->
                        val id = entries[index].id
                        if (canPick(sessions.value, attempt, id)) AppVpnService.pick(this@ServerPickerActivity, attempt, id)
                        finish()
                    }
                }
        }
    }
}
