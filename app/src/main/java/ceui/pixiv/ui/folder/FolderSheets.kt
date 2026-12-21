package ceui.pixiv.ui.folder

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.db.folder.FolderItemPreview
import ceui.pixiv.db.folder.FolderItemSnapshot
import ceui.pixiv.db.folder.FolderItemType
import ceui.pixiv.db.folder.FolderMaterial
import ceui.pixiv.db.folder.FolderPickerCandidate
import ceui.pixiv.db.folder.UserFolderEntity
import ceui.pixiv.db.folder.UserFolderRepository
import ceui.pixiv.db.folder.UserFolderSummary
import ceui.pixiv.db.mirror.FollowingFolderFilter
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.rowSurface
import ceui.pixiv.witstudio.theme.sectionLabel
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val WIT_TEXT_1 = ceui.pixiv.witstudio.R.color.wit_text_1
private val WIT_TEXT_2 = ceui.pixiv.witstudio.R.color.wit_text_2
private val WIT_TEXT_3 = ceui.pixiv.witstudio.R.color.wit_text_3

/**
 * 确认删除文件夹弹窗（使用 V3 `WitDialog` + `ACTION_PROP_NEGATIVE`，明确告知仅移除归类不取消关注/收藏）。
 */
fun showDeleteFolderDialog(
    context: Context,
    folderName: String,
    onConfirm: () -> Unit,
) {
    WitDialog.MessageDialogBuilder(context)
        .setTitle(context.getString(R.string.folders_delete_title, folderName))
        .setMessage(context.getString(R.string.folders_delete_message))
        .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
        .addAction(0, R.string.folders_delete, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
            dialog.dismiss()
            onConfirm()
        }
        .show()
}

/**
 * 新建 / 编辑文件夹外观 BottomSheet：
 * 顶部内置实时可点击互动的 3D [SkeuomorphicFolderView]，换色与换材质当帧反馈；
 * 提交期间锁定按钮，仅在云端写入成功后关闭面板，失败保留已填内容并复用同一 `requestId` 安全重试。
 */
fun showFolderEditorSheet(
    context: Context,
    lifecycleScope: LifecycleCoroutineScope,
    initial: UserFolderEntity? = null,
    initialPreviews: List<FolderItemPreview> = emptyList(),
    initialItemCount: Int = initialPreviews.size,
    onSubmit: suspend (
        name: String,
        description: String,
        colorHex: String,
        material: FolderMaterial,
        requestId: String,
    ) -> Result<*>,
): WitBottomSheet {
    val sheet = WitBottomSheet(context, cornerRadiusDp = 28)
    val palette = V3Palette.from(context)
    val createRequestId = UUID.randomUUID().toString()
    var saving = false

    var selectedHex = initial?.colorHex.orEmpty()
    var selectedMaterial = initial?.folderMaterial ?: FolderMaterial.SOLID

    val scroll = ScrollView(context).apply {
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_NEVER
    }
    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(20), context.dp(4), context.dp(20), context.dp(20))
        clipChildren = false
        clipToPadding = false
    }
    scroll.addView(root, ViewGroup.LayoutParams(-1, -2))

    // 标题
    val titleRes = if (initial == null) R.string.folders_editor_title_create else R.string.folders_editor_title_edit
    root.addView(
        context.label(context.getString(titleRes), 20f, 800, context.color(WIT_TEXT_1)).apply {
            lineHeightRatio(1.25f)
        },
        LinearLayout.LayoutParams(-1, -2),
    )

    // 实时 3D 拟物文件夹预览舞台
    val previewStage = FrameLayout(context).apply {
        clipChildren = false
        clipToPadding = false
        background = context.card(22)
        setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(12))
    }
    val previewFolder = SkeuomorphicFolderView(context).apply {
        bindFolder(
            colorHex = selectedHex,
            material = selectedMaterial,
            tabBadgeText = if (initialItemCount > 0) initialItemCount.toString() else "0",
            previews = initialPreviews,
            isOpen = false,
            animateStateChange = false,
        )
    }
    previewStage.addView(
        previewFolder,
        FrameLayout.LayoutParams(context.dp(168), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
    )
    root.addView(
        previewStage,
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) },
    )

    fun refreshPreview() {
        previewFolder.bindFolder(
            colorHex = selectedHex,
            material = selectedMaterial,
            tabBadgeText = if (initialItemCount > 0) initialItemCount.toString() else "0",
            previews = initialPreviews,
            isOpen = previewFolder.isOpen(),
            animateStateChange = false,
        )
    }

    // 名称输入框
    val nameInput = createV3TextInput(
        context = context,
        palette = palette,
        hint = context.getString(R.string.folders_editor_name_hint),
        initialText = initial?.name.orEmpty(),
        maxLength = 40,
        singleLine = true,
    )
    root.addView(
        nameInput,
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(16) },
    )

    // 备注输入框
    val descInput = createV3TextInput(
        context = context,
        palette = palette,
        hint = context.getString(R.string.folders_editor_desc_hint),
        initialText = initial?.description.orEmpty(),
        maxLength = 120,
        singleLine = false,
    )
    root.addView(
        descInput,
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) },
    )

    // 色调选择行（9 枚 48dp 触控色板）
    root.addView(
        context.sectionLabel(context.getString(R.string.folders_editor_color_label)),
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) },
    )
    val swatchScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
    }
    val swatchRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    swatchScroll.addView(swatchRow, ViewGroup.LayoutParams(-2, -2))

    val swatchViews = ArrayList<Pair<String, FrameLayout>>()
    fun updateSwatchSelection() {
        for ((hex, container) in swatchViews) {
            val selected = hex.equals(selectedHex, ignoreCase = true)
            val ring = container.getChildAt(0)
            val check = container.getChildAt(2)
            ring.isVisible = selected
            check.isVisible = selected
        }
    }

    FolderColorPresets.ALL.forEach { preset ->
        val fillColor = FolderColorPresets.parseHexOrNull(preset.hex) ?: palette.primary
        val cell = FrameLayout(context).apply {
            minimumWidth = context.dp(48)
            minimumHeight = context.dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = if (preset.hex.isEmpty()) {
                context.getString(R.string.folders_editor_color_theme)
            } else {
                preset.hex
            }
            pressScale(0.92f)
        }
        val ring = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(context.dpF(2.5f).roundToInt().coerceAtLeast(context.dp(2)), fillColor)
            }
        }
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(fillColor)
                setStroke(context.hairlinePx(), palette.cardHairline)
            }
        }
        val check = TextView(context).apply {
            text = if (preset.hex.isEmpty()) "★" else "✓"
            textSize = 13f
            typeface = context.v3Font(800)
            gravity = Gravity.CENTER
            val luma = FolderColorPalette.relativeLuminance(fillColor)
            setTextColor(if (luma > 0.5) 0xFF11131A.toInt() else Color.WHITE)
        }
        cell.addView(ring, FrameLayout.LayoutParams(context.dp(40), context.dp(40), Gravity.CENTER))
        cell.addView(dot, FrameLayout.LayoutParams(context.dp(32), context.dp(32), Gravity.CENTER))
        cell.addView(check, FrameLayout.LayoutParams(context.dp(32), context.dp(32), Gravity.CENTER))
        cell.setOnClickListener {
            WitHaptics.selection(it)
            selectedHex = preset.hex
            updateSwatchSelection()
            refreshPreview()
        }
        swatchViews += preset.hex to cell
        swatchRow.addView(
            cell,
            LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply {
                marginEnd = context.dp(4)
            },
        )
    }
    updateSwatchSelection()
    root.addView(
        swatchScroll,
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
    )

    // 材质三段切换（立体 / 磨砂玻璃 / 哑光）
    root.addView(
        context.sectionLabel(context.getString(R.string.folders_editor_material_label)),
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(16) },
    )
    val materialRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    val materialDefs = listOf(
        FolderMaterial.SOLID to R.string.folders_material_solid,
        FolderMaterial.GLASS to R.string.folders_material_glass,
        FolderMaterial.MATTE to R.string.folders_material_matte,
    )
    val materialButtons = ArrayList<Pair<FolderMaterial, TextView>>()
    fun updateMaterialButtons() {
        val outer = context.dpF(18f)
        val inner = context.dpF(6f)
        materialButtons.forEachIndexed { idx, (mat, btn) ->
            val selected = mat == selectedMaterial
            val startR = if (idx == 0) outer else inner
            val endR = if (idx == materialButtons.lastIndex) outer else inner
            val bg = GradientDrawable().apply {
                cornerRadii = floatArrayOf(startR, startR, endR, endR, endR, endR, startR, startR)
                setColor(if (selected) palette.primary else palette.cardFill)
                setStroke(context.hairlinePx(), if (selected) palette.primary else palette.cardHairline)
            }
            btn.background = context.ripple(
                bg,
                GradientDrawable().apply {
                    cornerRadii = floatArrayOf(startR, startR, endR, endR, endR, endR, startR, startR)
                    setColor(Color.WHITE)
                },
            )
            btn.setTextColor(if (selected) palette.onPrimary else context.color(WIT_TEXT_2))
        }
    }
    materialDefs.forEachIndexed { idx, (mat, labelRes) ->
        val btn = context.label(context.getString(labelRes), 13f, 600).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(48)
            isClickable = true
            isFocusable = true
            pressScale(0.97f)
            setOnClickListener {
                WitHaptics.selection(it)
                selectedMaterial = mat
                updateMaterialButtons()
                refreshPreview()
            }
        }
        materialButtons += mat to btn
        materialRow.addView(
            btn,
            LinearLayout.LayoutParams(0, context.dp(48), 1f).apply {
                if (idx > 0) marginStart = context.dp(3)
            },
        )
    }
    updateMaterialButtons()
    root.addView(
        materialRow,
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
    )

    // 底部确认按钮
    val submitLabel = context.getString(if (initial == null) R.string.folders_editor_create else R.string.folders_editor_save)
    val submitBtn = context.pillButton(submitLabel, primary = true) {}
    submitBtn.setOnClickListener {
        if (saving) return@setOnClickListener
        val name = nameInput.text?.toString()?.trim().orEmpty()
        if (name.isEmpty()) {
            WitHaptics.reject(nameInput)
            Toast.makeText(context, R.string.folders_editor_name_required, Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        saving = true
        submitBtn.isEnabled = false
        submitBtn.alpha = 0.6f
        val desc = descInput.text?.toString()?.trim().orEmpty()
        lifecycleScope.launch {
            val result = onSubmit(name, desc, selectedHex, selectedMaterial, createRequestId)
            result.onSuccess {
                WitHaptics.confirm(root)
                if (sheet.isShowing) sheet.dismiss()
            }.onFailure { err ->
                saving = false
                if (sheet.isShowing) {
                    submitBtn.isEnabled = true
                    submitBtn.alpha = 1f
                    WitHaptics.reject(submitBtn)
                }
                Toast.makeText(
                    context,
                    err.message ?: context.getString(R.string.folders_err_action_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    root.addView(
        submitBtn,
        LinearLayout.LayoutParams(-1, context.dp(50)).apply { topMargin = context.dp(22) },
    )

    sheet.setSheetContent(scroll)
    sheet.show()
    return sheet
}

/**
 * 单项归类 BottomSheet：将任意一位画师、一个画单或一个收藏标签勾选收入 0..N 个文件夹，
 * 支持面板内直接「+ 新建文件夹并加入」。
 */
fun showItemFolderPickerSheet(
    context: Context,
    lifecycleScope: LifecycleCoroutineScope,
    repository: UserFolderRepository,
    snapshot: FolderItemSnapshot,
    onSaved: ((Set<Long>) -> Unit)? = null,
): WitBottomSheet {
    val sheet = WitBottomSheet(context, cornerRadiusDp = 28)
    val palette = V3Palette.from(context)

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(20), context.dp(4), context.dp(20), context.dp(18))
    }

    // 顶部标题与当前对象预览条
    root.addView(
        context.label(context.getString(R.string.folders_picker_title), 20f, 800, context.color(WIT_TEXT_1)),
        LinearLayout.LayoutParams(-1, -2),
    )
    root.addView(
        context.label(context.getString(R.string.folders_picker_subtitle), 13f, 400, context.color(WIT_TEXT_2)).apply {
            lineHeightRatio(1.4f)
        },
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) },
    )

    val itemBanner = buildSnapshotHeaderCard(context, palette, snapshot)
    root.addView(
        itemBanner,
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(12) },
    )

    // 文件夹列表容器（受限于屏幕高度可滚动）
    val listContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    val listScroll = ScrollView(context).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(listContainer, ViewGroup.LayoutParams(-1, -2))
    }
    val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(context.dp(180))
    root.addView(
        listScroll,
        LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(14)
        },
    )
    listScroll.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
        if (v.height > maxListHeight) {
            v.layoutParams = (v.layoutParams as LinearLayout.LayoutParams).apply { height = maxListHeight }
        }
    }

    val selectedIds = LinkedHashSet<Long>()
    var initialIds: Set<Long> = emptySet()
    var foldersSnapshot: List<UserFolderSummary> = emptyList()
    var userTouchedSelection = false
    var saving = false

    val confirmBtn = context.pillButton(context.getString(R.string.folders_picker_confirm, 0), primary = true) {}
    fun updateConfirmLabel() {
        confirmBtn.text = if (selectedIds.isEmpty() && initialIds.isNotEmpty()) {
            context.getString(R.string.folders_picker_confirm_clear)
        } else {
            context.getString(R.string.folders_picker_confirm, selectedIds.size)
        }
    }

    fun renderFolderRows() {
        listContainer.removeAllViews()
        if (foldersSnapshot.isEmpty()) {
            listContainer.addView(
                context.label(context.getString(R.string.folders_picker_empty), 13f, 400, context.color(WIT_TEXT_2)).apply {
                    gravity = Gravity.CENTER
                    setPadding(context.dp(12), context.dp(24), context.dp(12), context.dp(24))
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            updateConfirmLabel()
            return
        }

        foldersSnapshot.forEachIndexed { idx, summary ->
            val checked = selectedIds.contains(summary.id)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(60)
                setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
                background = context.rowSurface(idx, foldersSnapshot.size)
                isClickable = true
                isFocusable = true
            }
            val icon = MiniSkeuomorphicFolderIcon(context).apply {
                bind(summary.colorHex, summary.material, hasItems = summary.itemCount > 0)
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            textCol.addView(
                context.label(summary.name, 15f, 700, context.color(WIT_TEXT_1)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            textCol.addView(
                context.label(formatFolderCompositionShort(context, summary), 12f, 400, context.color(WIT_TEXT_2)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
            )
            val checkBadge = buildCheckBadge(context, palette, checked)
            row.addView(icon, LinearLayout.LayoutParams(context.dp(38), context.dp(38)))
            row.addView(
                textCol,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = context.dp(12)
                    marginEnd = context.dp(10)
                },
            )
            row.addView(checkBadge, LinearLayout.LayoutParams(context.dp(26), context.dp(26)))
            row.setOnClickListener {
                userTouchedSelection = true
                val nowChecked = if (selectedIds.contains(summary.id)) {
                    selectedIds.remove(summary.id)
                    false
                } else {
                    selectedIds.add(summary.id)
                    true
                }
                WitHaptics.toggle(row, nowChecked)
                updateCheckBadge(context, palette, checkBadge, nowChecked)
                updateConfirmLabel()
            }
            listContainer.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (idx > 0) topMargin = context.dp(2)
                },
            )
        }
        updateConfirmLabel()
    }

    // 快捷「新建文件夹并加入」按钮
    val quickNewBtn = context.pillButton(
        text = context.getString(R.string.folders_picker_new_and_add),
        primary = false,
        icon = R.drawable.ic_v3_folder_add_24,
    ) {
        showFolderEditorSheet(context, lifecycleScope) { name, desc, colorHex, material, reqId ->
            repository.createFolder(name, desc, colorHex, material, requestId = reqId)
                .onSuccess { created ->
                    userTouchedSelection = true
                    selectedIds.add(created.id)
                    if (sheet.isShowing) {
                        renderFolderRows()
                    }
                    Toast.makeText(
                        context,
                        context.getString(R.string.folders_created_toast, created.name),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
        }
    }
    root.addView(
        quickNewBtn,
        LinearLayout.LayoutParams(-1, context.dp(48)).apply { topMargin = context.dp(12) },
    )

    confirmBtn.setOnClickListener {
        if (saving) return@setOnClickListener
        saving = true
        confirmBtn.isEnabled = false
        lifecycleScope.launch {
            repository.setItemFolders(snapshot, selectedIds.toList())
                .onSuccess { saved ->
                    WitHaptics.confirm(confirmBtn)
                    Toast.makeText(context, R.string.folders_saved_memberships_toast, Toast.LENGTH_SHORT).show()
                    if (sheet.isShowing) sheet.dismiss()
                    onSaved?.invoke(saved)
                }
                .onFailure { err ->
                    saving = false
                    confirmBtn.isEnabled = true
                    WitHaptics.reject(confirmBtn)
                    Toast.makeText(
                        context,
                        err.message ?: context.getString(R.string.folders_err_action_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
        }
    }
    root.addView(
        confirmBtn,
        LinearLayout.LayoutParams(-1, context.dp(50)).apply { topMargin = context.dp(10) },
    )

    sheet.setSheetContent(root)
    sheet.show()

    // 异步拉取云端最新快照 + 观察本地文件夹与该对象归属：
    // 在用户主动改选前，云端同步落库后自动回填最新勾选态，防止首次进入时未同步导致误清已有云端归类。
    val observeJob = lifecycleScope.launch {
        launch { repository.syncFromServer(force = false) }
        launch {
            repository.observeItemFolderIds(snapshot.itemKey).collect { ids ->
                initialIds = ids
                if (!userTouchedSelection) {
                    selectedIds.clear()
                    selectedIds.addAll(ids)
                    renderFolderRows()
                } else {
                    updateConfirmLabel()
                }
            }
        }
        launch {
            repository.observeFolderSummaries().collect { list ->
                foldersSnapshot = list
                renderFolderRows()
            }
        }
    }
    sheet.setOnDismissListener { observeJob.cancel() }
    return sheet
}

/**
 * 统一三合一「添加内容」多选 BottomSheet（已关注画师 | 画单 | 收藏标签）。
 * Lite 渠道自动隐藏不可用的「画单」分栏；加载失败时展示可重试提示而非误报空态；
 * 保存变更仅在云端成功后关闭，失败保留全部勾选供直接重试。
 */
fun showFolderAddContentSheet(
    context: Context,
    lifecycleScope: LifecycleCoroutineScope,
    repository: UserFolderRepository,
    folderId: Long,
    folderName: String,
    existingItemKeys: Set<String>,
    onCommit: suspend (add: List<FolderItemSnapshot>, removeKeys: List<String>) -> Result<*>,
): WitBottomSheet {
    val sheet = WitBottomSheet(context, cornerRadiusDp = 28)
    val palette = V3Palette.from(context)

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(18), context.dp(4), context.dp(18), context.dp(16))
    }

    root.addView(
        context.label(context.getString(R.string.folders_add_sheet_title, folderName), 19f, 800, context.color(WIT_TEXT_1)),
        LinearLayout.LayoutParams(-1, -2),
    )

    // 分段 Tab：已关注画师 / [画单] / 收藏标签
    var activeTab = FolderItemType.ARTIST
    val tabRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    val tabDefs = buildList {
        add(FolderItemType.ARTIST to R.string.folders_add_tab_artists)
        if (ArtlistNavigation.isAvailable()) {
            add(FolderItemType.ARTLIST to R.string.folders_add_tab_artlists)
        }
        add(FolderItemType.BOOKMARK_TAG to R.string.folders_add_tab_bookmark_tags)
    }
    val tabButtons = ArrayList<Pair<FolderItemType, TextView>>()
    val searchInput = createV3TextInput(
        context = context,
        palette = palette,
        hint = context.getString(R.string.folders_add_search_hint),
        initialText = "",
        maxLength = 60,
        singleLine = true,
    )

    val loadedByType = HashMap<FolderItemType, List<FolderPickerCandidate>>()
    val failedByType = HashMap<FolderItemType, String>()
    val loadingByType = HashSet<FolderItemType>()
    val selectedSnapshots = LinkedHashMap<String, FolderItemSnapshot>()
    val baselineKeys = LinkedHashSet<String>(existingItemKeys)
    val checkedKeys = LinkedHashSet<String>(existingItemKeys)
    var userTouchedAddSelection = false
    var savingChanges = false
    val activeJobs = ArrayList<Job>()

    val progressBar = ProgressBar(context).apply { isVisible = false }
    val emptyContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(context.dp(16), context.dp(24), context.dp(16), context.dp(24))
        isVisible = false
    }
    val emptyView = context.label("", 13f, 400, context.color(WIT_TEXT_2)).apply {
        gravity = Gravity.CENTER
    }
    val retryBtn = context.pillButton(context.getString(R.string.retry), primary = false) {}.apply {
        isVisible = false
    }
    emptyContainer.addView(emptyView, LinearLayout.LayoutParams(-1, -2))
    emptyContainer.addView(
        retryBtn,
        LinearLayout.LayoutParams(-2, context.dp(42)).apply { topMargin = context.dp(12) },
    )

    val saveBtn = context.pillButton(context.getString(R.string.folders_add_no_changes), primary = true) {}

    fun updateSaveButton() {
        val addCount = checkedKeys.count { it !in baselineKeys }
        val removeCount = baselineKeys.count { it !in checkedKeys }
        if (addCount == 0 && removeCount == 0) {
            saveBtn.text = context.getString(R.string.folders_add_no_changes)
            saveBtn.isEnabled = false
            saveBtn.alpha = 0.5f
        } else {
            val diff = buildString {
                append(context.getString(R.string.folders_add_save_changes))
                append(" (")
                if (addCount > 0) append("+$addCount")
                if (addCount > 0 && removeCount > 0) append(" / ")
                if (removeCount > 0) append("-$removeCount")
                append(")")
            }
            saveBtn.text = diff
            saveBtn.isEnabled = !savingChanges
            saveBtn.alpha = if (savingChanges) 0.6f else 1f
        }
    }

    val adapter = PickerCandidateAdapter(
        palette = palette,
        isChecked = { key -> checkedKeys.contains(key) },
        onToggle = { candidate ->
            userTouchedAddSelection = true
            val key = candidate.snapshot.itemKey
            val nowChecked = if (checkedKeys.contains(key)) {
                checkedKeys.remove(key)
                false
            } else {
                checkedKeys.add(key)
                selectedSnapshots[key] = candidate.snapshot
                true
            }
            updateSaveButton()
            nowChecked
        },
    )

    val recycler = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context)
        this.adapter = adapter
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    fun applyFilterAndRender() {
        val loading = loadingByType.contains(activeTab)
        val errorMsg = failedByType[activeTab]
        val raw = loadedByType[activeTab].orEmpty()
        val q = searchInput.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val filtered = if (q.isEmpty()) raw else raw.filter { it.searchText.contains(q) }
        progressBar.isVisible = loading && raw.isEmpty()
        adapter.submitList(filtered)
        recycler.isVisible = filtered.isNotEmpty()
        emptyContainer.isVisible = !loading && filtered.isEmpty()
        if (emptyContainer.isVisible) {
            if (errorMsg != null && raw.isEmpty()) {
                emptyView.text = errorMsg
                retryBtn.isVisible = true
            } else {
                retryBtn.isVisible = false
                emptyView.text = if (q.isNotEmpty() && raw.isNotEmpty()) {
                    context.getString(R.string.folders_detail_empty_filtered)
                } else {
                    when (activeTab) {
                        FolderItemType.ARTIST -> context.getString(R.string.folders_add_empty_artists)
                        FolderItemType.ARTLIST -> context.getString(R.string.folders_add_empty_artlists)
                        FolderItemType.BOOKMARK_TAG -> context.getString(R.string.folders_add_empty_tags)
                    }
                }
            }
        }
    }

    fun ensureTabLoaded(tab: FolderItemType, forceRetry: Boolean = false) {
        if (!forceRetry && (loadedByType.containsKey(tab) || loadingByType.contains(tab))) {
            applyFilterAndRender()
            return
        }
        if (loadingByType.contains(tab)) return
        failedByType.remove(tab)
        loadingByType.add(tab)
        applyFilterAndRender()
        activeJobs += lifecycleScope.launch {
            val result = when (tab) {
                FolderItemType.ARTIST -> repository.loadFollowedArtistCandidates()
                FolderItemType.ARTLIST -> repository.loadArtlistCandidates()
                FolderItemType.BOOKMARK_TAG -> repository.loadBookmarkTagCandidates()
            }
            if (!sheet.isShowing) return@launch
            loadingByType.remove(tab)
            result.onSuccess { items ->
                items.forEach { selectedSnapshots.putIfAbsent(it.snapshot.itemKey, it.snapshot) }
                loadedByType[tab] = items
                failedByType.remove(tab)
            }.onFailure { err ->
                failedByType[tab] = err.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.folders_err_action_failed)
            }
            if (activeTab == tab) {
                applyFilterAndRender()
            }
        }
    }

    retryBtn.setOnClickListener {
        WitHaptics.selection(it)
        ensureTabLoaded(activeTab, forceRetry = true)
    }

    fun updateTabStyles() {
        val outer = context.dpF(18f)
        val inner = context.dpF(6f)
        tabButtons.forEachIndexed { idx, (type, btn) ->
            val selected = type == activeTab
            val sR = if (idx == 0) outer else inner
            val eR = if (idx == tabButtons.lastIndex) outer else inner
            val bg = GradientDrawable().apply {
                cornerRadii = floatArrayOf(sR, sR, eR, eR, eR, eR, sR, sR)
                setColor(if (selected) palette.primary else palette.cardFill)
                setStroke(context.hairlinePx(), if (selected) palette.primary else palette.cardHairline)
            }
            btn.background = context.ripple(
                bg,
                GradientDrawable().apply {
                    cornerRadii = floatArrayOf(sR, sR, eR, eR, eR, eR, sR, sR)
                    setColor(Color.WHITE)
                },
            )
            btn.setTextColor(if (selected) palette.onPrimary else context.color(WIT_TEXT_2))
        }
    }

    tabDefs.forEachIndexed { idx, (type, resId) ->
        val btn = context.label(context.getString(resId), 13f, 600).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(44)
            isClickable = true
            isFocusable = true
            pressScale(0.97f)
            setOnClickListener {
                if (activeTab == type) return@setOnClickListener
                WitHaptics.selection(it)
                activeTab = type
                updateTabStyles()
                ensureTabLoaded(type)
            }
        }
        tabButtons += type to btn
        tabRow.addView(
            btn,
            LinearLayout.LayoutParams(0, context.dp(44), 1f).apply {
                if (idx > 0) marginStart = context.dp(3)
            },
        )
    }
    updateTabStyles()
    root.addView(tabRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(12) })

    searchInput.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = applyFilterAndRender()
    })
    root.addView(searchInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })

    val listBoxHeight = (context.resources.displayMetrics.heightPixels * 0.45f).toInt().coerceAtLeast(context.dp(240))
    val listFrame = FrameLayout(context).apply {
        addView(recycler, FrameLayout.LayoutParams(-1, -1))
        addView(progressBar, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        addView(emptyContainer, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
    }
    root.addView(listFrame, LinearLayout.LayoutParams(-1, listBoxHeight).apply { topMargin = context.dp(10) })

    updateSaveButton()
    saveBtn.setOnClickListener {
        if (savingChanges) return@setOnClickListener
        val toAdd = checkedKeys.filter { it !in baselineKeys }.mapNotNull { selectedSnapshots[it] }
        val toRemove = baselineKeys.filter { it !in checkedKeys }
        if (toAdd.isEmpty() && toRemove.isEmpty()) return@setOnClickListener
        savingChanges = true
        updateSaveButton()
        lifecycleScope.launch {
            val result = onCommit(toAdd, toRemove)
            result.onSuccess {
                WitHaptics.confirm(saveBtn)
                if (sheet.isShowing) sheet.dismiss()
            }.onFailure { err ->
                savingChanges = false
                if (sheet.isShowing) {
                    updateSaveButton()
                    WitHaptics.reject(saveBtn)
                }
                Toast.makeText(
                    context,
                    err.message ?: context.getString(R.string.folders_err_action_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    root.addView(saveBtn, LinearLayout.LayoutParams(-1, context.dp(50)).apply { topMargin = context.dp(12) })

    sheet.setSheetContent(root)
    sheet.show()
    // 面板打开期间同步最新成员基线（仅在用户尚未操作前刷新，确保秒开与云端一致兼得）
    activeJobs += lifecycleScope.launch {
        repository.observeFolderItems(folderId).collect { items ->
            val freshKeys = items.map { it.itemKey }.toSet()
            if (!userTouchedAddSelection && freshKeys != baselineKeys) {
                baselineKeys.clear()
                baselineKeys.addAll(freshKeys)
                checkedKeys.clear()
                checkedKeys.addAll(freshKeys)
                adapter.notifyCheckStatesChanged()
                updateSaveButton()
            }
        }
    }
    sheet.setOnDismissListener {
        activeJobs.forEach { it.cancel() }
        activeJobs.clear()
    }
    ensureTabLoaded(FolderItemType.ARTIST)
    return sheet
}

/**
 * 关注库快速文件夹筛选 BottomSheet：全部已关注 / 未归类画师 / 指定文件夹 + 管理入口。
 */
fun showFollowingFolderFilterSheet(
    context: Context,
    folders: List<UserFolderSummary>,
    unfiledCount: Int,
    currentFilter: FollowingFolderFilter?,
    onSelect: (FollowingFolderFilter?) -> Unit,
    onManageFolders: () -> Unit,
): WitBottomSheet {
    val sheet = WitBottomSheet(context, cornerRadiusDp = 28)
    val palette = V3Palette.from(context)

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(20), context.dp(4), context.dp(20), context.dp(18))
    }

    val headerRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    headerRow.addView(
        context.label(context.getString(R.string.folders_title), 20f, 800, context.color(WIT_TEXT_1)),
        LinearLayout.LayoutParams(0, -2, 1f),
    )
    headerRow.addView(
        context.label(context.getString(R.string.folders_manage_with_arrow), 13f, 600, palette.textAccent).apply {
            setPadding(context.dp(10), context.dp(10), context.dp(4), context.dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                WitHaptics.selection(it)
                sheet.dismiss()
                onManageFolders()
            }
        },
        LinearLayout.LayoutParams(-2, -2),
    )
    root.addView(headerRow, LinearLayout.LayoutParams(-1, -2))

    val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val totalRows = 2 + folders.size

    fun addRow(
        index: Int,
        title: String,
        subtitle: String,
        selected: Boolean,
        colorHex: String? = null,
        material: FolderMaterial = FolderMaterial.SOLID,
        onClick: () -> Unit,
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(56)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            background = context.rowSurface(index, totalRows)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                WitHaptics.selection(it)
                sheet.dismiss()
                onClick()
            }
        }
        if (colorHex != null) {
            row.addView(
                MiniSkeuomorphicFolderIcon(context).apply { bind(colorHex, material, hasItems = true) },
                LinearLayout.LayoutParams(context.dp(34), context.dp(34)).apply { marginEnd = context.dp(12) },
            )
        }
        val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(
            context.label(title, 15f, if (selected) 700 else 600, if (selected) palette.textAccent else context.color(WIT_TEXT_1)),
            LinearLayout.LayoutParams(-1, -2),
        )
        if (subtitle.isNotBlank()) {
            textCol.addView(
                context.label(subtitle, 12f, 400, context.color(WIT_TEXT_2)),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
            )
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
        if (selected) {
            row.addView(
                buildCheckBadge(context, palette, checked = true),
                LinearLayout.LayoutParams(context.dp(24), context.dp(24)),
            )
        }
        listCol.addView(
            row,
            LinearLayout.LayoutParams(-1, -2).apply {
                if (index > 0) topMargin = context.dp(2)
            },
        )
    }

    addRow(
        index = 0,
        title = context.getString(R.string.folders_following_filter_all),
        subtitle = "",
        selected = currentFilter == null,
        onClick = { onSelect(null) },
    )
    addRow(
        index = 1,
        title = context.getString(R.string.folders_following_filter_unfiled),
        subtitle = context.getString(R.string.folders_item_count_short, unfiledCount),
        selected = currentFilter is FollowingFolderFilter.Unfiled,
        onClick = { onSelect(FollowingFolderFilter.Unfiled) },
    )
    folders.forEachIndexed { idx, summary ->
        addRow(
            index = 2 + idx,
            title = summary.name,
            subtitle = context.getString(R.string.folders_detail_artists, summary.artistCount),
            selected = (currentFilter as? FollowingFolderFilter.InFolder)?.folderId == summary.id,
            colorHex = summary.colorHex,
            material = summary.material,
            onClick = { onSelect(FollowingFolderFilter.InFolder(summary.id)) },
        )
    }

    val scroll = ScrollView(context).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(listCol, ViewGroup.LayoutParams(-1, -2))
    }
    root.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(12) })

    sheet.setSheetContent(root)
    sheet.show()
    return sheet
}

// ─────────────────────────── 共享 V3 组件助手 ───────────────────────────

internal fun formatFolderCompositionShort(context: Context, summary: UserFolderSummary): String {
    if (summary.itemCount == 0) return context.getString(R.string.folders_empty_card_hint)
    val parts = ArrayList<String>(3)
    if (summary.artistCount > 0) {
        parts += "${summary.artistCount} ${context.getString(R.string.folders_item_type_artist)}"
    }
    if (summary.artlistCount > 0) {
        parts += "${summary.artlistCount} ${context.getString(R.string.folders_item_type_artlist)}"
    }
    if (summary.bookmarkTagCount > 0) {
        parts += "${summary.bookmarkTagCount} ${context.getString(R.string.folders_item_type_bookmark_tag)}"
    }
    return parts.joinToString(" · ")
}

private fun createV3TextInput(
    context: Context,
    palette: V3Palette,
    hint: String,
    initialText: String,
    maxLength: Int,
    singleLine: Boolean,
): EditText = EditText(context).apply {
    setText(initialText)
    this.hint = hint
    setTextColor(context.color(WIT_TEXT_1))
    setHintTextColor(context.color(WIT_TEXT_3))
    textSize = 15f
    typeface = context.v3Font(500)
    isSingleLine = singleLine
    if (!singleLine) {
        maxLines = 3
        minLines = 2
        gravity = Gravity.TOP or Gravity.START
    } else {
        gravity = Gravity.CENTER_VERTICAL
    }
    minHeight = context.dp(48)
    filters = arrayOf(InputFilter.LengthFilter(maxLength))
    setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
    background = shape(context.dpF(16f), palette.cardFill, palette.cardHairline, context.hairlinePx())
}

private fun buildSnapshotHeaderCard(
    context: Context,
    palette: V3Palette,
    snapshot: FolderItemSnapshot,
): LinearLayout {
    val card = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = context.card(18)
        setPadding(context.dp(12), context.dp(10), context.dp(14), context.dp(10))
    }
    val thumb = buildCandidateThumbnail(context, palette, snapshot, sizeDp = 42)
    val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val title = if (snapshot.itemType == FolderItemType.BOOKMARK_TAG && !snapshot.title.startsWith("#")) {
        "#${snapshot.title}"
    } else {
        snapshot.title.ifBlank { snapshot.targetId }
    }
    col.addView(
        context.label(title, 15f, 700, context.color(WIT_TEXT_1)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        },
        LinearLayout.LayoutParams(-1, -2),
    )
    val typeLabel = when (snapshot.itemType) {
        FolderItemType.ARTIST -> context.getString(R.string.folders_item_type_artist)
        FolderItemType.ARTLIST -> context.getString(R.string.folders_item_type_artlist)
        FolderItemType.BOOKMARK_TAG -> context.getString(R.string.folders_item_type_bookmark_tag)
    }
    val sub = listOf(typeLabel, snapshot.subtitle).filter { it.isNotBlank() }.joinToString(" · ")
    col.addView(
        context.label(sub, 12f, 400, context.color(WIT_TEXT_2)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        },
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
    )
    card.addView(thumb, LinearLayout.LayoutParams(context.dp(42), context.dp(42)))
    card.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
    return card
}

private fun buildCandidateThumbnail(
    context: Context,
    palette: V3Palette,
    snapshot: FolderItemSnapshot,
    sizeDp: Int,
): FrameLayout {
    val radius = if (snapshot.itemType == FolderItemType.ARTIST) context.dpF(sizeDp / 2f) else context.dpF(12f)
    return FrameLayout(context).apply {
        background = shape(radius, palette.alpha15, palette.alpha30, context.hairlinePx())
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        val url = snapshot.avatarUrl.ifBlank { snapshot.previewImageUrl }
        if (url.isNotBlank()) {
            val iv = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            addView(iv, FrameLayout.LayoutParams(-1, -1))
            Glide.with(iv).load(GlideUtil.getUrl(url)).centerCrop().into(iv)
        } else {
            val glyph = when (snapshot.itemType) {
                FolderItemType.BOOKMARK_TAG -> "#"
                FolderItemType.ARTLIST -> "✦"
                FolderItemType.ARTIST -> snapshot.title.take(1).ifBlank { "@" }
            }
            addView(
                context.label(glyph, 16f, 800, palette.textAccent).apply { gravity = Gravity.CENTER },
                FrameLayout.LayoutParams(-1, -1),
            )
        }
    }
}

private fun buildCheckBadge(context: Context, palette: V3Palette, checked: Boolean): TextView =
    TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 13f
        typeface = context.v3Font(800)
        updateCheckBadge(context, palette, this, checked)
    }

private fun updateCheckBadge(context: Context, palette: V3Palette, view: TextView, checked: Boolean) {
    view.text = if (checked) "✓" else ""
    view.setTextColor(palette.onPrimary)
    view.background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        if (checked) {
            setColor(palette.primary)
        } else {
            setColor(Color.TRANSPARENT)
            setStroke(context.dpF(1.5f).roundToInt().coerceAtLeast(context.dp(1)), palette.alpha30)
        }
    }
}

/** 批量添加内容多选 ListAdapter（DiffUtil 局部更新，搜索不闪图、顺滑支持数千画师）。 */
private class PickerCandidateAdapter(
    private val palette: V3Palette,
    private val isChecked: (String) -> Boolean,
    private val onToggle: (FolderPickerCandidate) -> Boolean,
) : ListAdapter<FolderPickerCandidate, PickerCandidateAdapter.Holder>(DIFF) {

    fun notifyCheckStatesChanged() {
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_CHECK_STATE)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(60)
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                bottomMargin = ctx.dp(6)
            }
            background = ctx.ripple(
                shape(ctx.dpF(16f), palette.cardFill, palette.cardHairline, ctx.hairlinePx()),
                shape(ctx.dpF(16f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
        }
        val thumbFrame = FrameLayout(ctx).apply {
            background = shape(ctx.dpF(12f), palette.alpha15, palette.alpha30, ctx.hairlinePx())
            clipToOutline = true
        }
        val imageView = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val glyphView = ctx.label("", 15f, 800, palette.textAccent).apply { gravity = Gravity.CENTER }
        thumbFrame.addView(imageView, FrameLayout.LayoutParams(-1, -1))
        thumbFrame.addView(glyphView, FrameLayout.LayoutParams(-1, -1))

        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val titleView = ctx.label("", 14f, 700, ctx.color(WIT_TEXT_1)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subView = ctx.label("", 12f, 400, ctx.color(WIT_TEXT_2)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        col.addView(subView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) })

        val badgeView = ctx.label("", 11f, 600, palette.textTag).apply {
            setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
            background = shape(ctx.dpF(99f), palette.alpha15)
            isVisible = false
        }
        val checkView = buildCheckBadge(ctx, palette, checked = false)

        row.addView(thumbFrame, LinearLayout.LayoutParams(ctx.dp(42), ctx.dp(42)))
        row.addView(
            col,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = ctx.dp(12)
                marginEnd = ctx.dp(8)
            },
        )
        row.addView(badgeView, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(8) })
        row.addView(checkView, LinearLayout.LayoutParams(ctx.dp(24), ctx.dp(24)))

        return Holder(row, thumbFrame, imageView, glyphView, titleView, subView, badgeView, checkView)
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_CHECK_STATE }) {
            val candidate = getItem(position)
            updateCheckBadge(holder.itemView.context, palette, holder.checkView, isChecked(candidate.snapshot.itemKey))
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val candidate = getItem(position)
        val snap = candidate.snapshot
        val ctx = holder.itemView.context

        val isArtist = snap.itemType == FolderItemType.ARTIST
        if (holder.boundIsArtist != isArtist) {
            holder.boundIsArtist = isArtist
            val radius = if (isArtist) ctx.dpF(21f) else ctx.dpF(12f)
            holder.thumbFrame.background = shape(radius, palette.alpha15, palette.alpha30, ctx.hairlinePx())
            holder.thumbFrame.outlineProvider = if (isArtist) CIRCLE_OUTLINE else ROUNDED_12_OUTLINE
            holder.thumbFrame.invalidateOutline()
        }
        val url = snap.avatarUrl.ifBlank { snap.previewImageUrl }
        if (url.isNotBlank()) {
            holder.imageView.isVisible = true
            holder.glyphView.isVisible = false
            runCatching {
                Glide.with(holder.imageView).load(GlideUtil.getUrl(url)).centerCrop().into(holder.imageView)
            }
        } else {
            runCatching { Glide.with(holder.imageView).clear(holder.imageView) }
            holder.imageView.isVisible = false
            holder.glyphView.isVisible = true
            holder.glyphView.text = when (snap.itemType) {
                FolderItemType.BOOKMARK_TAG -> "#"
                FolderItemType.ARTLIST -> "✦"
                FolderItemType.ARTIST -> snap.title.take(1).ifBlank { "@" }
            }
        }

        holder.titleView.text = if (snap.itemType == FolderItemType.BOOKMARK_TAG && !snap.title.startsWith("#")) {
            "#${snap.title}"
        } else {
            snap.title.ifBlank { snap.targetId }
        }
        holder.subView.text = candidate.secondaryLabel
        holder.subView.isVisible = candidate.secondaryLabel.isNotBlank()
        holder.badgeView.text = candidate.badgeText
        holder.badgeView.isVisible = candidate.badgeText.isNotBlank()

        updateCheckBadge(ctx, palette, holder.checkView, isChecked(snap.itemKey))
        holder.itemView.setOnClickListener {
            val nowChecked = onToggle(candidate)
            WitHaptics.toggle(it, nowChecked)
            updateCheckBadge(ctx, palette, holder.checkView, nowChecked)
        }
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        runCatching { Glide.with(holder.imageView).clear(holder.imageView) }
    }

    class Holder(
        root: View,
        val thumbFrame: FrameLayout,
        val imageView: ImageView,
        val glyphView: TextView,
        val titleView: TextView,
        val subView: TextView,
        val badgeView: TextView,
        val checkView: TextView,
    ) : RecyclerView.ViewHolder(root) {
        var boundIsArtist: Boolean? = null
    }

    companion object {
        private val PAYLOAD_CHECK_STATE = Any()
        private val PAYLOAD_REUSE_HOLDER = Any()
        private val DIFF = object : DiffUtil.ItemCallback<FolderPickerCandidate>() {
            override fun areItemsTheSame(a: FolderPickerCandidate, b: FolderPickerCandidate): Boolean =
                a.snapshot.itemKey == b.snapshot.itemKey

            override fun areContentsTheSame(a: FolderPickerCandidate, b: FolderPickerCandidate): Boolean =
                a == b

            override fun getChangePayload(a: FolderPickerCandidate, b: FolderPickerCandidate): Any = PAYLOAD_REUSE_HOLDER
        }
        private val CIRCLE_OUTLINE = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        private val ROUNDED_12_OUTLINE = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.context.dpF(12f))
            }
        }
    }
}
