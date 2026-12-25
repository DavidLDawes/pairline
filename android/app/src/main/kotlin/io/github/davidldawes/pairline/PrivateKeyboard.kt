// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest

/**
 * Asks the keyboard not to learn from what is typed in any text field in
 * [content], dialogs included. It is a request: a keyboard may ignore it.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PrivateKeyboard(content: @Composable () -> Unit) = InterceptPlatformTextInput(noLearning, content)

@OptIn(ExperimentalComposeUiApi::class)
private val noLearning = PlatformTextInputInterceptor { request, next ->
    next.startInputMethod(
        PlatformTextInputMethodRequest { info ->
            // The field sets the options itself, so add to them afterwards.
            request.createInputConnection(info).also {
                info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
        },
    )
}
