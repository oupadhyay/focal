package app.focal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.focal.design.FocalGeometry
import app.focal.design.FocalTheme
import app.focal.design.consumeClicks
import app.focal.design.focalSheetEntrance
import app.focal.design.shaders.SmokedGlassBox
import app.focal.engine.api.PagePromptRequest
import app.focal.engine.api.PagePromptRequest.JavaScriptDialog.Kind

/** Smoked Glass sheet for page dialogs (`alert`, `confirm`, `prompt`, leave page) and HTTP sign-in. */
@Composable
internal fun PagePromptSheet(
    request: PagePromptRequest,
    onAnswer: ((PagePromptRequest) -> Unit) -> Unit,
) {
    val source = request.source.ifBlank { "This website" }
    when (request) {
        is PagePromptRequest.JavaScriptDialog -> {
            var input by remember(request) { mutableStateOf(request.defaultValue) }
            val confirm = { onAnswer { request.onResult(true, input) } }
            val leaving = request.kind == Kind.BEFORE_UNLOAD
            PromptScaffold(
                title = if (leaving) "Leave this page?" else source,
                message = if (leaving) "Changes you made on $source may not be saved." else request.message,
                confirmLabel = if (leaving) "Leave" else "OK",
                cancelLabel = when {
                    leaving -> "Stay"
                    request.kind == Kind.ALERT -> null
                    else -> "Cancel"
                },
                extraLabel = "Block more dialogs from this page".takeIf { request.onBlockFurther != null },
                onExtra = { onAnswer { request.onBlockFurther?.invoke() } },
                onConfirm = confirm,
                onCancel = { onAnswer { it.dismiss() } },
            ) {
                if (request.kind == Kind.PROMPT) {
                    PromptTextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = "Your answer",
                        imeAction = ImeAction.Done,
                        onDone = confirm,
                        modifier = Modifier.testTag("page_prompt_input"),
                    )
                }
            }
        }

        is PagePromptRequest.HttpAuthentication -> {
            var user by remember(request) { mutableStateOf("") }
            var password by remember(request) { mutableStateOf("") }
            val signIn = { onAnswer { request.onResult(user, password) } }
            PromptScaffold(
                title = "Sign in to $source",
                message = buildString {
                    if (request.realm.isNotBlank()) append("The site says: \"${request.realm}\"")
                    if (!request.isSecure) {
                        if (isNotEmpty()) append("\n")
                        append("This connection is not encrypted. Others can read your password.")
                    }
                },
                confirmLabel = "Sign In",
                cancelLabel = "Cancel",
                confirmEnabled = user.isNotEmpty(),
                onConfirm = signIn,
                onCancel = { onAnswer { it.dismiss() } },
            ) {
                PromptTextField(
                    value = user,
                    onValueChange = { user = it },
                    placeholder = "Username",
                    imeAction = ImeAction.Next,
                    modifier = Modifier.testTag("page_auth_user"),
                )
                PromptTextField(
                    value = password,
                    onValueChange = { password = it },
                    placeholder = "Password",
                    imeAction = ImeAction.Go,
                    isPassword = true,
                    onDone = { if (user.isNotEmpty()) signIn() },
                    modifier = Modifier.testTag("page_auth_password"),
                )
            }
        }
    }
}

@Composable
internal fun PromptScaffold(
    title: String,
    message: String,
    confirmLabel: String,
    cancelLabel: String?,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    confirmEnabled: Boolean = true,
    extraLabel: String? = null,
    onExtra: () -> Unit = {},
    fields: @Composable () -> Unit = {},
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val sheetTint = rememberUpdatedState(colors.effectiveSheetGlass)

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.52f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "Dismiss",
                    onClick = onCancel,
                ),
        )
        SmokedGlassBox(
            shape = FocalGeometry.SheetOuterShape,
            glassTintState = sheetTint,
            borderSpecular = colors.borderSpecular,
            modifier = Modifier
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .navigationBarsPadding()
                .imePadding()
                .padding(bottom = 12.dp)
                .focalSheetEntrance(riseDp = 18.dp)
                .shadow(
                    elevation = 24.dp,
                    shape = FocalGeometry.SheetOuterShape,
                    ambientColor = Color.Black.copy(alpha = 0.45f),
                    spotColor = Color.Black.copy(alpha = 0.55f),
                )
                .semantics { paneTitle = title }
                .testTag("page_prompt_sheet")
                .consumeClicks(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = title,
                    style = typography.sheetTitle,
                    color = colors.inkPrimary,
                    modifier = Modifier.semantics { heading() },
                )
                if (message.isNotBlank()) {
                    Text(
                        text = message,
                        style = typography.bodyCompact,
                        color = colors.inkSecondary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
                fields()
                if (extraLabel != null) {
                    Text(
                        text = extraLabel,
                        style = typography.controlPillLabel,
                        color = colors.inkPrimary,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onExtra)
                            .padding(horizontal = 4.dp, vertical = 10.dp),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (cancelLabel != null) {
                        PromptButton(
                            label = cancelLabel,
                            primary = false,
                            onClick = onCancel,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    PromptButton(
                        label = confirmLabel,
                        primary = true,
                        enabled = confirmEnabled,
                        onClick = onConfirm,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun PromptButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = FocalTheme.colors
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(if (primary && enabled) colors.surfacePillActive else colors.surfacePillSubtle)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = FocalTheme.typography.controlPillLabel,
            color = when {
                !enabled -> colors.inkFaint
                primary -> colors.inkOnPillActive
                else -> colors.inkPrimary
            },
        )
    }
}

@Composable
internal fun PromptTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    imeAction: ImeAction,
    modifier: Modifier = Modifier,
    isPassword: Boolean = false,
    onDone: (() -> Unit)? = null,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
        cursorBrush = SolidColor(colors.inkPrimary),
        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = if (isPassword) KeyboardType.Password else KeyboardType.Text,
            imeAction = imeAction,
        ),
        keyboardActions = if (onDone != null) {
            KeyboardActions(onDone = { onDone() }, onGo = { onDone() })
        } else {
            KeyboardActions.Default
        },
        decorationBox = { field ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surfacePillSubtle)
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = typography.bodyCompact,
                        color = colors.inkFaint,
                    )
                }
                field()
            }
        },
        modifier = modifier.fillMaxWidth(),
    )
}
