package nl.neverhealth.loop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

private val EN = Locale.UK

internal fun dayCount(n: Int) = if (n == 1) "1 day" else String.format(EN, "%,d days", n)

/** As the storage settings of Android: 1 MB is 1,000,000 bytes. */
internal fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(EN, "%.1f GB", bytes / 1e9)
    bytes >= 10_000_000 -> "${bytes / 1_000_000} MB"
    else -> String.format(EN, "%.1f MB", bytes / 1e6)
}

/** The Loop tab: how many days the phone holds, and their size. */
@Composable
internal fun HistoryLine(s: Stored) {
    val line = Modifier.fillMaxWidth().padding(top = 8.dp).semantics(mergeDescendants = true) {
        contentDescription = "History on this phone: ${dayCount(s.days)}, ${sizeText(s.bytes)}"
    }
    val name: @Composable (Modifier) -> Unit = { Text("History on this phone", fontSize = 13.sp, color = Dk.ink2, modifier = it) }
    val value: @Composable (Modifier) -> Unit = {
        Text("${dayCount(s.days)} · ${sizeText(s.bytes)}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Dk.ink, modifier = it)
    }
    if (grownText()) Column(line) {
        name(Modifier)
        value(Modifier)
    } else Row(line) {
        name(Modifier.weight(1f))
        value(Modifier.padding(start = 10.dp))
    }
    if (s.low) {
        Text("This phone has less than 1 GB of free space. The app does not delete your history.",
            fontSize = 12.sp, lineHeight = 17.sp, color = Dk.amber, modifier = Modifier.padding(top = 4.dp))
    }
}
