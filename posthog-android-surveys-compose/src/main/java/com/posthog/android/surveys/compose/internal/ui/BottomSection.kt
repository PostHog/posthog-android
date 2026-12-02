package com.posthog.android.surveys.compose.internal.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.posthog.android.surveys.compose.internal.theme.localAppearance

private const val SKIP_BUTTON_ALPHA = 0.7f

@Composable
internal fun BottomSection(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onSkip: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val appearance = localAppearance()
    Column(modifier = modifier.fillMaxWidth()) {
        Button(
            onClick = onClick,
            enabled = enabled,
            // Rounded rect rather than the Material 3 default capsule, to stay consistent with the
            // survey's input / rating / choice corners.
            shape = RoundedCornerShape(8.dp),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = if (onSkip == null) 16.dp else 0.dp),
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = appearance.submitButtonColor,
                    contentColor = appearance.submitButtonTextColor,
                ),
        ) {
            // Button applies its own label style, so the survey font must be set explicitly.
            Text(text = label, fontFamily = appearance.fontFamily)
        }
        if (onSkip != null) {
            SkipButton(onClick = onSkip)
        }
    }
}

@Composable
internal fun SkipButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val appearance = localAppearance()
    TextButton(
        onClick = onClick,
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
    ) {
        Text(
            text = appearance.skipButtonText,
            color = appearance.textColor,
            fontFamily = appearance.fontFamily,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            textDecoration = TextDecoration.Underline,
            modifier = Modifier.alpha(SKIP_BUTTON_ALPHA),
        )
    }
}
