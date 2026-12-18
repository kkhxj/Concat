// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor

import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.concat.editor.api.ZxAuth
import app.concat.editor.engine.Wakefulness
import app.concat.editor.ui.EngineFailedScreen
import app.concat.editor.ui.LoginScreen
import app.concat.editor.ui.UpdateGate
import app.concat.editor.ui.UpdateViewModel
import app.concat.editor.ui.editor.EditorScreen
import app.concat.editor.ui.projects.ProjectsScreen
import app.concat.editor.ui.settings.SettingsScreen
import app.concat.editor.ui.settings.AppLanguage
import app.concat.editor.ui.theme.ConcatTheme
import kotlinx.coroutines.launch

/** Three screens: the projects, the editor on one of them, and settings. */
class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        // Light bar icons over the dark theme, whatever the phone's own setting.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // The session is the app's, not a panel's: read the stored token back before
        // the first frame so a restart inside the server's active window opens straight
        // onto the projects instead of asking again.
        ZxAuth.init(application)
        // For a run driven over adb: --es open <project folder> [--es tool captions|speech]
        val opening = intent.getStringExtra("open")
        val openingTool = intent.getStringExtra("tool")
        val failure = concat.engineFailure
        if (failure != null) {
            setContent { ConcatTheme { EngineFailedScreen(failure) } }
            return
        }
        Smoke.run(concat)
        // The screen stays on while the engine runs a job (#695).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Wakefulness.held.collect { held ->
                    if (held) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }
        setContent {
            ConcatTheme {
                // Asked once when the app opens, before any account is involved: an upgrade
                // has to be reachable from the projects list, not only from inside an edit.
                val update: UpdateViewModel = viewModel()
                var open by rememberSaveable { mutableStateOf(opening) }
                var tool by rememberSaveable { mutableStateOf(openingTool) }
                // A new editor each time a project opens, even the same one again.
                var session by rememberSaveable { mutableIntStateOf(0) }
                var settings by rememberSaveable { mutableStateOf(false) }
                val path = open
                val zx by ZxAuth.session.collectAsStateWithLifecycle()
                Box(Modifier.fillMaxSize()) {
                    // The front door comes first (12-18): the projects, the editor and the
                    // settings are all behind it, and any request that comes back 401 walks
                    // the person straight back here with the token dropped. The update
                    // dialog below stays outside so an upgrade is never gated behind a login.
                    if (!zx.signedIn) {
                        LoginScreen()
                    } else if (path == null && settings) {
                        SettingsScreen(onBack = { settings = false })
                    } else if (path == null) {
                        ProjectsScreen(
                            onOpen = { project, startTool ->
                                session += 1
                                tool = startTool
                                open = project
                            },
                            onSettings = { settings = true },
                        )
                    } else {
                        EditorScreen(path, session, onClosed = {
                            open = null
                            tool = null
                        }, startTool = tool)
                    }
                    UpdateGate(update)
                }
            }
        }
    }
}
