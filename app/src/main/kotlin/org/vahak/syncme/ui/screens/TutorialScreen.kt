/*
 * SyncMe
 * Copyright (C) 2026 Bhuvan (app.upstream242@passmail.com)
 * SPDX-License-Identifier: GPL-3.0-or-later

 This program is free software; you can redistribute it and/or modify
 it under the terms of the GNU General Public License as published by
 the Free Software Foundation; either version 3 of the License, or
 (at your option) any later version.

 This program is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 GNU General Public License for more details.
 */

package org.vahak.syncme.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun TutorialScreen(
    onNavigateToWebDav: () -> Unit,
    onNavigateToTasks: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        
        item {
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                )
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.HelpOutline,
                            contentDescription = null,
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Welcome to SyncMe!",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "Step-by-Step Usage & First-Time Setup Guide",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "SyncMe allows you to securely synchronize local files, folders, contacts, SMS messages, and call logs to your WebDAV cloud or local folders with optional hardware-backed End-to-End Encryption (E2EE). Follow this guide to get started. Pro tip: Use this app in combination with RSAF app from F-Droid to sync your data with RClone supported cloud providers",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
        }

        
        item {
            TutorialStepCard(
                stepNumber = "Step 1",
                icon = Icons.Default.Cloud,
                title = "Setting Up WebDAV Remote & Testing Connection",
                initiallyExpanded = true
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GuideItem("1. Open Side Drawer", "Tap the menu icon (≡) in the top bar and select \"WebDAV URLs\".")
                    GuideItem("2. Add Server Config", "Click the '+' floating button to open the WebDAV configuration dialog.")
                    GuideItem("3. Enter Connection Details", "Provide your WebDAV server URL (e.g. https://cloud.example.com/remote.php/dav/files/username/), Username, and Password or App Secret.")
                    GuideItem("4. Test Connection", "Before saving, tap \"Test Connection\". SyncMe will test server reachability, SSL certificates, credentials, and directory write access.")
                    GuideItem("5. SSL & Self-Signed Certificates", "If your WebDAV server uses a custom or self-signed SSL certificate, enable certificate pinning or custom trust settings.")
                    CalloutBox(
                        title = "Tip: Nextcloud / OwnCloud",
                        message = "For Nextcloud or OwnCloud servers, generate a dedicated App Password under Settings -> Security -> App Passwords instead of your main account password."
                    )
                }
            }
        }

        
        item {
            TutorialStepCard(
                stepNumber = "Step 2",
                icon = Icons.Default.Sync,
                title = "Setting Up a Sync Task",
                initiallyExpanded = true
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GuideItem("1. Open Tasks Screen", "Navigate to \"Tasks\" from the side drawer.")
                    GuideItem("2. Create New Task", "Click the '+' floating action button.")
                    GuideItem("3. Task Name & Source Type", "Enter a name and select the data source type:\n • Files / Folders: Document or photo folders on device.\n • Single File: A specific file or database.\n • Contacts: Phonebook entries.\n • Messages (SMS): Text messages.\n • Call Logs: Incoming/outgoing call history.")
                    GuideItem("4. Select Target Server", "Choose the WebDAV server configured in Step 1, or select Local Device Folder.")
                }
            }
        }

        
        item {
            TutorialStepCard(
                stepNumber = "Step 3",
                icon = Icons.Default.SwapHoriz,
                title = "Understanding Sync Modes & Directions",
                initiallyExpanded = true
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SyncModeExplanation("Local -> Remote (WebDAV)", "Uploads local files or device backups (Contacts, SMS, Call Logs) to your WebDAV cloud server.")
                    SyncModeExplanation("Remote -> Local (WebDAV)", "Downloads remote backups or files from WebDAV cloud to your device folder.")
                    SyncModeExplanation("Two-Way Sync: Local <-> Remote", "Synchronizes changes both ways. Resolves file conflicts using configured rules (Local Wins, Remote Wins, or Keep Both).")
                    SyncModeExplanation("Local -> Local Folder", "Backs up or mirrors files directly to another local folder on your device without needing a server.")
                    SyncModeExplanation("Two-Way Sync: Local <-> Local Folder", "Two-way synchronization between two local folders on your device.")
                    SyncModeExplanation("Remote -> Device (Restore)", "Directly restores remote Contacts, SMS, or Call Log backups straight into Android's native system databases.")
                }
            }
        }

        
        item {
            TutorialStepCard(
                stepNumber = "Step 4",
                icon = Icons.Default.Security,
                title = "Granting Permissions & Default SMS App Role",
                initiallyExpanded = false
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GuideItem("Storage / SAF Permission", "For folder/file sync, select your target directory using Android's Storage Access Framework picker.")
                    GuideItem("Contacts & Call Log Permissions", "SyncMe requests READ/WRITE_CONTACTS or READ/WRITE_CALL_LOG when configuring device data tasks.")
                    GuideItem("SMS Messages & Default SMS App Role", "Android security allows only the Default SMS App to write to the device SMS store.")
                    CalloutBox(
                        title = "Important: SMS Restore Process",
                        message = "When running a 'Remote -> Device' SMS restore task, tap 'Make SyncMe default SMS app' in the task dialog. After the restore completes, use 'Open default apps to switch back' to set your usual messaging app back."
                    )
                }
            }
        }

        
        item {
            TutorialStepCard(
                stepNumber = "Step 5",
                icon = Icons.Default.Lock,
                title = "Setting a Strong Password & End-to-End Encryption (E2EE)",
                initiallyExpanded = false
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GuideItem("End-to-End Encryption (E2EE)", "Enable E2EE when creating or editing a task. Files and backups are encrypted locally on device before being uploaded to WebDAV.")
                    GuideItem("Strong Passphrase Requirements", "Passphrases must be at least 8 characters long and contain:\n • Uppercase letter (A-Z)\n • Lowercase letter (a-z)\n • Digit (0-9)\n • Special character (!@#$%^&*)")
                    GuideItem("Android KeyStore Security", "Passphrases are stored in hardware-backed Android KeyStore so your encryption keys remain protected.")
                    CalloutBox(
                        title = "Warning: Keep Passphrase Safe",
                        message = "SyncMe uses zero-knowledge encryption. If you lose your passphrase, encrypted backups cannot be recovered by anyone."
                    )
                }
            }
        }

        
        item {
            TutorialStepCard(
                stepNumber = "Step 6",
                icon = Icons.Default.PauseCircle,
                title = "Task Scheduling, Pause & Resume",
                initiallyExpanded = false
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GuideItem("Automatic Scheduling", "Set tasks to run Daily, Weekly, Monthly, Quarterly, or Custom intervals (e.g. every 12 hours).")
                    GuideItem("Pause / Resume Button", "Each task card in the Tasks screen includes a Pause/Resume button (⏸ / ▶). Tap Pause to temporarily suspend scheduled background syncs for a task.")
                    GuideItem("Sync Now Button", "Tap 'Sync Now' on any task card to trigger an immediate sync at any time.")
                }
            }
        }

        
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "Ready to start syncing?",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = onNavigateToWebDav,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(imageVector = Icons.Default.Cloud, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Configure WebDAV")
                        }
                        OutlinedButton(
                            onClick = onNavigateToTasks,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(imageVector = Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("View Tasks")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TutorialStepCard(
    stepNumber: String,
    icon: ImageVector,
    title: String,
    initiallyExpanded: Boolean = true,
    content: @Composable () -> Unit
) {
    var expanded by remember { mutableStateOf(initiallyExpanded) }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = stepNumber,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "Collapse" else "Expand"
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                    content()
                }
            }
        }
    }
}

@Composable
fun GuideItem(title: String, description: String) {
    Row(
        modifier = Modifier.padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = Icons.Default.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .size(16.dp)
                .padding(top = 2.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun SyncModeExplanation(modeName: String, description: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(
                text = modeName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@Composable
fun CalloutBox(title: String, message: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }
    }
}
