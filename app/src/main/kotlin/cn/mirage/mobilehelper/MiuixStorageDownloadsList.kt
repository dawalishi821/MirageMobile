package cn.mirage.mobilehelper

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.function.Consumer
import java.util.function.IntConsumer
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SmoothRoundedCornerShape

internal data class StorageRowItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val sizeLabel: String,
)

@SuppressLint("ViewConstructor")
internal class MiuixStorageDownloadsHeader(
    activity: ComponentActivity,
    private val onFilterSelected: IntConsumer,
    private val onToggleSelectAll: Consumer<Boolean>,
) : MiuixView(activity) {
    private var selectedFilter by mutableIntStateOf(0)
    private var filterLabels by mutableStateOf(emptyList<String>())
    private var totalCount by mutableIntStateOf(0)
    private var selectedCount by mutableIntStateOf(0)
    private var selectedSizeLabel by mutableStateOf("")
    private var busy by mutableStateOf(false)

    @MainThread
    fun render(
        filterIndex: Int,
        labels: List<String>,
        total: Int,
        selected: Int,
        selectedSize: String,
        isBusy: Boolean,
    ) {
        selectedFilter = filterIndex
        filterLabels = labels.toList()
        totalCount = total
        selectedCount = selected
        selectedSizeLabel = selectedSize
        busy = isBusy
    }

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        val allSelected = totalCount > 0 && selectedCount == totalCount
        val hasItems = totalCount > 0

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colorResource(R.color.mirage_settings)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = WindowLayout.SETTINGS_MAX_WIDTH_DP.dp)
                    .fillMaxWidth()
                    .padding(horizontal = MirageSpace.PAGE_MARGIN.dp, vertical = MirageSpace.S.dp),
                verticalArrangement = Arrangement.spacedBy(MirageSpace.S.dp),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = SmoothRoundedCornerShape(14.dp),
                    color = colors.surface,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp)
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        filterLabels.forEachIndexed { index, label ->
                            val active = index == selectedFilter
                            val shape = SmoothRoundedCornerShape(10.dp)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(shape)
                                    .background(if (active) colors.primary else Color.Transparent)
                                    .selectable(
                                        selected = active,
                                        enabled = !busy,
                                        role = Role.Tab,
                                        onClick = { onFilterSelected.accept(index) },
                                    )
                                    .heightIn(min = 40.dp)
                                    .padding(horizontal = 6.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    color = if (active) colors.onPrimary else colors.onSurfaceSecondary,
                                    fontSize = MirageType.FOOTNOTE.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier
                            .toggleable(
                                value = allSelected,
                                enabled = hasItems && !busy,
                                role = Role.Checkbox,
                                onValueChange = { onToggleSelectAll.accept(it) },
                            )
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Checkbox(
                            checked = allSelected,
                            onCheckedChange = null,
                            enabled = hasItems && !busy,
                        )
                        Text(
                            text = if (allSelected) {
                                AppLocale.tr("取消全选", "Deselect All")
                            } else {
                                AppLocale.tr("全选", "Select All")
                            },
                            color = if (hasItems && !busy) colors.onSurface else colors.onSurfaceSecondary,
                            fontSize = MirageType.SUBHEAD.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    val summary = when {
                        selectedCount > 0 -> AppLocale.trf(
                            "已选 %d/%d · %s",
                            "%d/%d selected · %s",
                            selectedCount,
                            totalCount,
                            selectedSizeLabel,
                        )
                        hasItems -> AppLocale.trf(
                            "按大小降序 · %d 项",
                            "By size · %d items",
                            totalCount,
                        )
                        else -> ""
                    }
                    if (summary.isNotEmpty()) {
                        Text(
                            text = summary,
                            color = colors.onSurfaceSecondary,
                            fontSize = MirageType.FOOTNOTE.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            HorizontalDivider()
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixStorageDownloadsList(
    activity: ComponentActivity,
    private val onToggleItem: Consumer<String>,
) : MiuixView(activity) {
    private var rows by mutableStateOf(emptyList<StorageRowItem>())
    private var selectedIds by mutableStateOf(emptySet<String>())
    private var emptyMessage by mutableStateOf("")
    private var loading by mutableStateOf(true)
    private var busy by mutableStateOf(false)

    @MainThread
    fun render(
        items: List<StorageRowItem>,
        selected: Set<String>,
        emptyText: String,
        isLoading: Boolean,
        isBusy: Boolean,
    ) {
        rows = items.toList()
        selectedIds = selected.toSet()
        emptyMessage = emptyText
        loading = isLoading
        busy = isBusy
    }

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = SmoothRoundedCornerShape(MirageSpace.RADIUS_CARD.dp),
            color = colors.surface,
        ) {
            when {
                loading -> PlaceholderMessage(
                    text = AppLocale.tr("正在计算已下载壁纸…", "Scanning downloaded wallpapers…"),
                )
                rows.isEmpty() -> PlaceholderMessage(text = emptyMessage)
                else -> {
                    Column(Modifier.fillMaxWidth()) {
                        rows.forEachIndexed { index, item ->
                            StorageDownloadRow(
                                item = item,
                                checked = item.id in selectedIds,
                                enabled = !busy,
                                onToggle = { onToggleItem.accept(item.id) },
                            )
                            if (index + 1 < rows.size) {
                                HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PlaceholderMessage(text: String, modifier: Modifier = Modifier) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 36.dp, horizontal = MirageSpace.L.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                color = MiuixTheme.colorScheme.onSurfaceSecondary,
                fontSize = MirageType.SUBHEAD.sp,
                textAlign = TextAlign.Center,
            )
        }
    }

    @Composable
    private fun StorageDownloadRow(
        item: StorageRowItem,
        checked: Boolean,
        enabled: Boolean,
        onToggle: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val colors = MiuixTheme.colorScheme
        Row(
            modifier = modifier
                .fillMaxWidth()
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { onToggle() },
                )
                .heightIn(min = 58.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MirageSpace.M.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.title,
                    color = colors.onSurface,
                    fontSize = MirageType.BODY.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.subtitle.isNotEmpty()) {
                    Text(
                        text = item.subtitle,
                        color = colors.onSurfaceSecondary,
                        fontSize = MirageType.CAPTION.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = item.sizeLabel,
                color = colors.onSurface,
                fontSize = MirageType.SUBHEAD.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@SuppressLint("ViewConstructor")
internal class MiuixStorageDeleteBar(
    activity: ComponentActivity,
    private val onDelete: Runnable,
) : MiuixView(activity) {
    private var label by mutableStateOf("")
    private var actionEnabled by mutableStateOf(false)

    @MainThread
    fun render(text: String, enabled: Boolean) {
        label = text
        actionEnabled = enabled
    }

    @Composable
    override fun MiuixContent() {
        val colors = MiuixTheme.colorScheme
        val errorColor = colorResource(R.color.mirage_error)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = colors.surface,
        ) {
            Column(Modifier.fillMaxWidth()) {
                HorizontalDivider()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MirageSpace.PAGE_MARGIN.dp, vertical = MirageSpace.M.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Button(
                        onClick = { if (actionEnabled) onDelete.run() },
                        modifier = Modifier
                            .widthIn(max = WindowLayout.SETTINGS_MAX_WIDTH_DP.dp)
                            .fillMaxWidth(),
                        enabled = actionEnabled,
                        minHeight = 48.dp,
                        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        colors = ButtonDefaults.buttonColors(
                            color = colors.secondaryVariant,
                            disabledColor = colors.disabledSecondaryVariant,
                        ),
                    ) {
                        Text(
                            text = label,
                            color = if (actionEnabled) errorColor else colors.onSurfaceSecondary,
                            style = MiuixTheme.textStyles.button,
                            fontSize = MirageType.SUBHEAD.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}
