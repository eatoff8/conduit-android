package app.conduit.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.conduit.android.R
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitColors

/**
 * Shown at launch while a saved sign-in waits behind the unlock (iOS asks
 * Face ID / Touch ID before it connects), drawn like iOS' lock screen: an
 * accent medallion, the name and one line of explanation above the buttons.
 * [unavailable] is a phone whose screen lock was removed: nothing can unlock,
 * so the only way on is a new sign-in (iOS shows the sign-in page for such a
 * dashboard), and the screen offers only a Sign in button.
 */
@Composable
fun LockScreen(
    unavailable: Boolean,
    onUnlock: () -> Unit,
    onSignOut: () -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = ConduitColors.Background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // The iOS lock screen's accent tile (UserBubble → UserBubbleShade is
            // the app's accent gradient), with the app's logo on it: the launcher
            // foreground art, circle-clipped inside the tile.
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .shadow(
                        elevation = 12.dp,
                        shape = RoundedCornerShape(28.dp),
                        ambientColor = ConduitColors.Accent.copy(alpha = 0.16f),
                        spotColor = ConduitColors.Accent.copy(alpha = 0.16f),
                    )
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(ConduitColors.UserBubble, ConduitColors.UserBubbleShade),
                        ),
                        shape = RoundedCornerShape(28.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.mipmap.ic_launcher_foreground),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(80.dp).clip(CircleShape),
                )
                if (unavailable) {
                    // No screen lock to unlock with: keep the logo, but badge it
                    // so that state reads at a glance (the subtitle below and the
                    // Sign in-only buttons say the same in words).
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .size(28.dp)
                            .background(ConduitColors.Background, shape = CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = null,
                            tint = ConduitColors.TextPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
            Text(
                text = tr("Conduit"),
                style = MaterialTheme.typography.headlineMedium,
                color = ConduitColors.TextPrimary,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = tr(
                    if (unavailable) {
                        "This dashboard is saved, but no screen lock is set up to guard it."
                    } else {
                        "Unlock with biometrics to open your saved sign-in"
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = ConduitColors.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            Spacer(Modifier.height(32.dp))
            if (unavailable) {
                Button(
                    onClick = onSignOut,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ConduitColors.Accent,
                        contentColor = ConduitColors.Background,
                    ),
                ) {
                    Text(tr("Sign in"))
                }
            } else {
                Button(
                    onClick = onUnlock,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ConduitColors.Accent,
                        contentColor = ConduitColors.Background,
                    ),
                ) {
                    Text(tr("Unlock Conduit"))
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) {
                    Text(tr("Sign Out of This Dashboard"), color = ConduitColors.TextSecondary)
                }
            }
        }
    }
}
