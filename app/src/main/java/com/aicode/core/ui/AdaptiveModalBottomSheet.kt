package com.aicode.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetDefaults
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aicode.core.theme.Spacing

/**
 * 修复 Material3 ModalBottomSheet 已知 bug（issuetracker 486562294）：
 * 内容接近全屏高度且有可滚动区域时，快速上滑 fling 到内容边界，未消费的向上速度会传给
 * sheet 的拖拽状态，导致 sheet 反复「向下拖动再弹回」振荡。
 *
 * 挂到可滚动内容外层：sheet 已完全展开时吞掉惯性动画每帧的剩余竖向位移与向上的剩余速度，
 * 避免驱动 sheet 的 AnchoredDraggableState；仅在子滚动消费后拦截，保留内容惯性和手指拖动。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberSheetFlingFix(sheetState: SheetState): NestedScrollConnection =
    remember(sheetState) {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset =
                if (source == NestedScrollSource.SideEffect &&
                    (sheetState.currentValue == SheetValue.Expanded || sheetState.targetValue == SheetValue.Expanded)
                ) {
                    // 惯性每帧的剩余位移也会驱动底栏；只拦截结束速度无法阻止边界处的往返振荡。
                    Offset(0f, available.y)
                } else {
                    Offset.Zero
                }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
                if ((sheetState.currentValue == SheetValue.Expanded || sheetState.targetValue == SheetValue.Expanded) && available.y < 0f) {
                    available
                } else {
                    Velocity.Zero
                }
        }
    }

/**
 * 自适应模态底栏/弹窗：
 * - 竖屏紧凑屏（< 600dp）：底部浮起的圆角卡片，保留拖拽手柄与下拉手势，
 *   并内置 [rememberSheetFlingFix] 杜绝快速滑动到边界时的抽搐振荡；
 * - 横屏 / 宽屏：规范居中模态 [Dialog]。M3 的 ModalBottomSheet 在横屏会自行切成「贴底窄卡片」，
 *   底部圆角与下半截内容都会被裁，因此横屏一律走 Dialog，不再需要各调用方单独传 forceDialog；
 * - 内容统一受屏幕高度 85% 上限约束。默认由外层提供可滚动容器，静态内容再多也不会被裁；
 *   内部已自带滚动（LazyColumn / verticalScroll / weight 等）的调用方传 scrollable = false，
 *   避免嵌套滚动冲突与有界高度约束被破坏。
 *
 * 默认的 [sheetState] 走 skipPartiallyExpanded：M3 只在内容高于半屏时才提供「半展开」锚点，
 * 且默认会停在那里——用户看到的就是「弹层只显示了一半、下面被挡住」，与裁切无异。
 * 这里统一直接展开到底，超出部分由滚动承载。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdaptiveModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    shape: Shape = RoundedCornerShape(20.dp),
    containerColor: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = contentColorFor(containerColor),
    tonalElevation: Dp = BottomSheetDefaults.Elevation,
    scrimColor: Color = BottomSheetDefaults.ScrimColor,
    dragHandle: @Composable (() -> Unit)? = { BottomSheetDefaults.DragHandle() },
    contentWindowInsets: @Composable () -> WindowInsets = { BottomSheetDefaults.windowInsets },
    properties: ModalBottomSheetProperties = ModalBottomSheetDefaults.properties,
    sheetGesturesEnabled: Boolean = true,
    dialogMaxWidth: Dp = 560.dp,
    /**
     * 强制走居中 Dialog 形态。横屏现在由本组件自动判定，此参数仅保留兼容旧调用方。
     */
    forceDialog: Boolean = false,
    /** 内容是否已自带垂直滚动；true（默认）由外层统一套可滚动容器，false 仅限制高度。 */
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.screenHeightDp < configuration.screenWidthDp
    val maxContentHeight = (configuration.screenHeightDp * 0.85f).dp
    val useBottomSheet = isCompactWidth() && !forceDialog && !isLandscape
    val flingFix = rememberSheetFlingFix(sheetState)
    val scrollState = rememberScrollState()

    // 竖屏底栏卡片要浮在系统导航条之上。navigationBars 必须在 Activity 侧读取：
    // ModalBottomSheet 自带 dialog 窗口，在弹层内部读到的系统栏 inset 恒为 0。
    val navBarBottom = WindowInsets.navigationBars
        .asPaddingValues(LocalDensity.current)
        .calculateBottomPadding()
    val sheetBottomGap = maxOf(Spacing.lg, navBarBottom + Spacing.sm)

    val contentModifier = Modifier
        .fillMaxWidth()
        .heightIn(max = maxContentHeight)

    if (useBottomSheet) {
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            // 底部留出间距 + 四角圆角：卡片不再贴死屏幕底边，底边圆角也不会被屏幕边缘切掉。
            modifier = modifier.padding(bottom = sheetBottomGap),
            sheetState = sheetState,
            shape = shape,
            containerColor = containerColor,
            contentColor = contentColor,
            tonalElevation = tonalElevation,
            scrimColor = scrimColor,
            dragHandle = dragHandle,
            contentWindowInsets = contentWindowInsets,
            properties = properties,
            sheetGesturesEnabled = sheetGesturesEnabled
        ) {
            // nestedScroll 必须包在 verticalScroll 外层：只有这样滚动后剩余的位移才会经过
            // fling 修复，否则快速滑到内容边界时 sheet 会「拖下去又弹回」来回振荡。
            Column(
                modifier = contentModifier
                    .nestedScroll(flingFix)
                    .then(if (scrollable) Modifier.verticalScroll(scrollState) else Modifier)
            ) {
                content()
            }
        }
    } else {
        Dialog(
            onDismissRequest = onDismissRequest,
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = modifier
                    .widthIn(min = 280.dp, max = dialogMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.xl),
                shape = RoundedCornerShape(16.dp),
                color = containerColor,
                contentColor = contentColor,
                tonalElevation = tonalElevation
            ) {
                Column(
                    modifier = contentModifier
                        .then(if (scrollable) Modifier.verticalScroll(scrollState) else Modifier)
                        .padding(top = Spacing.md)
                ) {
                    content()
                }
            }
        }
    }
}
