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

import android.annotation.SuppressLint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import me.kavishdevar.librepods.debug.CaseSoundTester
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList

/**
 * Debug card for testing the case sound.
 *
 * Intentionally placed right below the Find My enrollment card: both talk to the same
 * BLE connection (`0xFD44`), and the sound test needs the same address.
 */
@SuppressLint("MissingPermission")
@Composable
fun CaseSoundTestCard(backdrop: Backdrop = rememberLayerBackdrop()) {
    val context = LocalContext.current
    val tester = remember(context) { CaseSoundTester(context) }
    val logLines by tester.log.collectAsState()
    val logScroll = rememberScrollState()

    DisposableEffect(Unit) {
        onDispose { tester.close() }
    }

    StyledList(
        title = "Test Case Sound (Debug)",
        description = "Connects to the case over LE, enables indications on 4f860002, " +
            "and writes 01 04 02. Prerequisites: GattService hook running and " +
            "librepods_stage2 present in /data/misc/bluetooth."
    ) {
        item { _, _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Target: ${CaseSoundTester.TARGET_MAC} · Service 0xFD44 · " +
                        "4f860002 (Write) / 0x0017 (CCCD)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StyledButton(
                        onClick = { tester.scanAndTrigger() },
                        backdrop = backdrop,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Scan Case & Sound",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }

                    StyledButton(
                        onClick = { tester.close() },
                        backdrop = backdrop,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Disconnect",
                            style = MaterialTheme.typography.labelLarge,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                StyledButton(
                    onClick = { tester.triggerCaseSound() },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Fixed address only (${CaseSoundTester.TARGET_MAC})",
                        style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.Center
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    StyledButton(
                        onClick = { tester.clear() },
                        backdrop = backdrop
                    ) {
                        Text(
                            text = "Clear log",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }

                val logText = if (logLines.isEmpty()) {
                    "No logs yet. Tap \"Test Case Sound\"."
                } else {
                    logLines.joinToString("\n")
                }

                SelectionContainer {
                    Text(
                        text = logText,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                            .padding(8.dp)
                            .verticalScroll(logScroll)
                    )
                }
            }
        }
    }
}
