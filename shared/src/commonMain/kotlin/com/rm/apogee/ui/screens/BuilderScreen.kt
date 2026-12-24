package com.rm.apogee.ui.screens

import com.rm.apogee.ui.components.typing
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntSize
import com.rm.apogee.settings.GameSettings
import com.rm.apogee.ui.components.builder.CarryPicture
import com.rm.apogee.ui.components.builder.HeldChip
import com.rm.apogee.ui.components.builder.PaletteCarry
import com.rm.apogee.ui.components.builder.PartActionBar
import com.rm.apogee.ui.components.builder.PartPalette
import com.rm.apogee.ui.components.builder.PartTab
import com.rm.apogee.ui.components.builder.SlidePanel
import com.rm.apogee.ui.components.builder.StatsChip
import androidx.compose.foundation.lazy.rememberLazyListState
import com.rm.apogee.ui.components.verticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rm.apogee.core.craft.CraftOrientation
import com.rm.apogee.core.craft.CraftStats
import com.rm.apogee.core.craft.SymmetryMode
import com.rm.apogee.core.part.PartCategory
import com.rm.apogee.core.part.PartCatalog
import com.rm.apogee.core.world.World
import com.rm.apogee.game.BuilderSession
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.TelemetryTextStyle
import com.rm.apogee.ui.theme.alpha
import kotlin.math.roundToInt
import com.rm.apogee.platform.format

/**
 * The vehicle assembly building. Transparent like the flight HUD: the GL surface draws the craft,
 * and each panel has its own scrim. The drawer slides away by itself while a part is in hand.
 */
@Composable
fun BuilderScreen(
    session: BuilderSession,
    catalog: PartCatalog,
    settings: GameSettings,
    pictures: Map<String, ImageBitmap>,
    onExit: () -> Unit,
    onLaunch: () -> Unit,
    /** Send the craft to someone, and open one someone sent. */
    onShare: () -> Unit = {},
    onOpenShared: () -> Unit = {},
    /** The tutorial step on screen, in the Building tutorial. */
    tutorialLine: com.rm.apogee.game.tutorial.TutorialLine? = null,
) {
    // Reading `revision` subscribes this to the builder model, which isn't observable itself.
    @Suppress("UNUSED_EXPRESSION") session.revision

    var showLoadDialog by remember { mutableStateOf(false) }
    var showSiteDialog by remember { mutableStateOf(false) }
    var showNameDialog by remember { mutableStateOf(false) }
    var savingAssembly by remember { mutableStateOf<String?>(null) }
    var confirmNew by remember { mutableStateOf(false) }

    val dialogOpen = showLoadDialog || showSiteDialog || showNameDialog || savingAssembly != null || confirmNew
    DisposableEffect(session, dialogOpen) {
        session.keysBlocked = dialogOpen
        onDispose { session.keysBlocked = false }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val portrait = maxWidth < maxHeight
        val density = LocalDensity.current
        val screen = with(density) { IntSize(maxWidth.roundToPx(), maxHeight.roundToPx()) }
        val carrying = session.carryPoint != null
        val cutout = WindowInsets.displayCutout
        val room = maxWidth - with(density) { (cutout.getLeft(this, LocalLayoutDirection.current) + cutout.getRight(this, LocalLayoutDirection.current)).toDp() }
        // Too narrow for the toolbar between the drawer and the stats: it gets the top to itself,
        // one side panel is open at a time, and everything else keeps to the space beside it.
        val tight = !portrait && room < TIGHT_WIDTH
        val leftOpen = if (session.stagingMode) settings.builderStagesOpen else settings.builderPartsOpen
        val statsOpen = when {
            portrait -> settings.builderStatsOpenPortrait
            tight -> settings.builderStatsOpenTight && !leftOpen
            else -> settings.builderStatsOpenLandscape
        }
        val setLeft: (Boolean) -> Unit = {
            if (session.stagingMode) settings.builderStagesOpen = it else settings.builderPartsOpen = it
            if (it && tight) settings.builderStatsOpenTight = false
        }
        val setStats: (Boolean) -> Unit = {
            when {
                portrait -> settings.builderStatsOpenPortrait = it
                tight -> { settings.builderStatsOpenTight = it; if (it) setLeft(false) }
                else -> settings.builderStatsOpenLandscape = it
            }
        }
        /** What the open panels leave clear, across. */
        val clearLeft = when {
            !leftOpen -> HANDLE_WIDTH + 8.dp
            session.stagingMode -> STAGES_WIDTH + 16.dp
            else -> PALETTE_WIDTH + 16.dp
        }
        val clearRight = if (statsOpen) STATS_WIDTH + 16.dp else 8.dp
        val clearWidth = room - clearLeft - clearRight
        // How far the line of stats and the launch controls reach in, in pixels. Not messages or
        // what's in hand, which come and go and would move the craft.
        var topReach by remember { mutableStateOf(0f) }
        var bottomReach by remember { mutableStateOf(0f) }
        LaunchedEffect(tight, topReach, bottomReach) {
            session.topInset = if (tight) topReach else 0f
            session.bottomInset = if (tight) bottomReach else 0f
        }

        // --- the drawer or the stages, left -------------------------------------
        //
        // Both share one place. Pinned by its top so it doesn't jump between tabs. In portrait
        // it sits below the toolbar and stats line, clear of the launch button.
        val top = if (portrait) 112.dp else if (tight) TIGHT_TOP else 8.dp
        val bottom = if (portrait) 150.dp else 8.dp
        val paletteHeight = (maxHeight - top - bottom).coerceIn(200.dp, 560.dp)
        val leftModifier = Modifier
            .align(Alignment.TopStart)
            .windowInsetsPadding(WindowInsets.displayCutout)
            .padding(start = 8.dp, top = top)
        if (session.stagingMode) {
            SlidePanel(
                shown = leftOpen,
                onOpen = { setLeft(true) },
                handleLabel = "Show the stages",
                modifier = leftModifier,
                onCovers = { session.leftInset = it },
            ) {
                StagePanel(
                    session,
                    entries = session.stageEntries,
                    manual = session.manualStaging,
                    selected = session.selectedStage,
                    width = if (portrait) 190.dp else STAGES_WIDTH,
                    onClose = { setLeft(false) },
                    modifier = (if (tight) Modifier.heightIn(max = paletteHeight) else Modifier).testTag("build-left"),
                )
            }
        } else {
            val horizontal = session.orientation == CraftOrientation.HORIZONTAL
            val tabName = if (horizontal) settings.builderTabHorizontal else settings.builderTabVertical
            val tab = PartTab.entries.firstOrNull { it.name == tabName } ?: PartTab.ALL
            SlidePanel(
                shown = leftOpen,
                onOpen = { setLeft(true) },
                handleLabel = "Show the parts",
                modifier = leftModifier,
                onCovers = { session.leftInset = it },
            ) {
                PartPalette(
                    catalog = catalog,
                    pictures = pictures,
                    tab = tab,
                    onTab = {
                        if (horizontal) settings.builderTabHorizontal = it.name else settings.builderTabVertical = it.name
                    },
                    columns = 2,
                    tileSize = if (portrait) 66.dp else 70.dp,
                    heldPartId = session.heldPartId,
                    onPick = {
                        session.selectPart(if (session.heldPartId == it) null else it)
                    },
                    carry = PaletteCarry(
                        start = { session.beginCarry(it) },
                        move = { session.carryTo(it.x, it.y) },
                        end = session::endCarry,
                    ),
                    onClose = { setLeft(false) },
                    modifier = Modifier.height(paletteHeight).testTag("build-left"),
                    locked = session.lockedParts(),
                    saved = session.savedAssemblies.map { (piece, file) ->
                        com.rm.apogee.ui.components.builder.SavedPiece(piece.name, piece.rootPartId, piece.parts.map { it.partId }, file)
                    },
                    onPickSaved = { session.holdAssembly(it) },
                    onDeleteSaved = session::deleteAssembly,
                )
            }
        }

        // --- stats, right ------------------------------------------------------
        //
        // One line until you ask for more.
        val heldChip: @Composable (Modifier) -> Unit = { modifier ->
            val held = session.held
            if (held != null && !carrying) {
                val title = held.partId?.let { catalog[it]?.title } ?: held.name
                    ?: "Copy of ${catalog[held.assembly.rootPartId]?.title ?: "part"}" + if (held.assembly.size > 1) " +${held.assembly.size - 1}" else ""
                HeldChip(title = title, picture = pictures[held.assembly.rootPartId], onDrop = { session.dropHeld() }, modifier = modifier)
            }
        }
        // Beside the toolbar where it fits, else under it.
        val chipBeside = room >= TOOLBAR_WIDTH + 24.dp + CHIP_WIDTH * density.fontScale
        val statsModifier = Modifier
            .align(Alignment.TopEnd)
            .windowInsetsPadding(WindowInsets.displayCutout)
            .padding(start = 8.dp, end = 8.dp, bottom = 8.dp)
            .padding(top = if (portrait) 68.dp else if (tight) TIGHT_TOP else 64.dp)
        if (statsOpen) {
            StatsPanel(
                stats = session.stats,
                craftName = session.builder.name,
                width = if (portrait) 200.dp else STATS_WIDTH,
                maxHeight = if (tight) maxHeight - TIGHT_TOP - 8.dp else Dp.Unspecified,
                onClose = { setStats(false) },
                // The craft is drawn in the space between this and the drawer.
                modifier = statsModifier.testTag("build-stats").onGloballyPositioned { session.rightInset = screen.width - it.positionInWindow().x },
            )
        } else {
            LaunchedEffect(Unit) { session.rightInset = 0f }
            if (!tight) StatsChip(session.stats, onOpen = { setStats(true) }, modifier = statsModifier.testTag("build-stats"))
        }

        if (tight) {
            // The line of stats and what's in hand, over the craft.
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(cutout)
                    .padding(start = clearLeft, end = clearRight, top = TIGHT_TOP)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.onGloballyPositioned { topReach = it.positionInWindow().y + it.size.height }) {
                    if (!statsOpen && !chipBeside) StatsChip(session.stats, onOpen = { setStats(true) }, modifier = Modifier.testTag("build-stats"))
                }
                heldChip(Modifier.align(Alignment.CenterHorizontally).testTag("build-held"))
            }
            if (!statsOpen && chipBeside) {
                Box(
                    Modifier.align(Alignment.TopEnd).windowInsetsPadding(cutout).padding(top = 8.dp, end = 8.dp).height(Dimens.HudIconSize),
                    contentAlignment = Alignment.Center,
                ) { StatsChip(session.stats, onOpen = { setStats(true) }, modifier = Modifier.testTag("build-stats")) }
            }
        }

        // --- toolbar, top -------------------------------------------------------
        Row(
            modifier = Modifier
                .align(if (tight) Alignment.TopStart else Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(8.dp)
                .testTag("build-tools"),
            horizontalArrangement = Arrangement.spacedBy(
                if (tight) ((room - 16.dp - Dimens.HudIconSize * TOOLS) / (TOOLS - 1)).coerceIn(2.dp, Dimens.HudGroupGap) else Dimens.HudGroupGap,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolButton(Icons.Filled.Close, "Leave the assembly building", onExit)
            ToolButton(Icons.Filled.Undo, "Undo", session::undo)
            ToolButton(Icons.Filled.Redo, "Redo", session::redo)
            OrientationButton(session.orientation, session::toggleOrientation)
            SymmetryButton(session.symmetry, session::toggleSymmetry)
            StagesButton(session.stagingMode, session::toggleStagingMode)
            FileMenu(
                onSave = { if (session.builder.name == "Untitled") showNameDialog = true else session.save() },
                onSaveAs = { showNameDialog = true },
                onLoad = { showLoadDialog = true },
                onNew = { confirmNew = true },
                onShare = onShare,
                onOpenShared = onOpenShared,
            )
        }

        // --- in hand, below the toolbar ------------------------------------------
        if (!tight) heldChip(
            Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(top = if (portrait) 64.dp + 40.dp else 64.dp),
        )

        // --- the tapped part's actions ---------------------------------------------
        val selection = session.selection
        val anchor = session.selectionAnchor
        if (selection != null && anchor != null && !session.stagingMode && !carrying) {
            PartActionBar(
                selection = selection,
                anchor = anchor,
                screen = screen,
                onDelete = session::deleteSelected,
                onCopy = session::duplicateSelected,
                onTurn = session::turnSelected,
                onStage = session::stageSelected,
                onClose = session::clearSelection,
                onGroup = session::cycleGroupSelected,
                onSaveAssembly = { savingAssembly = selection.title },
                within = if (!tight) null else with(density) {
                    val left = cutout.getLeft(this, LocalLayoutDirection.current) + clearLeft.toPx()
                    val under = topReach + 6.dp.toPx()
                    Rect(left, under, left + clearWidth.toPx(), (screen.height - bottomReach - 6.dp.toPx()).coerceAtLeast(under))
                },
            )
        }

        // --- what a finger carries, while it has nowhere to go ------------------------
        val point = session.carryPoint
        if (point != null && !session.carrySnapped) {
            CarryPicture(
                picture = session.carryPartId?.let { pictures[it] },
                at = point,
                lift = screen.height * session.liftFraction,
            )
        }

        // --- launch, bottom ------------------------------------------------------
        Column(
            modifier = if (tight) {
                Modifier
                    .align(Alignment.BottomStart)
                    .windowInsetsPadding(cutout)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(start = clearLeft, end = clearRight, bottom = 8.dp)
                    .fillMaxWidth()
            } else {
                Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(bottom = 16.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            tutorialLine?.let {
                com.rm.apogee.ui.components.TutorialStepLine(it)
                Spacer(Modifier.height(8.dp))
            }
            session.statusMessage?.let { message ->
                Surface(
                    shape = RoundedCornerShape(Dimens.CornerSmall),
                    color = Color.Black.alpha(ApogeeAlpha.SCRIM),
                ) {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.alpha(ApogeeAlpha.BODY),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }

            if (tight) Spacer(Modifier.onGloballyPositioned { bottomReach = screen.height - it.positionInWindow().y })

            // Where it launches from. Small, since nearly every launch wants the default.
            val chosen = session.allSites().firstOrNull { it.id == session.launchSiteId }
            val launchFrom: @Composable (Modifier) -> Unit = { modifier ->
                Surface(
                    modifier = modifier.testTag("build-from"),
                    shape = RoundedCornerShape(Dimens.CornerSmall),
                    color = Color.Black.alpha(ApogeeAlpha.SCRIM),
                ) {
                    Text(
                        "FROM  " + (chosen?.displayName ?: "Automatic \u00b7 ${session.automaticSite().displayName}") + "\u00a0\u00a0\u25BE",
                        style = TelemetryTextStyle,
                        color = Color.White.alpha(ApogeeAlpha.BODY),
                        modifier = Modifier
                            .clickable { showSiteDialog = true }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            // On one line with LAUNCH where there's the width, to leave the craft the height.
            val inLine = tight && clearWidth >= IN_LINE_WIDTH
            if (!inLine) {
                launchFrom(Modifier)
                Spacer(Modifier.height(8.dp))
            }

            // In a career: what the facility takes, and why it won't launch if it won't.
            session.careerLimits()?.let { (text, over) ->
                Surface(shape = RoundedCornerShape(Dimens.CornerSmall), color = Color.Black.alpha(ApogeeAlpha.SCRIM)) {
                    Text(
                        text,
                        style = TelemetryTextStyle,
                        color = if (over) ApogeeColors.Danger else Color.White.alpha(ApogeeAlpha.SECONDARY),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    )
                }
                Spacer(Modifier.height(6.dp))
            }
            val refusal = session.launchRefusal()
            if (refusal != null) {
                Surface(shape = RoundedCornerShape(Dimens.CornerSmall), color = ApogeeColors.Danger.alpha(0.22f)) {
                    Text(
                        refusal,
                        style = MaterialTheme.typography.bodySmall,
                        color = ApogeeColors.Danger,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp).widthIn(max = 320.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }

            val launchable = session.designForLaunch() != null && refusal == null
            val launch: @Composable (Modifier) -> Unit = { modifier ->
                Surface(
                    shape = RoundedCornerShape(Dimens.CornerActionBar),
                    color = if (launchable) {
                        ApogeeColors.Accent.alpha(0.9f)
                    } else {
                        Color.White.alpha(ApogeeAlpha.FILL_FAINT)
                    },
                    contentColor = if (launchable) Color(0xFF1A1030) else Color.White.alpha(ApogeeAlpha.BORDER),
                    modifier = (if (tight) modifier else Modifier.widthIn(min = Dimens.HudActionBarWidth)).testTag("build-launch"),
                ) {
                    Row(
                        Modifier
                            .clickable(enabled = launchable, onClick = onLaunch)
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.RocketLaunch, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "LAUNCH",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            if (inLine) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    launchFrom(Modifier.weight(1f, fill = false))
                    launch(Modifier)
                }
            } else launch(Modifier.fillMaxWidth())
        }

        // Over everything, the cut-out corners too.
        if (showLoadDialog) {
            LoadDialog(
                session = session,
                pictures = pictures,
                onDismiss = { showLoadDialog = false },
            )
        }
    }

    if (showNameDialog) {
        NameDialog(
            initial = session.builder.name,
            onDismiss = { showNameDialog = false },
            onConfirm = { name ->
                session.rename(name)
                session.save()
                showNameDialog = false
            },
        )
    }

    savingAssembly?.let { title ->
        NameDialog(
            initial = title,
            title = "Save assembly",
            onDismiss = { savingAssembly = null },
            onConfirm = { name -> session.saveSelectedAssembly(name); savingAssembly = null },
        )
    }

    if (confirmNew) {
        AlertDialog(
            onDismissRequest = { confirmNew = false },
            title = { Text("Start a new craft?") },
            text = { Text("Undo brings it back.") },
            confirmButton = { TextButton(onClick = { session.clear(); confirmNew = false }) { Text("New") } },
            dismissButton = { TextButton(onClick = { confirmNew = false }) { Text("Keep building") } },
        )
    }

    if (showSiteDialog) {
        SiteDialog(
            selected = session.launchSiteId,
            automatic = session.automaticSite().displayName,
            bases = session.baseSites,
            career = session.career != null,
            onPick = { session.launchSiteId = it; showSiteDialog = false },
            onDismiss = { showSiteDialog = false },
        )
    }

}

/** The toolbar's buttons, and how wide it is. */
private const val TOOLS = 7
private val TOOLBAR_WIDTH = Dimens.HudIconSize * TOOLS + Dimens.HudGroupGap * (TOOLS - 1)

private val PALETTE_WIDTH = 200.dp
private val STAGES_WIDTH = 230.dp
private val STATS_WIDTH = 230.dp
/** The handle left at the edge by a panel that's away. */
private val HANDLE_WIDTH = 28.dp
/** The line of stats, in ordinary text. */
private val CHIP_WIDTH = 300.dp

/** Under this, the toolbar would reach over the drawer. */
private val TIGHT_WIDTH = TOOLBAR_WIDTH + (PALETTE_WIDTH + 16.dp) * 2
/** Under the toolbar there. */
private val TIGHT_TOP = 60.dp
/** The least that takes where it launches from and LAUNCH side by side. */
private val IN_LINE_WIDTH = 400.dp

/** Save, save as, load and new: the file things, out of the way. */
@Composable
private fun FileMenu(
    onSave: () -> Unit, onSaveAs: () -> Unit, onLoad: () -> Unit, onNew: () -> Unit,
    onShare: () -> Unit, onOpenShared: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val files = com.rm.apogee.ui.LocalSavesToFiles.current
    Box {
        ToolButton(Icons.Filled.MoreVert, "Save, load or start again", { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Save") }, leadingIcon = { Icon(Icons.Filled.Save, null) }, onClick = { open = false; onSave() })
            DropdownMenuItem(text = { Text("Save as…") }, leadingIcon = { Icon(Icons.Filled.Save, null) }, onClick = { open = false; onSaveAs() })
            DropdownMenuItem(text = { Text("Load") }, leadingIcon = { Icon(Icons.Filled.FolderOpen, null) }, onClick = { open = false; onLoad() })
            DropdownMenuItem(text = { Text("New") }, leadingIcon = { Icon(Icons.Filled.Add, null) }, onClick = { open = false; onNew() })
            DropdownMenuItem(
                text = { Text(if (files) "Save to a file…" else "Share…") },
                leadingIcon = { Icon(if (files) Icons.Filled.Download else Icons.Filled.Share, null) },
                onClick = { open = false; onShare() },
            )
            DropdownMenuItem(text = { Text(if (files) "Open a craft file…" else "Open a shared craft…") }, leadingIcon = { Icon(Icons.Filled.FileOpen, null) }, onClick = { open = false; onOpenShared() })
        }
    }
}

@Composable
private fun ToolButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
    tint: Color? = null,
) {
    FilledTonalIconButton(
        onClick = onClick,
        modifier = Modifier.size(Dimens.HudIconSize),
        colors = if (tint != null) {
            IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = tint.alpha(0.25f),
                contentColor = tint,
            )
        } else {
            IconButtonDefaults.filledTonalIconButtonColors()
        },
    ) {
        Icon(icon, contentDescription = description)
    }
}

/** Vertical or horizontal, drawn as a bar standing up or lying down. */
@Composable
private fun OrientationButton(orientation: CraftOrientation, onToggle: () -> Unit) {
    // Takes the value, not the session. The session isn't observable state, so reading it here
    // would get skipped on recomposition and the bar wouldn't turn.
    val horizontal = orientation == CraftOrientation.HORIZONTAL
    Surface(
        shape = RoundedCornerShape(Dimens.HudIconSize / 2),
        color = if (horizontal) ApogeeColors.Accent.alpha(0.3f) else Color.White.alpha(ApogeeAlpha.CONTROL_FILL),
        modifier = Modifier.size(Dimens.HudIconSize),
    ) {
        Box(
            Modifier
                .clickable(onClick = onToggle)
                .semantics { contentDescription = "Build ${orientation.other().label.lowercase()}" },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(
                        width = if (horizontal) Dimens.HudIconSize * 0.55f else Dimens.HudIconSize * 0.18f,
                        height = if (horizontal) Dimens.HudIconSize * 0.18f else Dimens.HudIconSize * 0.55f,
                    )
                    .background(
                        if (horizontal) ApogeeColors.Accent else Color.White.alpha(ApogeeAlpha.SECONDARY),
                        RoundedCornerShape(2.dp),
                    ),
            )
        }
    }
}

/** Switches the left panel between the parts and the staging sequence. */
@Composable
private fun StagesButton(active: Boolean, onToggle: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(Dimens.HudIconSize / 2),
        color = if (active) ApogeeColors.Accent.alpha(0.3f) else Color.White.alpha(ApogeeAlpha.CONTROL_FILL),
        modifier = Modifier.size(Dimens.HudIconSize),
    ) {
        Box(
            Modifier
                .clickable(onClick = onToggle)
                .semantics { contentDescription = if (active) "Back to parts" else "Edit stages" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Layers,
                contentDescription = null,
                tint = if (active) ApogeeColors.Accent else Color.White.alpha(ApogeeAlpha.SECONDARY),
            )
        }
    }
}

/**
 * The stages as cards, last to fire at the top and stage 0 at the bottom, as in flight. Tap a card
 * to choose it and light up its parts, then tap parts to move them into it. The chosen card can
 * fire earlier, later, or be removed.
 */
@Composable
private fun StagePanel(
    session: BuilderSession,
    // Values, not the session, which isn't observable, so this recomposes when stages change.
    entries: List<BuilderSession.StageEntry>,
    manual: Boolean,
    selected: Int?,
    width: Dp,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(Dimens.CornerPanel),
        color = Color.Black.alpha(ApogeeAlpha.SCRIM),
        modifier = modifier.width(width).heightIn(max = 460.dp),
    ) {
        Column(Modifier.padding(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.ChevronLeft,
                    contentDescription = "Put the stages away",
                    tint = Color.White.alpha(ApogeeAlpha.SECONDARY),
                    modifier = Modifier.clip(RoundedCornerShape(Dimens.CornerTight)).clickable(onClick = onClose).padding(2.dp),
                )
                Text("STAGES", style = TelemetryTextStyle, color = Color.White.alpha(ApogeeAlpha.BODY))
                Spacer(Modifier.weight(1f))
                // Automatic until the player changes something. Tap it when manual to go back.
                Text(
                    if (manual) "MANUAL · AUTO?" else "AUTO",
                    style = TelemetryTextStyle,
                    color = if (manual) ApogeeColors.Caution else ApogeeColors.Prograde,
                    modifier = Modifier
                        .clip(RoundedCornerShape(Dimens.CornerTight))
                        .clickable(enabled = manual, onClick = session::useAutomaticStaging)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            val list = rememberLazyListState()
            LazyColumn(
                Modifier.weight(1f, fill = false).verticalScrollbar(list),
                state = list,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(entries.asReversed(), key = { it.index }) { entry ->
                    StageEntryCard(
                        entry,
                        selected = entry.index == selected,
                        last = entry.index == entries.size - 1,
                        onSelect = { session.selectStage(if (entry.index == selected) null else entry.index) },
                        onLater = { session.shiftStage(entry.index, 1) },
                        onEarlier = { session.shiftStage(entry.index, -1) },
                        onRemove = { session.removeStage(entry.index) },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "+ STAGE",
                style = TelemetryTextStyle,
                color = ApogeeColors.Accent,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .clip(RoundedCornerShape(Dimens.CornerTight))
                    .clickable(onClick = session::addStage)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun StageEntryCard(
    entry: BuilderSession.StageEntry,
    selected: Boolean,
    last: Boolean,
    onSelect: () -> Unit,
    onLater: () -> Unit,
    onEarlier: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.CornerTight))
            .background(if (selected) ApogeeColors.Accent.alpha(0.22f) else Color.White.alpha(ApogeeAlpha.FILL_FAINT))
            .clickable(onClick = onSelect)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "S${entry.index}",
                style = TelemetryTextStyle,
                color = if (selected) ApogeeColors.Accent else Color.White.alpha(ApogeeAlpha.SECONDARY),
            )
            if (entry.index == 0) {
                Spacer(Modifier.width(6.dp))
                Text("fires first", style = MaterialTheme.typography.labelSmall, color = Color.White.alpha(ApogeeAlpha.SUBTITLE))
            }
            Spacer(Modifier.weight(1f))
            if (selected) {
                StageAction("▲", "Fire later", enabled = !last, onClick = onLater)
                StageAction("▼", "Fire earlier", enabled = entry.index > 0, onClick = onEarlier)
                StageAction("✕", "Remove stage", enabled = true, onClick = onRemove, colour = ApogeeColors.Danger)
            }
        }
        if (entry.parts.isEmpty()) {
            Text(
                "Empty",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.alpha(ApogeeAlpha.SUBTITLE),
            )
        } else {
            for (name in entry.parts) {
                Text(name, style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY))
            }
        }
    }
}

@Composable
private fun StageAction(symbol: String, description: String, enabled: Boolean, onClick: () -> Unit, colour: Color = ApogeeColors.Accent) {
    Text(
        symbol,
        style = MaterialTheme.typography.labelLarge,
        color = if (enabled) colour else Color.White.alpha(ApogeeAlpha.BORDER),
        modifier = Modifier
            .clip(RoundedCornerShape(Dimens.CornerTight))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

@Composable
private fun SymmetryButton(symmetry: SymmetryMode, onToggle: () -> Unit) {
    // The value, not the session, as in the orientation button.
    val active = symmetry.count > 1
    Surface(
        shape = RoundedCornerShape(Dimens.HudIconSize / 2),
        color = if (active) ApogeeColors.Accent.alpha(0.3f) else Color.White.alpha(ApogeeAlpha.CONTROL_FILL),
        modifier = Modifier.size(Dimens.HudIconSize),
    ) {
        Box(
            Modifier.clickable(onClick = onToggle),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                symmetry.label,
                style = MaterialTheme.typography.labelLarge,
                color = if (active) ApogeeColors.Accent else Color.White.alpha(ApogeeAlpha.SECONDARY),
            )
        }
    }
}

@Composable
private fun StatsPanel(
    stats: CraftStats,
    craftName: String,
    width: Dp,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** Scrolls past this. Unspecified for no limit. */
    maxHeight: Dp = Dp.Unspecified,
) {
    val scroll = androidx.compose.foundation.rememberScrollState()
    Surface(
        shape = RoundedCornerShape(Dimens.CornerPanel),
        color = Color.Black.alpha(ApogeeAlpha.SCRIM),
        modifier = modifier.width(width).then(
            if (maxHeight == Dp.Unspecified) Modifier else Modifier.heightIn(max = maxHeight).verticalScrollbar(scroll).verticalScroll(scroll),
        ),
    ) {
        Column(Modifier.clickable(onClick = onClose).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    craftName,
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
                Icon(Icons.Filled.ExpandLess, contentDescription = "Just the line", tint = Color.White.alpha(ApogeeAlpha.SECONDARY))
            }
            Spacer(Modifier.height(6.dp))
            StatRow("PARTS", "${stats.partCount}")
            StatRow("MASS", "${(stats.totalMass / 1000).format(2)} t")
            StatRow(
                "Δv",
                "${stats.totalDeltaV.roundToInt()} m/s",
                if (stats.totalDeltaV > 3_400) ApogeeColors.Prograde else ApogeeColors.Data,
            )
            StatRow(
                "TWR",
                stats.liftoffTwr.format(2),
                if (stats.liftoffTwr >= 1.0) ApogeeColors.Prograde else ApogeeColors.Danger,
            )
            // Rotor lift against its weight on Terra. Over one, it hovers.
            if (stats.rotorLift > 0.0) {
                StatRow("HOVER", "${stats.hoverRatio.format(2)} of weight", if (stats.hoverRatio >= 1.0) ApogeeColors.Prograde else ApogeeColors.Caution)
            }
            // Gas lift at sea level on Terra, and how high it floats with nothing running.
            if (stats.gasVolume > 0.0) {
                StatRow("FLOATS", "${stats.floatRatio.format(2)} of weight", if (stats.floatRatio >= 1.0) ApogeeColors.Prograde else ApogeeColors.Caution)
                if (stats.ceiling > 0.0) StatRow("CEILING", if (stats.ceiling >= 1_000.0) "${(stats.ceiling / 1000.0).format(1)} km" else "${stats.ceiling.roundToInt()} m")
            }
            // Charge held, and the rate in full sun against idle draw.
            if (stats.powerCapacity > 0.0) {
                StatRow("POWER", "${stats.powerCapacity.roundToInt()}")
                if (stats.powerSunlit > 0.0) StatRow("SUN", "+${stats.powerSunlit.format(2)}/s", ApogeeColors.Prograde)
                StatRow("IDLE", "\u2212${stats.powerIdle.format(2)}/s")
            }
            if (stats.drillRate > 0.0) StatRow("DRILL", "${stats.drillRate.format(1)}/s")
            if (stats.refineRate > 0.0) StatRow("REFINE", "${stats.refineRate.format(1)}/s")
            if (stats.canSurvey) StatRow("SCANNER", "survey")

            if (stats.burns.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = Color.White.alpha(ApogeeAlpha.DIVIDER))
                Spacer(Modifier.height(6.dp))
                stats.burns.forEach { stage ->
                    StatRow(
                        "S${stage.index}",
                        "${stage.deltaV.roundToInt()} m/s · ${stage.burnTime.roundToInt()}s",
                    )
                }
            }

            if (stats.problems.isNotEmpty() || stats.warnings.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = Color.White.alpha(ApogeeAlpha.DIVIDER))
                Spacer(Modifier.height(6.dp))
                // Blockers in the danger colour, advice in caution.
                stats.problems.forEach { problem ->
                    Text(
                        problem,
                        style = MaterialTheme.typography.labelSmall,
                        color = ApogeeColors.Danger,
                    )
                }
                stats.warnings.forEach { warning ->
                    Text(
                        warning,
                        style = MaterialTheme.typography.labelSmall,
                        color = ApogeeColors.Caution,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatRow(label: String, value: String, colour: Color = ApogeeColors.Data) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 1.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = TelemetryTextStyle, color = Color.White.alpha(ApogeeAlpha.SUBTITLE))
        Text(value, style = TelemetryTextStyle, color = colour)
    }
}

@Composable
private fun NameDialog(initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit, title: String = "Save craft") {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                label = { Text("Name") },
                modifier = Modifier.typing(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text.ifBlank { "Untitled" }) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun LoadDialog(session: BuilderSession, pictures: Map<String, ImageBitmap>, onDismiss: () -> Unit) {
    // Deleting can't be undone, so it asks first.
    var confirmDelete by remember { mutableStateOf<com.rm.apogee.core.craft.SavedCraft?>(null) }
    confirmDelete?.let { doomed ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete \"${doomed.name}\"?") },
            text = { Text("It can't be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    session.delete(doomed)
                    confirmDelete = null
                }) { Text("Delete", color = ApogeeColors.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Keep") } },
        )
    }

    com.rm.apogee.ui.BackHandler { onDismiss() }
    Box(Modifier.fillMaxSize()) {
        // Catch touches outside the controls without consuming the list's scroll gestures.
        Box(
            Modifier.matchParentSize()
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
        )
        com.rm.apogee.ui.components.Backdrop(
            title = "Load craft", onBack = onDismiss, fillHeight = true, maxContentWidth = Dimens.WideContentMaxWidth,
        ) { contentModifier ->
            val entries = session.loadEntries
            if (session.savedCraft.isEmpty()) {
                Text("No saved craft yet.", modifier = contentModifier)
                return@Backdrop
            }
            if (entries.isEmpty()) {
                Text("Reading your craft…", color = Color.White.alpha(ApogeeAlpha.SUBTITLE), modifier = contentModifier)
                return@Backdrop
            }
            var chosen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
            val items = entries.map { entry ->
                com.rm.apogee.ui.components.ShowcaseItem(
                    key = entry.saved.fileName,
                    name = entry.saved.name,
                    line = entry.summary.substringBefore('\n'),
                    kind = entry.kind,
                    picture = pictures[entry.picture],
                    largePicture = pictures[entry.picture + LARGE_SUFFIX],
                )
            }
            com.rm.apogee.ui.components.CraftShowcase(
                items, chosen, { chosen = it },
                modifier = contentModifier.weight(1f),
                onShow = { key -> entries.firstOrNull { it.saved.fileName == key }?.let(session::showLarge) },
                details = { item ->
                    val entry = entries.first { it.saved.fileName == item.key }
                    Text(entry.summary, color = Color.White.alpha(ApogeeAlpha.SUBTITLE))
                    // In a career, what it's waiting on.
                    val waiting = session.lockedParts().filterKeys { it in entry.saved.partIds }.values.toSet()
                    if (waiting.isNotEmpty()) {
                        Text("Needs ${waiting.joinToString(", ")}", color = ApogeeColors.Caution)
                    }
                },
                actions = { item, each ->
                    val saved = item?.let { i -> entries.firstOrNull { it.saved.fileName == i.key }?.saved }
                    com.rm.apogee.ui.components.ApogeeButton("Delete", { saved?.let { confirmDelete = it } }, each, enabled = saved != null)
                    com.rm.apogee.ui.components.ApogeeButton(
                        item?.let { "Load ${it.name}" } ?: "Load",
                        { saved?.let { session.load(it); onDismiss() } },
                        each,
                        enabled = saved != null,
                    )
                },
            )
        }
    }
}

@Composable
internal fun SiteDialog(
    selected: String?,
    automatic: String,
    bases: List<com.rm.apogee.core.world.LaunchSite>,
    /** A career launches only from the Cape and its own bases. */
    career: Boolean = false,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Launch from") },
        text = {
            // Lots of bases means lots of pads, so it scrolls.
            val scroll = androidx.compose.foundation.rememberScrollState()
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScrollbar(scroll)
                    .verticalScroll(scroll),
            ) {
                val choices = listOf<Pair<String?, String>>(null to "Automatic") +
                    World.launchSites.filter { !career || it.id in com.rm.apogee.core.career.CareerRules.CAREER_SITES }.map { it.id to it.displayName } +
                    bases.map { it.id to it.displayName }
                // Headed by world, then the player's own bases.
                val headings = HashMap<String?, String>()
                World.launchSites.groupBy { it.bodyId }.forEach { (body, sites) ->
                    headings[sites.first().id] = body.uppercase()
                }
                bases.firstOrNull()?.let { headings[it.id] = "YOUR BASES" }
                for ((id, name) in choices) {
                    headings[id]?.let { heading ->
                        Text(
                            heading,
                            style = MaterialTheme.typography.labelSmall,
                            color = ApogeeColors.Accent,
                            modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onPick(id) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (id == selected) ApogeeColors.Accent else Color.Unspecified,
                            )
                            if (id == null) {
                                Text(
                                    "Right now, $automatic",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

private fun Double.format(decimals: Int) = "%.${decimals}f".format(this)
