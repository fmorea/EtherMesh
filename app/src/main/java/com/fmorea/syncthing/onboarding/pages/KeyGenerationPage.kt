package com.fmorea.syncthing.onboarding.pages

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.fmorea.syncthing.R
import com.fmorea.syncthing.activities.LogActivity
import com.fmorea.syncthing.onboarding.OnboardingIcon
import com.fmorea.syncthing.onboarding.OnboardingScaffold
import com.fmorea.syncthing.onboarding.OnboardingUiState

@Composable
fun KeyGenerationPage(
    uiState: OnboardingUiState,
    pageIndex: Int,
    requestTvFocus: Boolean,
    onBack: () -> Unit,
    onContinue: () -> Unit,
) {
    val context = LocalContext.current
    val isLastPage = pageIndex == uiState.pages.size - 1

    androidx.compose.runtime.LaunchedEffect(uiState.hasConfig) {
        if (uiState.hasConfig && !uiState.keyGenerationFailed) {
            kotlinx.coroutines.delay(1000)
            onContinue()
        }
    }

    OnboardingScaffold(
        icon = OnboardingIcon.Vector(Icons.Outlined.Key),
        title = stringResource(R.string.key_generation_title),
        description = uiState.keyGenerationStatus,
        pageIndex = pageIndex,
        pageCount = uiState.pages.size,
        canGoBack = !uiState.keyGenerationRunning,
        nextLabel = stringResource(
            if (uiState.keyGenerationFailed) {
                R.string.open_log
            } else if (isLastPage) {
                R.string.finish
            } else {
                R.string.cont
            }
        ),
        nextEnabled = uiState.keyGenerationFailed || uiState.hasConfig,
        requestTvFocus = requestTvFocus,
        onBack = onBack,
        onNext = {
            if (uiState.keyGenerationFailed) {
                val intent = Intent(context, LogActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                context.startActivity(intent)
                (context as? Activity)?.finish()
            } else if (uiState.hasConfig) {
                onContinue()
            }
        },
        action = {
            if (uiState.keyGenerationRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(48.dp),
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 4.dp,
                )
            }
        },
    )
}
