/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledInputField
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun RenameScreen(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?
) {
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        keyboardController?.show()
    }

    val uiState by viewModel.uiState.collectAsState()
    val metadata = uiState.metadata

    val textFieldState = rememberTextFieldState(initialText = metadata.name)

    /**
     * Umbenennen **einmal beim Verlassen** des Screens.
     *
     * Vorher lief ein `LaunchedEffect(textFieldState.text)` und schickte damit pro
     * Tastendruck ein AACP-Rename-Paket – zusätzlich eines beim ersten Aufbau. Die
     * Verbindung wurde dadurch überflutet und brach ab.
     *
     * Gebunden an `onDispose` statt an den Zurück-Button: `onDispose` läuft bei **jeder**
     * Art zu verlassen – Zurück-Schaltfläche, System-Geste, Navigation.
     */
    /**
     * Umbenennen mit Entprellung: ein Paket pro Tipp-Pause.
     *
     * Vorher lief es in `onDispose`, also beim Verlassen des Screens. Genau dann wird die
     * AACP-Verbindung abgebaut – im Log folgte 7 s später „Device disconnected“ und
     * „Can't send packet: Socket is null“, der Name wurde zurückgesetzt.
     *
     * Pro Tastendruck zu senden (der frühere Zustand) hat die Verbindung ebenfalls
     * überlastet. Die Entprellung liegt dazwischen.
     */
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString().trim() }
            .debounce(600)
            .distinctUntilChanged()
            .collect { newName ->
                if (newName.isNotEmpty() && newName != metadata.name) {
                    viewModel.renameDevice(newName)
                }
            }
    }

    StyledScaffold(
        title = stringResource(R.string.name),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            StyledInputField(
                textFieldState,
                focusRequester
            )

            Spacer(modifier = Modifier.height(bottomPadding))

        }
    }
}
