package com.pideck.modules.soon

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.pideck.core.AppContainer
import com.pideck.core.DeckModule

/** Placeholder so the navigation shows the full roadmap. Replaced by the real module later. */
class ComingSoonModule(
    override val id: String,
    override val title: String,
    override val icon: ImageVector,
    private val description: String,
) : DeckModule {
    override val ready = false

    @Composable
    override fun Screen(app: AppContainer) {
        Box(Modifier.fillMaxSize().padding(48.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(12.dp))
                Text(description, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
