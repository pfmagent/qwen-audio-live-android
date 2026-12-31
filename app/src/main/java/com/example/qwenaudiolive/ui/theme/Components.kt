@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.qwenaudiolive.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.LocalDark
import com.example.qwenaudiolive.design.Mono
import com.example.qwenaudiolive.design.Theme

@Composable
fun T(
    text: String,
    style: TextStyle = IosFont.body,
    color: Color = Theme.Text.primary,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    textAlign: TextAlign? = null,
) {
    Text(text = text, style = style, color = color, modifier = modifier, maxLines = maxLines, overflow = overflow, textAlign = textAlign)
}

@Composable
fun CardBox(
    modifier: Modifier = Modifier,
    color: Color = Theme.P.card.value,
    edge: Color = Theme.P.border.value,
    radius: Dp = 18.dp,
    padding: Dp = 14.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(radius))
            .background(color).border(1.dp, edge, RoundedCornerShape(radius)).padding(padding),
        content = content,
    )
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    Row(modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        T(text, IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.secondary, Modifier.weight(1f), maxLines = 1)
        if (trailing != null) T(trailing, IosFont.caption2, Theme.Text.secondary, maxLines = 1)
    }
}

@Composable
fun Pill(text: String, color: Color, modifier: Modifier = Modifier, filled: Boolean = false) {
    Box(
        modifier.clip(RoundedCornerShape(50)).background(if (filled) color else color.copy(alpha = 0.13f))
            .padding(horizontal = 9.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        T(text, IosFont.caption2.copy(fontWeight = FontWeight.SemiBold), if (filled) Color.White else color, maxLines = 1)
    }
}

@Composable
fun SegmentedPicker(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val dark = LocalDark.current
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(Theme.P.muted.resolve(dark)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for ((key, label) in options) {
            val on = key == selected
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(9.dp))
                    .background(if (on) Theme.P.card.resolve(dark) else Color.Transparent)
                    .clickable(enabled = enabled, indication = null, interactionSource = remember { MutableInteractionSource() }) { onSelect(key) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                T(label, IosFont.footnote.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal), if (on) Theme.Text.primary else Theme.Text.secondary, maxLines = 1)
            }
        }
    }
}

@Composable
fun ChoiceChips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = LocalDark.current
    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((key, label) in options) {
            val on = key == selected
            Box(
                Modifier.clip(RoundedCornerShape(12.dp))
                    .background(if (on) Theme.P.primary.resolve(dark) else Theme.P.muted.resolve(dark))
                    .border(1.dp, if (on) Theme.P.primary.resolve(dark) else Theme.P.border.resolve(dark), RoundedCornerShape(12.dp))
                    .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onSelect(key) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                T(label, IosFont.footnote.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal), if (on) Theme.P.primaryForeground.resolve(dark) else Theme.Text.primary, maxLines = 1)
            }
        }
    }
}

@Composable
fun QButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    danger: Boolean = false,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    compact: Boolean = false,
) {
    val dark = LocalDark.current
    val bg = when {
        danger -> Theme.P.destructive.resolve(dark)
        primary -> Theme.P.primary.resolve(dark)
        else -> Theme.P.muted.resolve(dark)
    }
    val fg = when {
        danger -> Color.White
        primary -> Theme.P.primaryForeground.resolve(dark)
        else -> Theme.Text.primary
    }
    Row(
        modifier.clip(RoundedCornerShape(if (compact) 12.dp else 16.dp))
            .background(if (enabled) bg else bg.copy(alpha = 0.4f))
            .clickable(enabled = enabled, indication = null, interactionSource = remember { MutableInteractionSource() }) { onClick() }
            .padding(horizontal = if (compact) 12.dp else 18.dp, vertical = if (compact) 8.dp else 13.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg.copy(alpha = if (enabled) 1f else 0.6f), modifier = Modifier.size(if (compact) 16.dp else 19.dp))
            Spacer(Modifier.width(7.dp))
        }
        T(text, (if (compact) IosFont.footnote else IosFont.callout).copy(fontWeight = FontWeight.SemiBold), fg.copy(alpha = if (enabled) 1f else 0.6f), maxLines = 1)
    }
}

@Composable
fun IconCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Theme.Text.primary,
    size: Dp = 40.dp,
    background: Color = Theme.P.muted.value,
) {
    Box(
        modifier.size(size).clip(CircleShape).background(background)
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(size * 0.5f))
    }
}

@Composable
fun QTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = true,
    minLines: Int = 1,
    password: Boolean = false,
    enabled: Boolean = true,
    mono: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    leading: (@Composable () -> Unit)? = null,
) {
    val dark = LocalDark.current
    val shape = RoundedCornerShape(12.dp)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = singleLine,
        minLines = minLines,
        textStyle = (if (mono) IosFont.footnote.copy(fontFamily = Mono) else IosFont.callout).copy(color = Theme.Text.primary),
        cursorBrush = SolidColor(Theme.Text.primary),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        modifier = modifier.fillMaxWidth().heightIn(min = 44.dp),
        decorationBox = { inner ->
            Row(
                Modifier.fillMaxWidth().clip(shape).background(Theme.P.grouped.resolve(dark))
                    .border(1.dp, Theme.P.border.resolve(dark), shape)
                    .padding(horizontal = 12.dp, vertical = if (singleLine) 11.dp else 10.dp),
                verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
            ) {
                if (leading != null) {
                    leading()
                    Spacer(Modifier.width(8.dp))
                }
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        T(placeholder, IosFont.callout, Theme.Text.tertiary, maxLines = if (singleLine) 1 else 3)
                    }
                    inner()
                }
            }
        },
    )
}

@Composable
fun SettingSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier.fillMaxWidth().clickable(enabled = enabled, indication = null, interactionSource = remember { MutableInteractionSource() }) { onChange(!checked) }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            T(title, IosFont.callout, if (enabled) Theme.Text.primary else Theme.Text.secondary)
            if (subtitle != null) T(subtitle, IosFont.footnote, Theme.Text.secondary, Modifier.padding(top = 2.dp))
        }
        Switch(
            checked = checked,
            onCheckedChange = { if (enabled) onChange(it) },
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Theme.P.primaryForeground.value,
                checkedTrackColor = Theme.P.primary.value,
                uncheckedThumbColor = Theme.P.mutedForeground.value,
                uncheckedTrackColor = Theme.P.muted.value,
                uncheckedBorderColor = Theme.P.border.value,
            ),
        )
    }
}

@Composable
fun RowLink(title: String, subtitle: String? = null, onClick: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onClick() }.padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            T(title, IosFont.callout, Theme.Text.primary)
            if (subtitle != null) T(subtitle, IosFont.footnote, Theme.Text.secondary, Modifier.padding(top = 2.dp))
        }
        trailing()
    }
}

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(Theme.P.line2.value))
}

@Composable
fun EmptyState(title: String, subtitle: String, icon: ImageVector? = null, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = Theme.Text.secondary, modifier = Modifier.size(34.dp))
        }
        T(title, IosFont.headline, Theme.Text.primary, textAlign = TextAlign.Center)
        T(subtitle, IosFont.footnote, Theme.Text.secondary, textAlign = TextAlign.Center)
    }
}

@Composable
fun HorizontalChips(items: List<String>, onPick: (String) -> Unit, modifier: Modifier = Modifier) {
    val dark = LocalDark.current
    Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (item in items) {
            Box(
                Modifier.clip(RoundedCornerShape(50)).background(Theme.P.muted.resolve(dark))
                    .border(1.dp, Theme.P.border.resolve(dark), RoundedCornerShape(50))
                    .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onPick(item) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                T(item, IosFont.footnote, Theme.Text.primary, maxLines = 1)
            }
        }
    }
}

@Composable
fun MonoBlock(text: String, modifier: Modifier = Modifier, maxHeight: Dp = 220.dp) {
    val scroll = rememberScrollState()
    Box(modifier.fillMaxWidth().heightIn(max = maxHeight).clip(RoundedCornerShape(12.dp))
        .background(Theme.P.surfaceCard.value).border(1.dp, Theme.P.border.value, RoundedCornerShape(12.dp))
        .verticalScroll(scroll).padding(10.dp)) {
        T(text, IosFont.footnote.copy(fontFamily = Mono, lineHeight = 18.sp), Theme.Text.primary)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        containerColor = Theme.P.background.value,
        contentColor = Theme.Text.primary,
        dragHandle = null,
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                T(title, IosFont.title3.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f), maxLines = 1)
                IconCircleButton(Icons.Rounded.Close, "关闭", onDismiss, size = 34.dp)
            }
            content()
        }
    }
}

@Composable
fun TopBar(title: String, subtitle: String? = null, actions: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            T(title, IosFont.title2.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, maxLines = 1)
            if (subtitle != null) T(subtitle, IosFont.footnote, Theme.Text.secondary, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
        }
        actions()
    }
}
