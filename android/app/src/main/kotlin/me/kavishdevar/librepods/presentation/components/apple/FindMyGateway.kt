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

package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import me.kavishdevar.librepods.debug.FindMyKeyVault

/**
 * Der Einstieg in Find My - und die einzige Stelle, die entscheidet, was zu sehen ist.
 *
 * <p><b>Sind die Schluessel schon da, geht es direkt zur Karte.</b> Das ist der Normalfall:
 * die Ablage liegt verschluesselt auf dem Geraet, ein zweites Anmelden waere unnoetig und
 * wuerde Apple nur einen weiteren Geraete-Eintrag bescheren.
 *
 * <p><b>Sonst die Anmeldung</b>, in derselben Form wie bisher. Sobald der Import die Schluessel
 * abgelegt hat, springt die Ansicht von selbst auf die Karte - der Nutzer muss nicht zurueck
 * und neu tippen.
 *
 * <p><b>Zurueck zur Anmeldung</b> fuehrt nur ein Fehlerfall: die Karte bietet den Weg an, wenn
 * die Konto-Ablage fehlt (etwa nach einem abgelaufenen Token, den die Sitzung nicht selbst
 * erneuern konnte).
 */
@Composable
fun FindMyGateway(onClose: () -> Unit) {
    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }

    // Bei jedem Oeffnen neu gelesen: der Nutzer kann den Import in einer frueheren Sitzung
    // erledigt haben, und dann soll der Umweg ueber die Anmeldung entfallen.
    var hasKeys by remember { mutableStateOf(keys.exists()) }

    if (hasKeys) {
        FindMyMapScreen(
            onClose = onClose,
            onNeedsLogin = { hasKeys = false }
        )
        return
    }

    val isDark = androidx.compose.foundation.isSystemInDarkTheme()
    val bgColor = if (isDark) androidx.compose.ui.graphics.Color(0xFF000000) else androidx.compose.ui.graphics.Color(0xFFF5F5F7)
    val statusTop = androidx.compose.foundation.layout.WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = androidx.compose.foundation.layout.WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(top = statusTop + 68.dp, bottom = navBottom + 24.dp)
        ) {
            Text(
                text = "Find My",
                fontSize = 30.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            me.kavishdevar.librepods.presentation.activities.ColorOsCard {
                Box(modifier = Modifier.padding(4.dp)) {
                    FindMyLoginCard(
                        backdrop = rememberLayerBackdrop(),
                        onKeysRecovered = { hasKeys = true }
                    )
                }
            }
        }
        Box(modifier = Modifier.padding(top = statusTop + 10.dp, start = 16.dp)) {
            me.kavishdevar.librepods.presentation.activities.ColorOsGlassBackButton(
                isDark = isDark,
                onClick = onClose
            )
        }
    }
}
